"""
Tests for the LockManager class and its integration with Worker.

Validates that:
  1. A long-running job (longer than lockDuration) survives because the
     LockManager renews its lock atomically via the extendLocks Lua script.
  2. The worker emits `locksRenewed` events while a job is in flight.
  3. Tracked-job count returns to 0 after completion (no leaks).
"""

from asyncio import Future
import asyncio
import os
import unittest
from uuid import uuid4

import redis.asyncio as redis
from redis.cluster import block_pipeline_command

from bullmq import Job, Queue, Worker
from bullmq.lock_manager import LockManager


queueName = ""
prefix = os.environ.get("BULLMQ_TEST_PREFIX") or "bull"


class _ClusterLikePipeline:
    """Mimics redis-py's cluster pipeline, which refuses pipelined EVALSHA."""

    evalsha = block_pipeline_command("evalsha")

class TestLockManager(unittest.IsolatedAsyncioTestCase):

    def setUp(self):
        global queueName
        queueName = f"__test_queue__{uuid4().hex}"

    async def asyncTearDown(self):
        connection = redis.Redis(host="localhost")
        await connection.flushdb()
        await connection.aclose()

    async def test_long_running_job_survives_lock_renewal(self):
        """A processor running longer than lockDuration must not be moved to
        stalled, because LockManager renews the lock on time."""
        queue = Queue(queueName, {"prefix": prefix})
        await queue.add("long", {"foo": "bar"})

        async def process(job: Job, token: str):
            # Sleep ~2.5x the lock duration to force at least one renewal.
            await asyncio.sleep(2.5)
            return "done"

        worker = Worker(
            queueName,
            process,
            {
                "prefix": prefix,
                "lockDuration": 1000,
                "lockRenewTime": 500,
            },
        )

        completed = Future()
        worker.on("completed", lambda job, result: completed.set_result(result))

        result = await completed
        self.assertEqual(result, "done")

        await worker.close()
        await queue.close()

    async def test_locks_renewed_event_emitted(self):
        """The worker should emit `locksRenewed` at least once while a job is
        in progress longer than the renewal window."""
        queue = Queue(queueName, {"prefix": prefix})
        await queue.add("renew", {"foo": "bar"})

        renew_events = []

        async def process(job: Job, token: str):
            await asyncio.sleep(2.0)
            return "ok"

        worker = Worker(
            queueName,
            process,
            {
                "prefix": prefix,
                "lockDuration": 1000,
                "lockRenewTime": 500,
            },
        )

        worker.on("locksRenewed", lambda payload: renew_events.append(payload))

        completed = Future()
        worker.on("completed", lambda job, result: completed.set_result(result))

        await completed
        # Give the loop a tick to flush any pending event handlers.
        await asyncio.sleep(0.05)

        self.assertGreaterEqual(len(renew_events), 1)
        first = renew_events[0]
        self.assertIn("count", first)
        self.assertIn("jobIds", first)
        self.assertGreaterEqual(first["count"], 1)

        await worker.close()
        await queue.close()

    async def test_tracked_jobs_cleared_after_completion(self):
        """After a job completes, the LockManager should no longer track it."""
        queue = Queue(queueName, {"prefix": prefix})
        await queue.add("clean", {"foo": "bar"})

        async def process(job: Job, token: str):
            return "done"

        worker = Worker(
            queueName,
            process,
            {
                "prefix": prefix,
                "lockDuration": 1000,
                "lockRenewTime": 500,
            },
        )

        completed = Future()
        worker.on("completed", lambda job, result: completed.set_result(None))

        await completed
        # Give the finally-block a chance to run untrack_job().
        await asyncio.sleep(0.05)

        self.assertEqual(worker.lockManager.get_active_job_count(), 0)

        await worker.close()
        await queue.close()

    async def test_lock_manager_closes_idempotently(self):
        """Calling close() twice must not raise."""
        queue = Queue(queueName, {"prefix": prefix})

        async def process(job: Job, token: str):
            return "done"

        worker = Worker(queueName, process, {"prefix": prefix})

        await worker.lockManager.close()
        await worker.lockManager.close()  # second close must be a no-op

        await worker.close()
        await queue.close()

    async def test_extend_locks_does_not_pipeline_lua_scripts(self):
        """Redis Cluster blocks EVALSHA inside pipelines, so renewing locks must
        run the single extendLocks script rather than pipelining extendLock."""
        queue = Queue(queueName, {"prefix": prefix})
        job = await queue.add("renew", {"foo": "bar"})
        renewals = Future()

        async def process(job: Job, token: str):
            conn = worker.backend.connection.conn
            conn.pipeline = lambda *args, **kwargs: _ClusterLikePipeline()
            try:
                renewed = await worker.backend.extendLocks([job.id], [token], 30000)
                rejected = await worker.backend.extendLocks([job.id], ["not-the-token"], 30000)
                renewals.set_result((renewed, rejected))
            except Exception as error:
                renewals.set_exception(error)
            finally:
                del conn.pipeline
            return "ok"

        worker = Worker(queueName, process, {"prefix": prefix})

        try:
            renewed, rejected = await renewals
            self.assertEqual(renewed, [])
            self.assertEqual(rejected, [job.id])
        finally:
            await worker.close()
            await queue.close()


    async def test_rerun_keeps_lock_when_earlier_run_of_same_job_finishes(self):
        """When a lock is lost while the processor keeps running, the job is
        picked up again in another slot of the same worker. The earlier run
        finishing must not stop lock renewal for the newer run."""
        queue = Queue(queueName, {"prefix": prefix})
        await queue.add("rerun", {"foo": "bar"})

        tokens = []
        second_run_started = asyncio.Event()
        run2_tracked = []

        async def process(job: Job, token: str):
            tokens.append(token)
            run = len(tokens)
            if run == 1:
                # Lose the lock while the processor keeps running.
                await queue.client.delete(queue.toKey(f"{job.id}:lock"))
                await second_run_started.wait()
                await asyncio.sleep(0.2)
                return "run 1"
            if run == 2:
                second_run_started.set()
                await asyncio.sleep(0.3)
                run2_tracked.append(job.id in worker.lockManager.get_tracked_job_ids())
                # Outlive more than two lock durations: only lock renewal keeps
                # this run from stalling again.
                await asyncio.sleep(2.5)
                return "run 2"
            return f"run {run}"

        worker = Worker(
            queueName,
            process,
            {
                "prefix": prefix,
                "concurrency": 2,
                "lockDuration": 1000,
                "stalledInterval": 250,
                "maxStalledCount": 10,
            },
        )
        worker.on("error", lambda *args: None)

        completed = Future()
        worker.on(
            "completed",
            lambda job, result: completed.done() or completed.set_result((job, result)),
        )

        job, result = await asyncio.wait_for(completed, 15)

        self.assertEqual(len(tokens), 2)
        self.assertNotEqual(tokens[0], tokens[1])
        self.assertEqual(run2_tracked, [True])
        self.assertEqual(result, "run 2")

        await worker.close()
        await queue.close()


    async def test_concurrent_slots_get_distinct_tokens(self):
        """Fetches scheduled in the same loop pass must each capture their own
        token, otherwise concurrent runs share one and token checks cannot
        tell them apart."""
        queue = Queue(queueName, {"prefix": prefix})
        for i in range(3):
            await queue.add("slot", {"i": i})

        tokens = []
        all_started = asyncio.Event()

        async def process(job: Job, token: str):
            tokens.append(token)
            if len(tokens) == 3:
                all_started.set()
            await asyncio.wait_for(all_started.wait(), 5)
            return "done"

        worker = Worker(queueName, process, {"prefix": prefix, "concurrency": 3})

        completed = []
        done = Future()

        def on_completed(job, result):
            completed.append(job.id)
            if len(completed) == 3 and not done.done():
                done.set_result(None)

        worker.on("completed", on_completed)
        await asyncio.wait_for(done, 10)

        self.assertEqual(len(set(tokens)), 3)

        await worker.close()
        await queue.close()


class TestLockManagerUntrack(unittest.TestCase):

    def test_untrack_job_ignores_earlier_run_with_different_token(self):
        """A finished run must not untrack a newer run of the same job."""
        manager = LockManager(None, 1000, 2000, "worker-1")

        manager.track_job("job-1", "token-1", 1)
        manager.track_job("job-1", "token-2", 1)
        self.assertEqual(manager.get_active_job_count(), 1)

        manager.untrack_job("job-1", "token-1")
        self.assertEqual(manager.get_tracked_job_ids(), ["job-1"])
        self.assertEqual(manager.tracked_jobs["job-1"]["token"], "token-2")

        manager.untrack_job("job-1", "token-2")
        self.assertEqual(manager.get_active_job_count(), 0)

    def test_untrack_job_without_token_removes_entry(self):
        manager = LockManager(None, 1000, 2000, "worker-1")

        manager.track_job("job-1", "token-1", 1)
        manager.untrack_job("job-1")
        self.assertEqual(manager.get_active_job_count(), 0)

        # Untracking an unknown job is a no-op.
        manager.untrack_job("job-1", "token-1")


if __name__ == "__main__":
    unittest.main()
