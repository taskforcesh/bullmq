from typing import Callable
from uuid import uuid4
from redis.exceptions import (
    BusyLoadingError,
    ConnectionError as RedisConnectionError,
    TimeoutError as RedisTimeoutError,
)
from bullmq.custom_errors import (
    DelayedError,
    RATE_LIMIT_ERROR,
    RateLimitError,
    UnrecoverableError,
    WaitingChildrenError,
)
from bullmq.backends import RedisBackend, create_backend
from bullmq.event_emitter import EventEmitter
from bullmq.job import Job
from bullmq.lock_manager import LockManager
from bullmq.timer import Timer
from bullmq.types import WorkerOptions
from bullmq.utils import extract_result

import asyncio
import errno
import functools
import inspect
import logging
import re
import time
import math

# Default ceiling (in seconds) used when a backend does not delegate its own
# `maximumBlockTimeout`. 10 seconds is the maximum time a BZPOPMIN can block.
default_maximum_block_timeout = 10
# 1 millisecond is chosen because the granularity of our timestamps are milliseconds.
# Obviously we can still process much faster than 1 job per millisecond but delays and
# rate limits will never work with more accuracy than 1ms.
minimum_block_timeout = 0.001

logger = logging.getLogger(__name__)

# Short delay (in seconds) used to space out retries after a transient error
# in the main worker loop. Mirrors the DELAY_TIME_1 constant used by the
# Node.js implementation for the same purpose.
short_retry_delay = 0.1

# Errnos that indicate a transient/retryable network failure. Used by
# Worker.isConnectionError to classify bare OSErrors raised before the
# redis client has a chance to wrap them.
TRANSIENT_ERRNOS = {
    getattr(errno, name)
    for name in ("ECONNREFUSED", "ECONNRESET", "ENETUNREACH",
                 "EHOSTUNREACH", "EPIPE")
    if hasattr(errno, name)
}

# asyncio aggregates per-host connect attempts into a single OSError
# whose message looks like "Multiple exceptions: [Errno 61] Connect call
# failed ('127.0.0.1', 6379)". In that case error.errno is None, so we
# extract the embedded errno from the message instead.
_ERRNO_PATTERN = re.compile(r"\[Errno (\d+)\]")

# Mnemonics / human-readable fragments that the OS, asyncio, or hiredis
# emit for the same transient failures we treat as connection errors via
# TRANSIENT_ERRNOS. Mirrors Node's `errorMessage.includes(...)` check —
# some Python OSError instances carry only the mnemonic string and have
# neither error.errno nor a "[Errno N]" embedded in the message.
_TRANSIENT_MESSAGE_FRAGMENTS = (
    "ECONNREFUSED",
    "ECONNRESET",
    "ENETUNREACH",
    "EHOSTUNREACH",
    "EPIPE",
    "Connection refused",
    "Connection reset",
    "Network is unreachable",
    "No route to host",
    "Broken pipe",
)


@functools.lru_cache(maxsize=1)
def _postgres_connection_error_types():
    try:
        from psycopg import InterfaceError as PostgresInterfaceError
        from psycopg import OperationalError as PostgresOperationalError
    except ImportError:
        return ()
    return (PostgresInterfaceError, PostgresOperationalError)


class Worker(EventEmitter):
    def __init__(self, name: str, processor: Callable[..., asyncio.Future], opts: WorkerOptions = {}):
        super().__init__()
        opts = opts or {}
        self.name = name
        self.processor = processor
        # Detect whether the processor wants an `AbortSignal` third argument.
        # We only allocate per-job AbortControllers when the processor opts in
        # by declaring a 3rd positional parameter (or `*args`), matching the
        # Node implementation where `signal` is an optional 3rd parameter in
        # the `Processor` type and the controller is only created when the
        # user is interested in it.
        self._processor_wants_signal = _processor_accepts_signal(processor)
        final_opts = {
            "drainDelay": 5,
            "concurrency": 1,
            "lockDuration": 30000,
            "maxStalledCount": 1,
            "stalledInterval": 30000,
            "runRetryDelay": 15000,
            "maximumRateLimitDelay": 30000,
        }
        final_opts.update(opts or {})
        # Default lockRenewTime to lockDuration // 2 if not explicitly set.
        # Use integer division: lock durations are integer milliseconds and
        # we don't want a float value leaking into user-visible `worker.opts`.
        if "lockRenewTime" not in final_opts:
            final_opts["lockRenewTime"] = final_opts["lockDuration"] // 2
        self.opts = final_opts
        self.backend = create_backend(
            name, self.opts, with_blocking_connection=True
        )
        # Compatibility handles for callers/tests that read the raw connections
        # (Redis backend only). All datastore operations go through `backend`.
        self.redisConnection = (
            self.backend.connection if isinstance(self.backend, RedisBackend) else None
        )
        self.blockingRedisConnection = (
            self.backend.blocking_connection if isinstance(self.backend, RedisBackend) else None
        )
        self.client = getattr(self.backend, "conn", None)
        self.bclient = getattr(self.backend, "bclient", None)
        self.scripts = getattr(self.backend, "scripts", None)
        self.keys = getattr(self.backend, "keys", None)
        self.prefix = self.opts.get("prefix", "bull")
        self.closing = False
        self.forceClosing = False
        self.closed = False
        self.running = False
        self._run_loop_stopped = asyncio.Event()
        self.paused = False
        self.resume_event = asyncio.Event()
        self.resume_event.set()
        self.processing = set()
        self.jobs = set()
        self.id = uuid4().hex
        self.waiting = None
        self.blockUntil = 0
        self.limitUntil = 0
        # One event per getNextJob call sleeping because the queue is rate
        # limited, so that close()/pause() can wake them up early.
        self._rate_limit_wakeups: set[asyncio.Event] = set()
        self.drained = False
        self.qualifiedName = self.backend.qualifiedName
        self.workerName = opts.get("name")
        self._job_scheduler = None
        self.clientName = self.backend.clientName(
            f":w:{self.workerName}" if self.workerName else ""
        )
        self._client_name_set = False

        self.lockManager = LockManager(
            self,
            lock_renew_time=self.opts["lockRenewTime"],
            lock_duration=self.opts["lockDuration"],
            worker_id=self.id,
            worker_name=self.workerName,
        )

        if processor:
            if opts.get("autorun", True):
                asyncio.ensure_future(self.run())

    async def run(self):
        if self.running:
            raise Exception("Worker is already running")

        await self._ensure_client_names()

        self.lockManager.start()
        self.stalledCheckTimer = Timer(self.opts.get(
            "stalledInterval") / 1000, self.runStalledJobsCheck, self.emit)
        self._run_loop_stopped.clear()
        self.running = True
        jobs = []

        token_postfix = 0

        try:
            while not self.closed:
                if self.paused and not self.closing:
                    await self.resume_event.wait()
                    continue

                while (not self.waiting and len(self.processing) < self.opts.get("concurrency")
                       and not self.closing and not self.paused):
                    token_postfix += 1
                    token = f'{self.id}:{token_postfix}'

                    # Use retryIfFailed to wrap getNextJob call, similar to TypeScript worker
                    # Bind the token now: the task runs after this loop may have
                    # moved on to the next slot's token.
                    async def get_next_job_wrapped(token=token):
                        return await self.getNextJob(token)

                    waiting_job = asyncio.ensure_future(
                        self.retryIfFailed(
                            get_next_job_wrapped,
                            {
                                "delay_in_ms": self.opts.get("runRetryDelay"),
                                "only_emit_error": True,
                            }
                        )
                    )
                    self.processing.add(waiting_job)

                try:
                    jobs, pending = await getCompleted(self.processing, self.emit)
                    if self.forceClosing:
                        break

                    jobs_to_process = [self.processJob(job, job.token) for job in jobs]
                    processing_jobs = [asyncio.ensure_future(
                        j) for j in jobs_to_process]
                    pending.update(processing_jobs)
                    self.processing = pending

                    # A finished processor returns no job, but other processors
                    # may still need their locks renewed during shutdown.
                    if self.closing and not self.processing:
                        break

                except Exception as e:
                    # This should never happen or we will have an endless loop
                    logger.error("Worker main loop stopped after an unexpected error", exc_info=True)
                    return
        finally:
            # Ensure background resources are released even when the loop
            # exits via cancellation or the broad-exception `return` above;
            # otherwise the lock renewal task and stalled-check timer would keep
            # hitting Redis after run() has given up.
            self.running = False
            self._run_loop_stopped.set()
            if self.forceClosing:
                # Release fetched jobs immediately, but keep processors alive
                # until they finish any asynchronous cancellation cleanup.
                for task in self.processing.copy():
                    if task.done():
                        self.processing.discard(task)
                    else:
                        task.add_done_callback(self.processing.discard)
            elif not self.closing:
                for task in self.processing:
                    if not task.done():
                        task.cancel()
                if self.waiting and not self.waiting.done():
                    self.waiting.cancel()
                if self.processing:
                    await asyncio.gather(*self.processing, return_exceptions=True)
                self.processing.clear()

            if self.stalledCheckTimer is not None:
                try:
                    self.stalledCheckTimer.stop()
                except Exception:
                    pass
            await self.lockManager.close()

    async def getNextJob(self, token: str):
        """
        Returns a promise that resolves to the next job in queue.
        @param token: worker token to be assigned to retrieved job
        @returns a Job or undefined if no job was available in the queue.
        """
        await self._ensure_client_names()
        job_instance = None
        # Branch on any pending rate limit, even one that has already expired:
        # the rate-limited fetch left `drained` set, and falling through to
        # waitForJob() could then add a full drainDelay with no marker left.
        # _waitForRateLimit() returns at once for an expired deadline and
        # clears `drained`, so we retry activation immediately.
        if self.limitUntil:
            await self._waitForRateLimit()
            if self.closing or self.paused:
                return None
            job_instance = await self.moveToActive(token)
        elif not self.waiting and self.drained:
            self.waiting = asyncio.ensure_future(self.waitForJob())

            try:
                self.blockUntil = await self.waiting
                timestamp = int(time.time() * 1000)

                if self.blockUntil <= 0 or self.blockUntil <= timestamp:
                    job_instance = await self.moveToActive(token)
            except asyncio.CancelledError:
                if not self.paused and not self.closing:
                    raise
                # Expected when pause()/close() cancels the idle BZPOPMIN wait.
                return None
            finally:
                self.waiting = None
        else:
            job_instance = await self.moveToActive(token)

        if job_instance:
            self.emit("active", job_instance, "waiting")
            return job_instance

    @staticmethod
    def RateLimitError() -> RateLimitError:
        """
        Returns an error that can be raised from a processor to move the
        job back to wait when the queue has been rate limited (see
        `Worker.rateLimit`). Mirrors `Worker.RateLimitError` in Node.
        """
        return RateLimitError()

    async def rateLimit(self, expire_time_ms: int) -> None:
        """
        Overrides the rate limit to be active for the next jobs.

        @param expire_time_ms: expire time in ms of this rate limit.
        """
        await self.backend.setRateLimit(expire_time_ms)

    def isRateLimited(self) -> bool:
        # Kept for API parity with Node; getNextJob checks `limitUntil`
        # directly so an already-expired limit still clears `drained`.
        return self.limitUntil > int(time.time() * 1000)

    async def _waitForRateLimit(self):
        """Sleep until the rate limit window ends (capped to
        `maximumRateLimitDelay`), or until close()/pause() wakes us up."""
        delay = self.limitUntil - int(time.time() * 1000)
        delay = min(delay, self.opts.get("maximumRateLimitDelay", 30000))
        # close()/pause() may have sent its wakeup before this sleeper was
        # registered, so check the flags before sleeping, not only after.
        if delay > 0 and not (self.closing or self.paused):
            wakeup = asyncio.Event()
            self._rate_limit_wakeups.add(wakeup)
            try:
                await asyncio.wait_for(wakeup.wait(), delay / 1000)
            except asyncio.TimeoutError:
                pass
            finally:
                self._rate_limit_wakeups.discard(wakeup)
        self.drained = False
        self.limitUntil = 0

    def _wakeUpRateLimitWait(self):
        for wakeup in self._rate_limit_wakeups:
            wakeup.set()

    async def moveToActive(self, token: str):
        result = await self.backend.moveToActive(token, self.opts)
        job_data = None
        id = None
        limit_until = None
        delay_until = None

        if result:
            job_data, id, limit_until, delay_until = result

        return await self.nextJobFromJobData(job_data, id, limit_until, delay_until, token)

    @property
    def jobScheduler(self):
        """
        Lazily-instantiated JobScheduler that shares this worker's backend
        (same queue). Created on first use so that workers which never
        process scheduled jobs pay no cost. Mirrors the Node worker's
        `jobScheduler` getter.
        """
        if self._job_scheduler is None:
            from bullmq.job_scheduler import JobScheduler
            self._job_scheduler = JobScheduler(self)
        return self._job_scheduler

    async def nextJobFromJobData(self, job_data: dict | None = None, job_id: str | None = None, limit_until: int = 0,
        delay_until: int = 0, token: str | None = None) -> Job | None:
        limit_delay = max(int(limit_until or 0), 0)
        self.limitUntil = int(time.time() * 1000) + limit_delay if limit_delay > 0 else 0

        if not job_data:
            if not self.drained:
                self.drained = True
                self.blockUntil = 0

        if delay_until:
            self.blockUntil = max(int(delay_until), 0) or 0

        if job_data:
            self.drained = False
            job_instance = Job.fromJSON(self, job_data, job_id)
            job_instance.token = token

            # If this job was produced by a job scheduler, advance the
            # scheduler to materialize its next iteration. The Node worker
            # performs the same step here in `nextJobFromJobData`; without
            # it a scheduler only ever fires its first iteration
            # (see issue #4483).
            if job_instance.repeatJobKey:
                try:
                    await self.retryIfFailed(
                        lambda: self._scheduleNextIteration(job_instance),
                        {"delay_in_ms": self.opts.get("runRetryDelay")},
                    )
                except Exception as err:
                    # Emit the error but don't propagate it: the current job
                    # has already been moved to active and must still be
                    # returned for processing. The trade-off is that the
                    # next iteration will not have been scheduled.
                    self.emit(
                        "error",
                        RuntimeError(
                            "Failed to add repeatable job for next iteration: "
                            f"{err}"
                        ),
                    )

            return job_instance

    async def _scheduleNextIteration(self, job: Job) -> None:
        """Upsert the job scheduler that produced `job` so its next
        iteration is materialized. Most of the arguments are no longer
        strictly needed (the scheduler reads them from its own record),
        but they are passed through to mirror the Node implementation."""
        await self.jobScheduler.upsertJobScheduler(
            job.repeatJobKey,
            (job.opts or {}).get("repeat"),
            job.name,
            job.data,
            job.opts,
            override=False,
            producer_id=job.id,
        )

    async def waitForJob(self) -> int:
        block_timeout = self.getBlockTimeout(self.blockUntil)
        block_timeout = block_timeout if self.backend.capabilities.get("canDoubleTimeout", False) else math.ceil(block_timeout)

        try:
            result = await self.backend.waitForJob(block_timeout)
        except (asyncio.CancelledError, KeyboardInterrupt, SystemExit):
            # Cooperative cancellation must propagate immediately;
            # adding a sleep here would defeat the cancel signal.
            raise
        except Exception as err:
            # Short-sleep before re-raising connection errors so the outer
            # retryIfFailed loop cannot spin at full CPU while Redis is
            # unavailable. Programmer errors and other non-connection
            # exceptions propagate immediately so real bugs surface fast
            # instead of being throttled to one-per-100ms. The error
            # itself is emitted exactly once by retryIfFailed when it
            # propagates up the run() call chain.
            if (
                self.isConnectionError(err)
                and not self.closing
                and not self.closed
            ):
                await asyncio.sleep(short_retry_delay)
            raise
        if result:
            [_key, member, score] = result

            if member:
                return int(score)
            else:
                return 0
        return 0

    async def _ensure_client_names(self):
        if self._client_name_set:
            return

        await self.backend.setName(self.clientName)
        self._client_name_set = True

    def getBlockTimeout(self, block_until: int) -> float:
        if block_until:
            block_timeout = None
            block_delay = block_until - int(time.time() * 1000)
            if block_delay < self.minimumBlockTimeout * 1000:
                return self.minimumBlockTimeout
            else:
                block_timeout = block_delay / 1000
            # We restrict the maximum block timeout to avoid blocking the
            # connection for too long in the case of reconnections. The ceiling
            # is backend-specific: Redis caps it at 10s (see #1658), whereas a
            # backend that keeps the connection open and re-arms to the next due
            # job can allow a much larger value so an idle worker stops
            # re-polling.
            return min(block_timeout, self.maximumBlockTimeout)
        else:
            return max(self.opts.get("drainDelay", 5), self.minimumBlockTimeout)

    @property
    def minimumBlockTimeout(self):
        return self.backend.minimumBlockTimeout

    @property
    def maximumBlockTimeout(self):
        backend_maximum = getattr(self.backend, "maximumBlockTimeout", None)
        return (
            backend_maximum
            if backend_maximum is not None
            else default_maximum_block_timeout
        )

    async def processJob(self, job: Job, token: str):
        # Fetched jobs run in this same task so close()/pause(), which wait on
        # self.processing, also wait for them.
        next_job = await self._processJobAndFetchNext(job, token)
        while next_job:
            next_job = await self._processJobAndFetchNext(next_job, next_job.token)

    async def _processJobAndFetchNext(self, job: Job, token: str) -> Job | None:
        """Process a job and return the next job fetched by the same script call, if any."""
        next_job_data = None
        try:
            # Set worker-level remove options on job if not already set
            if "removeOnComplete" not in job.opts and "removeOnComplete" in self.opts:
                job.opts["removeOnComplete"] = self.opts["removeOnComplete"]
            if "removeOnFail" not in job.opts and "removeOnFail" in self.opts:
                job.opts["removeOnFail"] = self.opts["removeOnFail"]

            self.jobs.add((job, token))
            controller = self.lockManager.track_job(
                job.id,
                token,
                int(time.time() * 1000),
                should_create_controller=self._processor_wants_signal,
            )

            if job.deferredFailure:
                await job.moveToFailed(UnrecoverableError(job.deferredFailure), token)
                self.emit("failed", job, UnrecoverableError(job.deferredFailure))
                return

            if controller is not None:
                result = await self.processor(job, token, controller.signal)
            else:
                result = await self.processor(job, token)
            if not self.forceClosing:
                move_result = await self.backend.moveToCompleted(
                    job, result, job.opts.get("removeOnComplete", False), token,
                    fetch_next=self._shouldFetchNextJob(),
                )
                next_job_data = move_result["result"]
                job.finishedOn = move_result["finishedOn"]
                job.returnvalue = result
                job.attemptsMade = job.attemptsMade + 1
            self.emit("completed", job, result)
        except (DelayedError, WaitingChildrenError):
            return
        except Exception as err:
            if str(err) == RATE_LIMIT_ERROR:
                # The job was manually rate limited: move it back to wait
                # without consuming an attempt nor failing it.
                try:
                    if not self.forceClosing:
                        rate_limit_ttl = await job.moveToWait(token)
                        self.limitUntil = (
                            int(time.time() * 1000) + rate_limit_ttl
                            if rate_limit_ttl > 0 else 0
                        )
                except Exception as move_err:
                    self.emit("error", move_err, job)
                return
            try:
                if not self.forceClosing:
                    next_job_data = await job.moveToFailed(
                        err, token, fetchNext=self._shouldFetchNextJob()
                    )

                self.emit("failed", job, err)
            except Exception as err:
                self.emit("error", err, job)
        finally:
            self.jobs.discard((job, token))
            self.lockManager.untrack_job(job.id, token)

        # Outside the try so an error here never moves the finished job to failed.
        if next_job_data:
            next_job = await self.nextJobFromJobData(*next_job_data, token)
            if next_job:
                self.emit("active", next_job, "waiting")
            return next_job
        return None

    def _shouldFetchNextJob(self) -> bool:
        # Same condition as the Node worker.
        return (
            len(self.processing) <= self.opts.get("concurrency")
            and not (self.closing or self.paused)
        )

    async def retryIfFailed(self, fn, opts=None):
        """
        Retry a coroutine function if it fails, with delay and max retries.
        :param fn: Coroutine function to execute.
        :param opts: Dictionary with options:
            - delay_in_ms: Delay between retries in milliseconds.
            - max_retries: Maximum number of retries.
            - only_emit_error: If True, only emit error and do not raise.
        """
        if opts is None:
            opts = {}
        delay_in_ms = opts.get("delay_in_ms", 15000)
        max_retries = opts.get("max_retries", float('inf'))
        only_emit_error = opts.get("only_emit_error", False)

        retry = 0
        while retry < max_retries:
            try:
                return await fn()
            except Exception as err:
                # Check if this is a connection error that should be retried
                is_connection_error = self.isConnectionError(err)

                if not is_connection_error:
                    # Swallow error if locally not paused or not closing since we did not force a disconnection
                    if not (self.paused or self.closing):
                        self.emit("error", err)

                    if only_emit_error:
                        # Without a short backoff a non-connection error
                        # that keeps happening (e.g. a misconfigured script
                        # or a transient Redis error type we don't classify
                        # as a connection error yet) would cause the outer
                        # worker loop to re-enter retryIfFailed immediately
                        # and busy-loop the CPU. Sleep briefly here so the
                        # retry rate stays bounded. See issue #3103.
                        if not self.closing and not self.closed:
                            await asyncio.sleep(short_retry_delay)
                        return None
                    else:
                        raise err
                else:
                    # For connection errors, wait and retry
                    if delay_in_ms and not self.closing and not self.closed:
                        await asyncio.sleep(delay_in_ms / 1000.0)

                    retry += 1
                    if retry >= max_retries:
                        # If we've reached max retries, raise the last error
                        raise err

        return None

    def isConnectionError(self, error: Exception) -> bool:
        """
        Check if an error is a connection-related error that should trigger a
        retry with backoff rather than being surfaced to the user.

        This mirrors the Node.js worker's `isNotConnectionError` check. We
        deliberately classify a broad range of transient failures as
        connection errors so that losing the Redis server does not cause the
        worker to busy-loop (see issue #3103). In particular, Redis client
        libraries can surface a dropped connection as `ConnectionError`,
        `TimeoutError`, `BusyLoadingError`, or even a bare `OSError` /
        `asyncio.TimeoutError` depending on where the failure occurs.
        """
        if isinstance(
            error,
            (
                RedisConnectionError,
                RedisTimeoutError,
                BusyLoadingError,
                ConnectionRefusedError,
                ConnectionResetError,
                asyncio.TimeoutError,
            ),
        ):
            return True

        if self.opts.get("backend") == "postgres" and isinstance(
            error, _postgres_connection_error_types()
        ):
            return True

        # DNS or socket failures raised before the redis client has a
        # chance to wrap them surface as a plain OSError. Match either
        # error.errno, any [Errno N] embedded in the message string, or
        # a known mnemonic / human-readable fragment (some failure paths
        # emit only "ECONNREFUSED" / "Connection refused" with no errno).
        if isinstance(error, OSError):
            if error.errno in TRANSIENT_ERRNOS:
                return True
            message = str(error)
            if any(
                int(n) in TRANSIENT_ERRNOS
                for n in _ERRNO_PATTERN.findall(message)
            ):
                return True
            return any(fragment in message for fragment in _TRANSIENT_MESSAGE_FRAGMENTS)

        return False

    async def extendLocks(self):
        # Renew all the locks for the jobs that are still active
        try:
            job_ids = []
            tokens = []
            for job, token in self.jobs:
                job_ids.append(job.id)
                tokens.append(token)
            result = await self.backend.extendLocks(job_ids, tokens, self.opts.get("lockDuration"))

            # result includes job IDs with locks that may not have been renewed.
            # We should emit an error for each of those jobs.
            #    for jobId in result:
            #    self.emit("error", "could not renew lock for job " + jobId)

        except Exception:
            logger.error("Failed to extend job locks", exc_info=True)

    async def runStalledJobsCheck(self):
        try:
            stalled = await self.backend.moveStalledJobsToWait(self.opts.get("maxStalledCount"), self.opts.get("stalledInterval"))
            for jobId in stalled:
                self.emit("stalled", jobId)

        except Exception as e:
            self.emit('error', e)

    async def close(self, force: bool = False):
        """
        Closes the worker and related redis connections.

        Unless forced, wait for current jobs and any jobs claimed by
        in-flight fetches to finish before closing the backend.
        """
        self.closing = True
        self.paused = False
        self.resume_event.set()
        self._wakeUpRateLimitWait()
        if self.waiting:
            self.waiting.cancel()

        if force:
            self.forceClosing = True
            # Processors may catch cancellation and outlive the backend.
            if self.running:
                self.stalledCheckTimer.stop()
            # Abort cooperating processors first so they can observe a
            # meaningful `reason` via their AbortSignal before the
            # underlying tasks are cancelled below. Non-cooperating
            # processors are still preempted by `cancelProcessing()`.
            self.lockManager.cancel_all_jobs("worker force-closed")
            self.cancelProcessing()

        async def teardown():
            if not force:
                # An in-flight fetch can become a new processor after close()
                # starts. Wait until run() can no longer add tasks.
                if self.running:
                    await self._run_loop_stopped.wait()
                if self.processing:
                    await asyncio.wait(self.processing, return_when=asyncio.ALL_COMPLETED)
            await self.lockManager.close()
            try:
                await self.backend.close(force=force)
            except Exception as err:
                self.emit('error', err)
            self.closed = True
            self.emit('closed')

        teardown_task = asyncio.ensure_future(teardown())
        cancelled = False
        while True:
            try:
                await asyncio.shield(teardown_task)
                break
            except asyncio.CancelledError:
                # A canceled teardown task raises at once on every await;
                # stop waiting instead of spinning on it.
                if teardown_task.cancelled():
                    raise
                cancelled = True

        if cancelled:
            raise asyncio.CancelledError()

    async def pause(self, do_not_wait_active: bool = False):
        """
        Pauses the worker, preventing it from processing new jobs.

        This method waits for current jobs to finalize before returning.
        """
        cancelled = False
        if not self.paused:
            self.paused = True
            self.resume_event.clear()
            self._wakeUpRateLimitWait()
            if self.waiting and not self.waiting.done():
                self.waiting.cancel()
            if not do_not_wait_active and len(self.processing) > 0:
                # Ensure in-flight jobs finish before 'paused' is emitted, even if
                # this task is cancelled (once or repeatedly) while waiting.
                wait_for_processing = asyncio.ensure_future(
                    asyncio.wait(self.processing, return_when=asyncio.ALL_COMPLETED)
                )
                while True:
                    try:
                        await asyncio.shield(wait_for_processing)
                        break
                    except asyncio.CancelledError:
                        # Same as in close(): never spin on a canceled wait task.
                        if wait_for_processing.cancelled():
                            raise
                        cancelled = True
        self.emit('paused')

        if cancelled:
            raise asyncio.CancelledError()

    def resume(self):
        """
        Resumes processing of this worker (if paused).
        """
        if self.paused:
            self.paused = False
            self.resume_event.set()
            self.emit('resumed')

    def cancelProcessing(self):
        for job in self.processing:
            if not job.done():
                job.cancel()

    def cancelJob(self, job_id: str, reason: str | None = None) -> bool:
        """
        Cancel a specific in-flight job by aborting its `AbortSignal`.

        Returns True if the job is tracked and an `AbortController` was
        allocated for it (i.e. the processor was declared with a 3rd
        `signal` parameter), False otherwise. Cancellation is cooperative:
        the processor must observe `signal.aborted` (or await
        `signal.wait()`) to actually short-circuit. Mirrors
        `Worker.cancelJob` from the Node.js implementation.
        """
        return self.lockManager.cancel_job(job_id, reason)

    def cancelAllJobs(self, reason: str | None = None) -> None:
        """Abort the signals of all currently tracked jobs. Has no effect
        on jobs whose processors did not opt into the `signal` argument."""
        self.lockManager.cancel_all_jobs(reason)


def _processor_accepts_signal(processor) -> bool:
    """Return True if `processor` declares a 3rd positional parameter
    (the `AbortSignal`). Falls back to False for builtins / C callables
    whose signature cannot be inspected.

    Variadic handling: `*args` is treated as opt-in because the worker
    invokes the processor positionally. `**kwargs` is NOT opt-in for
    the same reason — the signal is passed as a positional argument and
    a processor that only declares `**kwargs` could not bind it without
    a named `signal=` keyword (which the worker does not use)."""
    if processor is None:
        return False
    try:
        sig = inspect.signature(processor)
    except (TypeError, ValueError):
        return False
    positional = 0
    for param in sig.parameters.values():
        if param.kind in (
            inspect.Parameter.POSITIONAL_ONLY,
            inspect.Parameter.POSITIONAL_OR_KEYWORD,
        ):
            positional += 1
        elif param.kind == inspect.Parameter.VAR_POSITIONAL:
            return True
    return positional >= 3


async def getCompleted(task_set: set, emit_callback) -> tuple[list[Job], set]:
    if not task_set:
        await asyncio.sleep(0)
        return [], set()
    job_set, pending = await asyncio.wait(task_set, return_when=asyncio.FIRST_COMPLETED)
    jobs = [extract_result(job_task, emit_callback) for job_task in job_set]
    # we filter `None` out to remove:
    # a) an empty 'completed jobs' list; and
    # b) a failed extract_result
    jobs = list(filter(lambda j: j is not None, jobs))
    return jobs, pending
