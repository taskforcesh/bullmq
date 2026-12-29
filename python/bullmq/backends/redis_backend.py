"""Redis implementation of the :class:`~bullmq.backend.Backend` contract.

This adapter carries the queue identity (name / prefix) and a reference to the
connection(s) it uses:

* ``connection`` -- the main :class:`~bullmq.redis_connection.RedisConnection`
  used for every non-blocking command (directly or via Lua scripts).
* ``blocking_connection`` -- an optional dedicated blocking connection used for
  the worker's ``BZPOPMIN`` marker wait, which must not stall pooled commands.

The adapter delegates the high-level operations to the
:class:`~bullmq.scripts.Scripts` (Lua) helper and performs the remaining
direct-Redis operations (client list, rate-limit ttl, job logs, event trim,
blocking wait, ...) itself.
"""

from __future__ import annotations

import asyncio
import time
import math
from typing import Any, Optional, TYPE_CHECKING

from bullmq.backend import Backend
from bullmq.redis_connection import RedisConnection
from bullmq.scripts import Scripts
from bullmq.utils import (
    is_redis_cluster,
    get_node_client,
    parse_add_job_result,
    parse_json_string_values,
)

if TYPE_CHECKING:
    from bullmq.job import Job

# Smallest block timeout (seconds) sent to BZPOPMIN. Redis servers without
# redis/redis#11688 truncate `timeout * 1000`, so 0.001 becomes 0, which means
# "block forever", while 0.002 becomes 1ms. The reported version cannot tell the
# two apart: AWS ElastiCache reports 7.1.0 and lacks the fix that shipped in
# Redis 7.0.8 (#3516).
minimum_block_timeout = 0.002

# States stored in a Redis sorted set (looked up by score) vs. a list.
_ZSET_STATES = frozenset(
    {"completed", "failed", "delayed", "waiting-children", "prioritized"}
)


def _array_to_dict(arr) -> dict:
    """Turn the Lua-flat ``[k1, v1, k2, v2, ...]`` shape into a dict.
    ``redis-py`` may also already hand us a dict (depending on the response
    policy); pass it through unchanged in that case."""
    if isinstance(arr, dict):
        return arr
    if not arr:
        return {}
    out = {}
    for i in range(0, len(arr), 2):
        out[arr[i]] = arr[i + 1]
    return out


class RedisBackend(Backend):
    """Redis adapter implementing :class:`~bullmq.backend.Backend`."""

    def __init__(
        self,
        name: str,
        connection: RedisConnection,
        blocking_connection: Optional[RedisConnection] = None,
        prefix: str = "bull",
        owns_connection: bool = True,
    ):
        self.name = name
        self.prefix = prefix
        self.connection = connection
        self.blocking_connection = blocking_connection
        self.owns_connection = owns_connection
        self.scripts = Scripts(prefix, name, connection)

    # -- Convenience accessors (Redis-specific; used internally / by tests) --
    @property
    def conn(self):
        """The raw main Redis client."""
        return self.connection.conn

    @property
    def bclient(self):
        """The raw dedicated blocking Redis client (falls back to the main one)."""
        return (self.blocking_connection or self.connection).conn

    # ============================================================
    # Connection lifecycle
    # ============================================================

    async def waitUntilReady(self) -> Any:
        return await self.connection.conn.ping()

    async def close(self, force: bool = False) -> None:
        blocking_error = None
        main_error = None

        if self.blocking_connection is not None:
            try:
                await self.blocking_connection.close()
            except Exception as err:
                blocking_error = err

        if self.owns_connection:
            try:
                await self.connection.close()
            except Exception as err:
                main_error = err

        if force:
            return

        if blocking_error is not None:
            raise blocking_error

        if main_error is not None:
            raise main_error

    async def disconnect(self) -> None:
        await self.close(force=True)

    async def setName(self, name: str) -> None:
        await self.connection.set_client_name(name)
        if self.blocking_connection is not None:
            await self.blocking_connection.set_client_name(name)

    def forQueue(self, queue_name: str, prefix: Optional[str] = None) -> "RedisBackend":
        return RedisBackend(
            queue_name,
            self.connection,
            blocking_connection=None,
            prefix=prefix or self.prefix,
            owns_connection=False,
        )

    @property
    def minimumBlockTimeout(self) -> float:
        return minimum_block_timeout

    @property
    def capabilities(self) -> dict:
        # The worker bounds its blocking wait using the blocking connection's
        # capabilities; fall back to the main connection otherwise.
        return (self.blocking_connection or self.connection).capabilities

    # ============================================================
    # Identity & keys
    # ============================================================

    @property
    def qualifiedName(self) -> str:
        return self.scripts.queue_keys.getQueueQualifiedName(self.name)

    @property
    def keys(self) -> dict:
        return self.scripts.keys

    def toKey(self, type: str) -> str:
        return self.scripts.toKey(type)

    def clientName(self, suffix: Optional[str] = None) -> str:
        return f"{self.qualifiedName}{suffix or ''}"

    # ============================================================
    # Adding jobs
    # ============================================================

    @staticmethod
    def _apply_add_result(job: "Job", raw_result: Any) -> Any:
        """Assign the ``[jobId, status]`` add result onto ``job``.

        Returns the job id, or the integer error code unchanged (which, as
        before, is also assigned as the job id).
        """
        parsed = parse_add_job_result(raw_result)
        if isinstance(parsed, tuple):
            job_id, status = parsed
            job.id = job_id
            job.add_status = status
            return job_id
        job.id = parsed
        return parsed

    async def addJob(self, job: "Job") -> str:
        result = await self.scripts.addJob(job)
        return self._apply_add_result(job, result)

    async def addJobs(self, jobs: list["Job"]) -> list[str]:
        async with self.connection.conn.pipeline(transaction=True) as pipe:
            for job in jobs:
                await self.scripts.addJob(job, pipe)
            results = await pipe.execute()
        return [
            self._apply_add_result(jobs[index], result)
            for index, result in enumerate(results)
        ]

    async def addFlow(self, entries: list[dict]) -> list[str]:
        parents: dict[str, tuple[str, str]] = {}
        async with self.connection.conn.pipeline(transaction=True) as pipe:
            for entry in entries:
                job = entry["job"]
                scripts = getattr(getattr(job.queue, "backend", None), "scripts", self.scripts)
                defer_parent_release = True
                if entry.get("is_parent"):
                    await scripts.addParentJob(job, pipe, defer_parent_release)
                else:
                    await scripts.addJob(job, pipe, defer_parent_release)

                parent = getattr(job, "parent", None)
                parent_key = getattr(job, "parentKey", None)
                if parent and parent_key:
                    parents[parent_key] = (
                        parent.get("queueKey") or parent.get("queue_key"),
                        parent.get("id"),
                    )

            for parent_key, (queue_key, parent_id) in parents.items():
                await self.scripts.commands["releaseParentIfNoPendingDependencies"](
                    keys=[parent_key, f"{parent_key}:dependencies"],
                    args=[queue_key, parent_id, round(time.time() * 1000)],
                    client=pipe,
                )

            results = await pipe.execute()

        results = results[: len(entries)]
        return [
            self._apply_add_result(entries[index]["job"], result)
            for index, result in enumerate(results)
        ]

    # ============================================================
    # Job state transitions
    # ============================================================

    async def moveToActive(self, token: str, opts: dict) -> list:
        return await self.scripts.moveToActive(token, opts)

    async def moveToCompleted(
        self,
        job: "Job",
        return_value: Any,
        remove_on_complete: Any,
        token: str,
        fetch_next: bool = True,
    ) -> Any:
        keys, args = self.scripts.moveToCompletedArgs(
            job, return_value, remove_on_complete, token, fetch_next
        )
        result = await self.scripts.moveToFinished(job.id, keys, args)
        # ``args[1]`` is the finished-on timestamp computed while building args.
        return {"result": result, "finishedOn": args[1]}

    async def moveToFailed(
        self,
        job: "Job",
        failed_reason: str,
        remove_on_fail: Any,
        token: str,
        fetch_next: bool = True,
        fields_to_update: Optional[dict] = None,
    ) -> Any:
        keys, args = self.scripts.moveToFailedArgs(
            job, failed_reason, remove_on_fail, token, fetch_next, fields_to_update
        )
        result = await self.scripts.moveToFinished(job.id, keys, args)
        return {"result": result, "finishedOn": args[1]}

    async def moveToDelayed(
        self,
        job_id: str,
        timestamp: int,
        delay: int,
        token: str = "0",
        opts: dict = {},
    ) -> Any:
        return await self.scripts.moveToDelayed(job_id, timestamp, delay, token, opts)

    async def moveToWaitingChildren(self, job_id: str, token: str, opts: dict) -> bool:
        return await self.scripts.moveToWaitingChildren(job_id, token, opts)

    async def moveJobFromActiveToWait(self, job_id: str, token: str = "0") -> int:
        return await self.scripts.moveJobFromActiveToWait(job_id, token)

    async def setRateLimit(self, expire_time_ms: int) -> None:
        # 2^53 - 1, equivalent to Number.MAX_SAFE_INTEGER on the Node side.
        await self.connection.conn.set(
            self.keys["limiter"], 9007199254740991, px=expire_time_ms
        )

    async def retryJob(
        self, job_id: str, lifo: bool, token: str = "0", opts: dict = {}
    ) -> Any:
        return await self.scripts.retryJob(job_id, lifo, token, opts)

    async def reprocessJob(self, job: "Job", state: str, opts: dict = {}) -> Any:
        return await self.scripts.reprocessJob(job, state, opts)

    async def promote(self, job_id: str) -> Any:
        return await self.scripts.promote(job_id)

    async def moveStalledJobsToWait(
        self, max_stalled_count: int, stalled_interval: int
    ) -> list[str]:
        return await self.scripts.moveStalledJobsToWait(
            max_stalled_count, stalled_interval
        )

    # ============================================================
    # Bulk admin transitions
    # ============================================================

    async def retryJobs(self, state: str, count: int, timestamp: int) -> Any:
        return await self.scripts.retryJobs(state, count, timestamp)

    async def promoteJobs(self, count: int) -> Any:
        return await self.scripts.promoteJobs(count)

    async def pause(self, paused: bool = True) -> Any:
        return await self.scripts.pause(paused)

    async def drain(self, delayed: bool = False) -> Any:
        return await self.scripts.drain(delayed)

    async def cleanJobsInSet(self, set: str, grace: int = 0, limit: int = 0) -> list:
        return await self.scripts.cleanJobsInSet(set, grace, limit)

    async def obliterate(self, count: int, force: bool = False) -> Any:
        return await self.scripts.obliterate(count, force)

    async def remove(self, job_id: str, remove_children: bool) -> Any:
        return await self.scripts.remove(job_id, remove_children)

    # ============================================================
    # Locks
    # ============================================================

    async def extendLock(self, job_id: str, token: str, duration: int) -> Any:
        return await self.scripts.extendLock(job_id, token, duration)

    async def extendLocks(
        self, job_ids: list[str], tokens: list[str], duration: int
    ) -> list:
        return await self.scripts.extendJobLocks(job_ids, tokens, duration)

    # ============================================================
    # Job mutations
    # ============================================================

    async def updateData(self, job_id: str, data: Any) -> Any:
        return await self.scripts.updateData(job_id, data)

    async def updateProgress(self, job_id: str, progress: Any) -> Any:
        return await self.scripts.updateProgress(job_id, progress)

    async def changePriority(
        self, job_id: str, priority: int = 0, lifo: bool = False
    ) -> Any:
        return await self.scripts.changePriority(job_id, priority, lifo)

    async def addLog(self, job_id: str, log_row: str, keep_logs: int = 0) -> int:
        logs_key = self.toKey(f"{job_id}:logs")
        multi = self.connection.conn.pipeline()
        multi.rpush(logs_key, log_row)
        if keep_logs:
            multi.ltrim(logs_key, -keep_logs, -1)
        result = await multi.execute()
        return min(keep_logs, result[0]) if keep_logs else result[0]

    # ============================================================
    # Queue / job queries
    # ============================================================

    async def getState(self, job_id: str) -> str:
        return await self.scripts.getState(job_id)

    async def getDeduplicationJobId(self, id: str):
        """
        Get jobId from deduplicated state.

        Mirrors Queue#getDeduplicationJobId in the Node.js client: a plain
        GET against the `de` (deduplication) key namespace.

        @param id: deduplication identifier
        """
        return await self.connection.conn.get(f"{self.keys['de']}:{id}")

    async def isJobInState(self, state: str, job_id: str) -> bool:
        if state in _ZSET_STATES:
            score = await self.connection.conn.zscore(self.toKey(state), job_id)
            return score is not None
        return await self.scripts.isJobInList(self.toKey(state), job_id)

    async def getJobData(self, job_id: str) -> Optional[dict]:
        raw = await self.connection.conn.hgetall(self.toKey(job_id))
        return raw if raw else None

    async def getJobLogs(
        self, job_id: str, start: int = 0, end: int = -1, asc: bool = True
    ) -> dict:
        logs_key = self.toKey(f"{job_id}:logs")
        pipe = self.connection.conn.pipeline(transaction=True)
        if asc:
            pipe.lrange(logs_key, start, end)
        else:
            pipe.lrange(logs_key, -(end + 1), -(start + 1))
        pipe.llen(logs_key)
        result = await pipe.execute()
        if not asc:
            result[0].reverse()
        return {"logs": result[0], "count": result[1]}

    async def getRateLimitTtl(self) -> int:
        return await self.connection.conn.pttl(self.keys["limiter"])

    async def getCounts(self, types: list) -> list:
        return await self.scripts.getCounts(types)

    async def getMetrics(self, type: str, start: int = 0, end: int = -1) -> list:
        return await self.scripts.getMetrics(type, start, end)

    async def getCountsPerPriority(self, priorities: list) -> list:
        return await self.scripts.getCountsPerPriority(priorities)

    async def getRanges(
        self, types: list, start: int = 0, end: int = 1, asc: bool = False
    ) -> list:
        return await self.scripts.getRanges(types, start, end, asc)

    async def getProcessedChildrenValues(self, job_id: str) -> dict:
        return await self.connection.conn.hgetall(self.toKey(f"{job_id}:processed"))

    async def getIgnoredChildrenFailures(self, job_id: str) -> dict:
        return await self.connection.conn.hgetall(self.toKey(f"{job_id}:failed"))

    async def getDependencies(self, job_id: str, opts: Optional[dict] = None) -> dict:
        opts = opts or {}
        processed_key = self.toKey(f"{job_id}:processed")
        dependencies_key = self.toKey(f"{job_id}:dependencies")
        ignored_key = self.toKey(f"{job_id}:failed")
        unsuccessful_key = self.toKey(f"{job_id}:unsuccessful")

        pipe = self.connection.conn.pipeline(transaction=False)

        # An empty dict still requests that category (as in Node, where `{}`
        # is truthy), so only `None`/missing means "not requested".
        if all(opts.get(k) is None for k in ("processed", "unprocessed", "ignored", "failed")):
            pipe.hgetall(processed_key)
            pipe.smembers(dependencies_key)
            pipe.hgetall(ignored_key)
            pipe.zrange(unsuccessful_key, 0, -1)
            processed, unprocessed, ignored, failed = await pipe.execute()
            return {
                "processed": parse_json_string_values(processed),
                "unprocessed": list(unprocessed),
                "ignored": ignored,
                "failed": failed,
            }

        def page_opts(name: str) -> tuple[int, int]:
            page = {"cursor": 0, "count": 20, **(opts.get(name) or {})}
            return page["cursor"], page["count"]

        order = []
        failed_next_cursor = 0
        if opts.get("processed") is not None:
            order.append("processed")
            cursor, count = page_opts("processed")
            pipe.hscan(processed_key, cursor, count=count)
        if opts.get("unprocessed") is not None:
            order.append("unprocessed")
            cursor, count = page_opts("unprocessed")
            pipe.sscan(dependencies_key, cursor, count=count)
        if opts.get("ignored") is not None:
            order.append("ignored")
            cursor, count = page_opts("ignored")
            pipe.hscan(ignored_key, cursor, count=count)
        if opts.get("failed") is not None:
            order.append("failed")
            cursor, count = page_opts("failed")
            failed_next_cursor = cursor + count
            pipe.zrange(unsuccessful_key, cursor, cursor + count - 1)

        results = await pipe.execute()

        out: dict = {}
        for name, result in zip(order, results):
            if name == "processed":
                out["nextProcessedCursor"] = int(result[0])
                out["processed"] = parse_json_string_values(result[1])
            elif name == "unprocessed":
                out["nextUnprocessedCursor"] = int(result[0])
                out["unprocessed"] = list(result[1])
            elif name == "ignored":
                out["nextIgnoredCursor"] = int(result[0])
                out["ignored"] = result[1]
            elif name == "failed":
                out["failed"] = result
                out["nextFailedCursor"] = (
                    failed_next_cursor if len(result) == page_opts("failed")[1] else 0
                )
        return out

    def parseNodeKey(self, key: str) -> dict:
        # "<prefix>:<queueName>:<id>"; the prefix may itself contain colons.
        last_colon = key.rfind(":")
        prev_colon = key.rfind(":", 0, last_colon) if last_colon > 0 else -1
        if last_colon == -1 or prev_colon == -1:
            parts = (key.split(":") + ["", "", ""])[:3]
            return {"prefix": parts[0], "queueName": parts[1], "id": parts[2]}
        return {
            "prefix": key[:prev_colon],
            "queueName": key[prev_colon + 1:last_colon],
            "id": key[last_colon + 1:],
        }

    async def isPaused(self) -> bool:
        paused_key_exists = await self.connection.conn.hexists(
            self.keys["meta"], "paused"
        )
        return paused_key_exists == 1

    async def getClientList(self) -> list[str]:
        client = self.connection.conn
        if is_redis_cluster(client):
            nodes = await self.connection.cluster_nodes()
            return [
                await self._client_list(get_node_client(node)) for node in nodes
            ]
        return [await self._client_list(client)]

    async def _client_list(self, client) -> str:
        if hasattr(client, "client_list"):
            return await client.client_list()
        return await client.execute_command("CLIENT", "LIST")

    # ============================================================
    # Queue metadata & maintenance keys
    # ============================================================

    async def trimEvents(self, max_length: int) -> Any:
        return await self.connection.conn.xtrim(
            self.keys["events"], maxlen=max_length, approximate="~"
        )

    async def removeDeprecatedPriorityKey(self) -> Any:
        return await self.connection.conn.delete(self.toKey("priority"))

    # ============================================================
    # Worker blocking primitive
    # ============================================================

    async def waitForJob(self, block_timeout: float) -> Any:
        return await self.bclient.bzpopmin(self.keys["marker"], block_timeout)

    # ============================================================
    # Job schedulers (repeatable job factories)
    # ============================================================

    async def addJobScheduler(
        self,
        job_scheduler_id: str,
        next_millis: Optional[int],
        template_data: str,
        template_opts: dict,
        scheduler_opts: dict,
        delayed_job_opts: dict,
        producer_id: Optional[str] = None,
    ):
        return await self.scripts.addJobScheduler(
            job_scheduler_id,
            next_millis,
            template_data,
            template_opts,
            scheduler_opts,
            delayed_job_opts,
            producer_id,
        )

    async def updateJobSchedulerNextMillis(
        self,
        job_scheduler_id: str,
        next_millis: Optional[int],
        template_data: str,
        delayed_job_opts: dict,
        producer_id: Optional[str] = None,
    ):
        return await self.scripts.updateJobSchedulerNextMillis(
            job_scheduler_id,
            next_millis,
            template_data,
            delayed_job_opts,
            producer_id,
        )

    async def removeJobScheduler(self, job_scheduler_id: str) -> int:
        return await self.scripts.removeJobScheduler(job_scheduler_id)

    async def isJobScheduler(self, job_scheduler_id: str) -> bool:
        # Probe the `ic` (iteration count) field on the per-id hash so that
        # legacy repeatable-job ids sharing the `repeat` sorted set are not
        # misclassified as schedulers.
        scheduler_hash_key = f"{self.keys['repeat']}:{job_scheduler_id}"
        exists = await self.conn.hexists(scheduler_hash_key, "ic")
        return exists == 1

    async def getJobScheduler(self, job_scheduler_id: str):
        raw, score = await self.scripts.getJobScheduler(job_scheduler_id)
        next_millis = int(score) if score is not None else None
        return (_array_to_dict(raw) if raw else None, next_millis)

    async def getJobSchedulers(
        self, start: int = 0, end: int = -1, asc: bool = False
    ) -> list:
        repeat_key = self.keys["repeat"]
        if asc:
            raw = await self.conn.zrange(repeat_key, start, end, withscores=True)
        else:
            raw = await self.conn.zrevrange(repeat_key, start, end, withscores=True)

        if not raw:
            return []

        members = [member for member, _score in raw]
        scores = [score for _member, score in raw]

        # Issue the per-scheduler HGETALLs concurrently to avoid an N+1
        # sequential round-trip on large scheduler counts.
        fields_per_member = await asyncio.gather(
            *(self.conn.hgetall(f"{repeat_key}:{member}") for member in members)
        )

        out = []
        for member, score, fields in zip(members, scores, fields_per_member):
            try:
                next_millis = int(score)
            except (TypeError, ValueError):
                next_millis = None
            out.append((member, fields, next_millis))
        return out

    async def getJobSchedulersCount(self) -> int:
        return await self.conn.zcard(self.keys["repeat"])


def create_redis_backend(
    name: str,
    opts: dict = {},
    blocking: bool = False,
    with_blocking_connection: bool = False,
) -> RedisBackend:
    """Default backend factory: build a :class:`RedisBackend` for ``name``.

    The queue classes call this so they depend only on the
    :class:`~bullmq.backend.Backend` abstraction.

    :param with_blocking_connection: provision a dedicated blocking connection
        (workers) used for the marker ``BZPOPMIN`` wait.
    """
    redis_opts = opts.get("connection", {})
    skip_version_check = opts.get("skipVersionCheck", False)
    prefix = opts.get("prefix", "bull")

    connection = RedisConnection(redis_opts, skipVersionCheck=skip_version_check)
    blocking_connection = (
        RedisConnection(
            redis_opts,
            skipVersionCheck=skip_version_check,
            blockingTimeout=max(10, math.ceil(opts.get("drainDelay", 5))),
        )
        if with_blocking_connection
        else None
    )
    return RedisBackend(name, connection, blocking_connection, prefix)
