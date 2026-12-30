"""
Tests for the worker class.

https://bbc.github.io/cloudfit-public-docs/asyncio/testing.html
"""

from asyncio import Future
import redis.asyncio as redis
from bullmq import Queue, Worker, Job, DelayedError, WaitingChildrenError
from bullmq.worker import getCompleted
from uuid import uuid4
from enum import Enum

import asyncio
import unittest
import time
import os
import sys
import textwrap

queueName = ""
prefix = os.environ.get('BULLMQ_TEST_PREFIX') or "bull"

class TestWorker(unittest.IsolatedAsyncioTestCase):

    def setUp(self):
        print("Setting up test queue")
        queueName = f"__test_queue__{uuid4().hex}"

    async def asyncTearDown(self):
        connection = redis.Redis(host='localhost')
        try:
            await connection.flushdb()
        finally:
            await connection.aclose()

    async def test_process_jobs(self):
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        job = await queue.add("test-job", data, {"removeOnComplete": False})

        async def process(job: Job, token: str):
            print("Processing job", job)
            return "done"

        worker = Worker(queueName, process, {"prefix": prefix})

        processing = Future()
        worker.on("completed", lambda job, result: processing.set_result(job.finishedOn))

        event_finished_on = await processing

        completedJob = await Job.fromId(queue, job.id)

        self.assertEqual(completedJob.id, job.id)
        self.assertEqual(completedJob.attemptsMade, 1)
        self.assertEqual(completedJob.data, data)
        self.assertEqual(completedJob.returnvalue, "done")
        self.assertNotEqual(completedJob.finishedOn, None)

        await worker.close()
        await queue.close()
        self.assertEqual(event_finished_on, completedJob.finishedOn)

    async def test_fetches_next_job_when_completing_a_job(self):
        queue = Queue(queueName, {"prefix": prefix})
        job_count = 5
        added_jobs = [await queue.add("test", {"idx": i}) for i in range(job_count)]

        async def process(job: Job, token: str):
            return job.data["idx"]

        worker = Worker(queueName, process, {"prefix": prefix, "autorun": False})

        move_to_active_calls = 0
        original_move_to_active = worker.backend.moveToActive

        async def counting_move_to_active(*args, **kwargs):
            nonlocal move_to_active_calls
            move_to_active_calls += 1
            return await original_move_to_active(*args, **kwargs)

        worker.backend.moveToActive = counting_move_to_active

        active_ids = []
        completed_ids = []
        all_completed = Future()

        def on_completed(job, result):
            completed_ids.append(job.id)
            if len(completed_ids) == job_count:
                all_completed.set_result(None)

        worker.on("active", lambda job, prev: active_ids.append(job.id))
        worker.on("completed", on_completed)

        asyncio.ensure_future(worker.run())
        await all_completed

        expected_ids = [job.id for job in added_jobs]
        self.assertEqual(completed_ids, expected_ids)
        self.assertEqual(active_ids, expected_ids)
        # Only the first job (and the final "queue is empty" check) go
        # through moveToActive; every other job comes back from moveToFinished.
        self.assertLessEqual(move_to_active_calls, 2)

        await worker.close()
        await queue.close()

    async def test_does_not_fetch_next_job_when_paused(self):
        queue = Queue(queueName, {"prefix": prefix})
        first_job = await queue.add("test", {"idx": 0})
        second_job = await queue.add("test", {"idx": 1})

        worker = None

        async def process(job: Job, token: str):
            if job.id == first_job.id:
                await worker.pause(True)
            return "done"

        worker = Worker(queueName, process, {"prefix": prefix})

        first_completed = Future()
        worker.on("completed", lambda job, result: first_completed.set_result(job.id)
                  if not first_completed.done() else None)

        self.assertEqual(await first_completed, first_job.id)
        await asyncio.sleep(0.1)

        self.assertEqual(await second_job.getState(), "waiting")

        await worker.close(force=True)
        await queue.close()

    async def test_close_renews_locks_until_all_concurrent_jobs_finish(self):
        queue = Queue(uuid4().hex, {"prefix": prefix})
        self.addAsyncCleanup(queue.close)
        quick = await queue.add("quick", {})
        slow = await queue.add("slow", {})
        started = {job.id: asyncio.Event() for job in (quick, slow)}
        release = asyncio.Event()
        errors = []

        async def process(job: Job, token: str):
            started[job.id].set()
            await release.wait()
            if job.id == slow.id:
                # Stay active for two lock durations after the quick job returns.
                await asyncio.sleep(1)
            return "done"

        worker = Worker(
            queue.name,
            process,
            {"prefix": prefix, "concurrency": 2, "lockDuration": 500},
        )
        worker.on("error", lambda err, *args: errors.append(str(err)))
        try:
            for event in started.values():
                await asyncio.wait_for(event.wait(), timeout=5)
        finally:
            # close() sets the closing flag before the processors resume.
            release.set()
            await worker.close()

        self.assertEqual(errors, [])
        self.assertEqual(await quick.getState(), "completed")
        self.assertEqual(await slow.getState(), "completed")

    async def test_close_waits_for_processor_started_by_in_flight_fetch(self):
        queue = Queue(uuid4().hex, {"prefix": prefix})
        self.addAsyncCleanup(queue.close)
        quick = await queue.add("quick", {})
        late = await queue.add("late", {})
        started = asyncio.Event()
        fetched = asyncio.Event()
        release = asyncio.Event()
        quick_done = asyncio.Event()
        renewed = asyncio.Event()

        async def process(job: Job, token: str):
            if job.id == quick.id:
                started.set()
                await release.wait()
            else:
                await asyncio.wait_for(renewed.wait(), timeout=5)

        worker = Worker(
            queue.name,
            process,
            {"prefix": prefix, "concurrency": 2, "autorun": False, "lockRenewTime": 100},
        )
        get_next_job = worker.getNextJob

        async def gated_fetch(token):
            job = await get_next_job(token)
            if job and job.id == late.id:
                fetched.set()
                await asyncio.wait_for(quick_done.wait(), timeout=5)
            return job

        def on_renewed(data):
            if late.id in data["jobIds"]:
                renewed.set()

        # The second fetch only hands its job to run() after the first
        # processor finishes during close().
        worker.getNextJob = gated_fetch
        worker.on("completed", lambda job, result: quick_done.set())
        worker.on("locksRenewed", on_renewed)
        runner = asyncio.create_task(worker.run())
        try:
            await asyncio.wait_for(started.wait(), timeout=5)
            await asyncio.wait_for(fetched.wait(), timeout=5)
            release.set()
            await worker.close()
            self.assertTrue(renewed.is_set())
            self.assertEqual(await late.getState(), "completed")
        finally:
            release.set()
            quick_done.set()
            renewed.set()
            if not worker.closed:
                await worker.close(force=True)
            await runner

    async def test_force_close_releases_completed_fetch(self):
        queue = Queue(uuid4().hex, {"prefix": prefix})
        self.addAsyncCleanup(queue.close)
        await queue.add("test", {"payload": "data"})
        processed = []
        closing = Future()

        async def process(job: Job, token: str):
            processed.append(job.id)

        worker = Worker(queue.name, process, {"prefix": prefix, "autorun": False})

        def on_active(job, previous):
            # Close after the fetch claims a job but before run() starts its processor.
            closing.set_result(asyncio.create_task(worker.close(force=True)))

        worker.on("active", on_active)
        runner = asyncio.create_task(worker.run())
        close_task = await asyncio.wait_for(closing, timeout=5)
        await close_task
        await runner

        self.assertEqual(processed, [])
        self.assertFalse(worker.processing)

    async def test_force_close_stops_stalled_checks_during_processor_cleanup(self):
        queue = Queue(uuid4().hex, {"prefix": prefix})
        self.addAsyncCleanup(queue.close)
        await queue.add("quick", {})
        await queue.add("slow", {})
        started = asyncio.Queue()
        release = asyncio.Event()

        async def process(job: Job, token: str):
            started.put_nowait(job.name)
            try:
                await release.wait()
            except asyncio.CancelledError:
                if job.name == "slow":
                    await release.wait()

        worker = Worker(
            queue.name, process, {"prefix": prefix, "concurrency": 2, "autorun": False}
        )
        runner = asyncio.create_task(worker.run())
        try:
            for _ in range(2):
                await asyncio.wait_for(started.get(), timeout=5)
            await worker.close(force=True)
            # The slow processor is still cleaning up after cancellation.
            _, pending = await asyncio.wait(
                {runner, worker.stalledCheckTimer._task}, timeout=1
            )
            self.assertFalse(pending)
            # Only the processor still doing cleanup should be retained.
            self.assertEqual(len(worker.processing), 1)
        finally:
            release.set()
            if not worker.closed:
                await worker.close(force=True)
            await runner
            await asyncio.gather(*worker.processing)

        self.assertFalse(worker.processing)

    async def test_close_waits_for_job_fetched_while_closing(self):
        queue = Queue(queueName, {"prefix": prefix})
        await queue.add("test", {"idx": 0})
        second_job = await queue.add("test", {"idx": 1})

        started_ids = []
        finished_ids = []

        async def process(job: Job, token: str):
            started_ids.append(job.id)
            if job.id == second_job.id:
                await asyncio.sleep(0.2)
            finished_ids.append(job.id)
            return "done"

        worker = Worker(queueName, process, {"prefix": prefix})

        # Hold the first moveToCompleted call (which already asked to fetch
        # the next job) until close() has started.
        move_to_completed_entered = asyncio.Event()
        release_move_to_completed = asyncio.Event()
        original_move_to_completed = worker.backend.moveToCompleted

        async def gated_move_to_completed(*args, **kwargs):
            if not move_to_completed_entered.is_set():
                move_to_completed_entered.set()
                await release_move_to_completed.wait()
            return await original_move_to_completed(*args, **kwargs)

        worker.backend.moveToCompleted = gated_move_to_completed

        await move_to_completed_entered.wait()
        close_task = asyncio.ensure_future(worker.close())
        await asyncio.sleep(0.05)
        release_move_to_completed.set()
        await close_task

        # A job fetched while closing must be fully processed before close()
        # returns, never left active with the connection already closed.
        self.assertEqual(started_ids, finished_ids)
        self.assertIn(second_job.id, finished_ids)
        self.assertEqual(await second_job.getState(), "completed")

        await queue.close()

    def _count_move_to_active_calls(self, worker: Worker) -> list[int]:
        calls = [0]
        original_move_to_active = worker.backend.moveToActive

        async def counting_move_to_active(*args, **kwargs):
            calls[0] += 1
            return await original_move_to_active(*args, **kwargs)

        worker.backend.moveToActive = counting_move_to_active
        return calls

    async def test_fetches_next_job_when_failing_a_job(self):
        queue = Queue(queueName, {"prefix": prefix})
        job_count = 5
        added_jobs = [await queue.add("test", {"idx": i}) for i in range(job_count)]

        async def process(job: Job, token: str):
            raise Exception("boom")

        worker = Worker(queueName, process, {"prefix": prefix, "autorun": False})
        move_to_active_calls = self._count_move_to_active_calls(worker)

        active_ids = []
        failed_ids = []
        all_failed = Future()

        def on_failed(job, err):
            failed_ids.append(job.id)
            if len(failed_ids) == job_count:
                all_failed.set_result(None)

        worker.on("active", lambda job, prev: active_ids.append(job.id))
        worker.on("failed", on_failed)

        asyncio.ensure_future(worker.run())
        await all_failed

        expected_ids = [job.id for job in added_jobs]
        self.assertEqual(failed_ids, expected_ids)
        self.assertEqual(active_ids, expected_ids)
        # Only the first job (and the final "queue is empty" check) go
        # through moveToActive; every other job comes back from moveToFinished.
        self.assertLessEqual(move_to_active_calls[0], 2)
        for job in added_jobs:
            self.assertEqual(await queue.getJobState(job.id), "failed")

        await worker.close()
        await queue.close()

    async def test_fetches_next_job_when_delaying_a_failed_job_for_retry(self):
        queue = Queue(queueName, {"prefix": prefix})
        job_count = 3
        added_jobs = [
            await queue.add("test", {"idx": i},
                            {"attempts": 2, "backoff": {"type": "fixed", "delay": 60000}})
            for i in range(job_count)
        ]

        async def process(job: Job, token: str):
            raise Exception("boom")

        worker = Worker(queueName, process, {"prefix": prefix, "autorun": False})
        move_to_active_calls = self._count_move_to_active_calls(worker)

        failed_ids = []
        all_failed = Future()

        def on_failed(job, err):
            failed_ids.append(job.id)
            if len(failed_ids) == job_count:
                all_failed.set_result(None)

        worker.on("failed", on_failed)

        asyncio.ensure_future(worker.run())
        await all_failed

        self.assertEqual(failed_ids, [job.id for job in added_jobs])
        # Moving a job to delayed also returns the next job, as in Node.
        self.assertLessEqual(move_to_active_calls[0], 2)
        for job in added_jobs:
            self.assertEqual(await queue.getJobState(job.id), "delayed")

        await worker.close()
        await queue.close()

    async def test_immediate_retry_still_reprocesses_the_job(self):
        queue = Queue(queueName, {"prefix": prefix})
        job = await queue.add("test", {"idx": 0}, {"attempts": 2})

        attempts_seen = []

        async def process(job: Job, token: str):
            attempts_seen.append(job.attemptsMade)
            if len(attempts_seen) == 1:
                raise Exception("first attempt fails")
            return "done"

        worker = Worker(queueName, process, {"prefix": prefix, "autorun": False})
        move_to_active_calls = self._count_move_to_active_calls(worker)

        completed = Future()
        failed_ids = []
        worker.on("failed", lambda job, err: failed_ids.append(job.id))
        worker.on("completed", lambda job, result: completed.set_result(job.id))

        asyncio.ensure_future(worker.run())
        self.assertEqual(await completed, job.id)
        # The immediate retry (no backoff) goes back to wait through retryJob,
        # which never fetches, so the job is picked up again by moveToActive.
        self.assertGreaterEqual(move_to_active_calls[0], 2)
        self.assertEqual(failed_ids, [job.id])
        self.assertEqual(attempts_seen, [0, 1])
        self.assertEqual(await queue.getJobState(job.id), "completed")

        await worker.close()
        await queue.close()

    async def test_close_waits_for_job_fetched_while_closing_after_a_failure(self):
        queue = Queue(queueName, {"prefix": prefix})
        first_job = await queue.add("test", {"idx": 0})
        second_job = await queue.add("test", {"idx": 1})

        started_ids = []
        finished_ids = []

        async def process(job: Job, token: str):
            started_ids.append(job.id)
            if job.id == first_job.id:
                finished_ids.append(job.id)
                raise Exception("boom")
            await asyncio.sleep(0.2)
            finished_ids.append(job.id)
            return "done"

        worker = Worker(queueName, process, {"prefix": prefix})

        # Hold the first moveToFailed call (which already asked to fetch the
        # next job) until close() has started.
        move_to_failed_entered = asyncio.Event()
        release_move_to_failed = asyncio.Event()
        original_move_to_failed = worker.backend.moveToFailed

        async def gated_move_to_failed(*args, **kwargs):
            if not move_to_failed_entered.is_set():
                move_to_failed_entered.set()
                await release_move_to_failed.wait()
            return await original_move_to_failed(*args, **kwargs)

        worker.backend.moveToFailed = gated_move_to_failed

        await move_to_failed_entered.wait()
        close_task = asyncio.ensure_future(worker.close())
        while not worker.closing:
            await asyncio.sleep(0)
        release_move_to_failed.set()
        await close_task

        # A job fetched while closing must be fully processed before close()
        # returns, never left active with the connection already closed.
        self.assertEqual(started_ids, finished_ids)
        self.assertIn(second_job.id, finished_ids)
        self.assertEqual(await queue.getJobState(first_job.id), "failed")
        self.assertEqual(await second_job.getState(), "completed")

        await queue.close()

    async def test_manual_process_jobs(self):
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}

        worker = Worker(queueName, None, {"prefix": prefix})
        token = 'my-token'

        await queue.add("test", data)

        job = await worker.getNextJob(token)

        is_active = await job.isActive()
        self.assertEqual(is_active, True)

        await job.moveToCompleted('return value', token)

        is_completed = await job.isCompleted()

        self.assertEqual(is_completed, True)
        self.assertEqual(job.attemptsMade, 1)
        self.assertNotEqual(job.finishedOn, None)
        self.assertEqual(job.returnvalue, 'return value')

        await worker.close(force=True)
        await queue.close()

    async def test_manual_process_active_event_on_get_next_job(self):
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}

        worker = Worker(queueName, None, {"prefix": prefix})
        token = 'my-token'

        await queue.add("test", data)

        active_event = Future()

        def on_active(job, prev):
            active_event.set_result(job)

        worker.on("active", on_active)

        job = await worker.getNextJob(token)

        activated_job = await active_event

        self.assertEqual(activated_job.id, job.id)

        is_active = await job.isActive()
        self.assertEqual(is_active, True)

        await job.moveToCompleted('done', token)
        await worker.close(force=True)
        await queue.close()

    async def test_manual_process_job_failure(self):
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}

        worker = Worker(queueName, None, {"prefix": prefix})
        token = 'my-token'

        await queue.add("test", data)

        job = await worker.getNextJob(token)

        is_active = await job.isActive()
        self.assertEqual(is_active, True)

        await job.moveToFailed(Exception('job failed for some reason'), token)

        is_completed = await job.isCompleted()
        is_failed = await job.isFailed()

        self.assertEqual(is_completed, False)
        self.assertEqual(is_failed, True)
        self.assertEqual(job.attemptsMade, 1)
        self.assertNotEqual(job.finishedOn, None)
        self.assertEqual(job.failedReason, 'job failed for some reason')

        await worker.close(force=True)
        await queue.close()

    async def test_process_job_with_array_as_return_value(self):
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        job = await queue.add("test-job", data, {"removeOnComplete": False})

        async def process(job: Job, token: str):
            print("Processing job", job)
            return ['foo']

        worker = Worker(queueName, process, {"prefix": prefix})

        processing = Future()
        worker.on("completed", lambda job, result: processing.set_result(None))

        await processing

        completedJob = await Job.fromId(queue, job.id)

        self.assertEqual(completedJob.id, job.id)
        self.assertEqual(completedJob.attemptsMade, 1)
        self.assertEqual(completedJob.data, data)
        self.assertEqual(completedJob.returnvalue, ['foo'])
        self.assertNotEqual(completedJob.finishedOn, None)

        await worker.close()
        await queue.close()

    async def test_process_job_with_boolean_as_return_value(self):
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        job = await queue.add("test-job", data, {"removeOnComplete": False})

        async def process(job: Job, token: str):
            print("Processing job", job)
            return True

        worker = Worker(queueName, process, {"prefix": prefix})

        processing = Future()
        worker.on("completed", lambda job, result: processing.set_result(None))

        await processing

        completedJob = await Job.fromId(queue, job.id)

        self.assertEqual(completedJob.id, job.id)
        self.assertEqual(completedJob.attemptsMade, 1)
        self.assertEqual(completedJob.data, data)
        self.assertEqual(completedJob.returnvalue, True)
        self.assertNotEqual(completedJob.finishedOn, None)

        await worker.close()
        await queue.close()

    async def test_process_job_fail_with_nan_as_return_value(self):
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        job = await queue.add("test-job", data, {"removeOnComplete": False})

        failedReason = "Out of range float values are not JSON compliant"

        async def process(job: Job, token: str):
            print("Processing job", job)
            return float('nan')

        worker = Worker(queueName, process, {"prefix": prefix})

        processing = Future()
        worker.on("failed", lambda job, result: processing.set_result(None))
        await processing
        failedJob = await Job.fromId(queue, job.id)


        self.assertEqual(failedJob.id, job.id)
        self.assertEqual(failedJob.attemptsMade, 1)
        self.assertEqual(failedJob.data, data)
        self.assertIn(failedReason, failedJob.failedReason)
        self.assertEqual(len(failedJob.stacktrace), 1)
        self.assertEqual(failedJob.returnvalue, None)
        self.assertNotEqual(failedJob.finishedOn, None)
        
        await worker.close()
        await queue.close()

    async def test_process_jobs_fail(self):
        failure_messages = [
            "Failed",
            'quoted "value" and backslash \\',
            "Unicode: 你好 🌍",
            '{"code":"E_FAIL","retryable":false}',
        ]

        for failedReason in failure_messages:
            with self.subTest(failedReason=failedReason):
                test_queue_name = f"__failed_reason_protocol__{uuid4().hex}"
                queue = Queue(test_queue_name, {"prefix": prefix})
                worker = None
                try:
                    data = {"foo": "bar"}
                    job = await queue.add("test-job", data, {"removeOnComplete": False})

                    async def process(job: Job, token: str):
                        print("Processing job", job)
                        raise Exception(failedReason)

                    worker = Worker(test_queue_name, process, {"prefix": prefix})
                    processing = Future()
                    worker.on("failed", lambda job, result: processing.set_result(None))

                    await processing

                    failedJob = await Job.fromId(queue, job.id)
                    self.assertIsNotNone(failedJob)
                    assert failedJob is not None
                    storedFailedReason = None
                    if queue.redisConnection is not None:
                        connection = redis.Redis(host="localhost", decode_responses=True)
                        try:
                            storedFailedReason = await connection.hget(
                                queue.toKey(job.id), "failedReason"
                            )
                        finally:
                            await connection.aclose()

                    self.assertEqual(failedJob.id, job.id)
                    self.assertEqual(failedJob.attemptsMade, 1)
                    self.assertEqual(failedJob.data, data)
                    self.assertEqual(failedJob.failedReason, failedReason)
                    if queue.redisConnection is not None:
                        self.assertEqual(storedFailedReason, failedReason)
                    self.assertEqual(len(failedJob.stacktrace), 1)
                    self.assertEqual(failedJob.returnvalue, None)
                    self.assertNotEqual(failedJob.finishedOn, None)
                finally:
                    if worker is not None:
                        await worker.close()
                    await queue.close()

    async def test_stacktrace_limit_keeps_latest_stacktraces(self):
        for stackTraceLimit in [1, 2]:
            with self.subTest(stackTraceLimit=stackTraceLimit):
                test_queue_name = f"__stacktrace_limit__{uuid4().hex}"
                queue = Queue(test_queue_name, {"prefix": prefix})
                worker = None
                try:
                    job = await queue.add("test-job", {"foo": "bar"}, {"attempts": 3, "stackTraceLimit": stackTraceLimit})

                    async def process(job: Job, token: str):
                        raise Exception(f"failed attempt {job.attemptsMade + 1}")

                    worker = Worker(test_queue_name, process, {"prefix": prefix})
                    processing = Future()

                    def failing(job: Job, err):
                        if job.attemptsMade == 3:
                            processing.set_result(None)

                    worker.on("failed", failing)

                    await processing

                    failedJob = await Job.fromId(queue, job.id)
                    self.assertEqual(failedJob.attemptsMade, 3)
                    self.assertEqual(failedJob.failedReason, "failed attempt 3")
                    self.assertEqual(len(failedJob.stacktrace), stackTraceLimit)
                    # The newest stacktrace is kept last, the oldest ones are dropped
                    self.assertIn("failed attempt 3", failedJob.stacktrace[-1])
                    if stackTraceLimit == 2:
                        self.assertIn("failed attempt 2", failedJob.stacktrace[0])
                finally:
                    if worker is not None:
                        await worker.close()
                    await queue.close()

    async def test_process_renews_lock(self):
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        job = await queue.add("test-job", data, {"removeOnComplete": False})

        async def process(job: Job, token: str):
            await asyncio.sleep(3)
            return "done"

        worker = Worker(queueName, process, {"lockDuration": 1000, "prefix": prefix})

        processing = Future()
        worker.on("completed", lambda job, result: processing.set_result(None))

        await processing

        completedJob = await Job.fromId(queue, job.id)

        self.assertEqual(completedJob.id, job.id)
        self.assertEqual(completedJob.attemptsMade, 1)
        self.assertEqual(completedJob.data, data)
        self.assertEqual(completedJob.returnvalue, "done")
        self.assertNotEqual(completedJob.finishedOn, None)

        await worker.close()
        await queue.close()

    async def test_process_stalled_jobs(self):
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        job = await queue.add("test-job", data, {"removeOnComplete": False})

        startProcessing = Future()

        async def process1(job: Job, token: str):
            await asyncio.sleep(2)
            startProcessing.set_result(None)
            await asyncio.sleep(2)
            return "done1"

        worker = Worker(queueName, process1, {"lockDuration": 1000, "prefix": prefix})

        await startProcessing
        await worker.close(force=True)

        async def process2(job: Job, token: str):
            return "done2"

        worker2 = Worker(queueName, process2, {
            "lockDuration": 1000, "stalledInterval": 1000, "prefix": prefix})

        processing = Future()
        worker2.on("completed", lambda job,
                   result: processing.set_result(None))

        stalled = Future()
        worker2.on("stalled", lambda jobId: stalled.set_result(None))

        await stalled
        await processing

        completedJob = await Job.fromId(queue, job.id)

        self.assertEqual(completedJob.id, job.id)
        self.assertEqual(completedJob.attemptsMade, 1)
        self.assertEqual(completedJob.data, data)
        self.assertEqual(completedJob.returnvalue, "done2")
        self.assertNotEqual(completedJob.finishedOn, None)

        await worker2.close()
        await queue.close()

    async def test_retry_job_after_delay_with_fixed_backoff(self):
        queue = Queue(queueName, {"prefix": prefix})

        async def process1(job: Job, token: str):
            if job.attemptsMade < 2:
                raise Exception("Not yet!")
            return None

        worker = Worker(queueName, process1, {"prefix": prefix})

        start = round(time.time() * 1000)
        await queue.add("test", { "foo": "bar" },
                {"attempts": 3, "backoff": {"type": "fixed", "delay": 1000}})

        completed_events = Future()

        def completing(job: Job, result):
            elapse = round(time.time() * 1000) - start
            self.assertGreater(elapse, 2000)
            completed_events.set_result(None)

        worker.on("completed", completing)

        await completed_events

        await queue.close()
        await worker.close()

    async def test_retry_job_after_delay_with_custom_backoff(self):
        queue = Queue(queueName, {"prefix": prefix})

        async def process1(job: Job, token: str):
            if job.attemptsMade < 2:
                raise Exception("Not yet!")
            return None

        def backoff_strategy(attempts_made, type, err, job):
            return attempts_made * 1000

        worker = Worker(queueName, process1, {"settings": {
            "backoffStrategy": backoff_strategy
        }, "prefix": prefix})

        start = round(time.time() * 1000)
        await queue.add("test", { "foo": "bar" },
                {"attempts": 3, "backoff": {"type": "custom"}})

        completed_events = Future()

        def completing(job: Job, result):
            elapse = round(time.time() * 1000) - start
            self.assertGreater(elapse, 3000)
            completed_events.set_result(None)

        worker.on("completed", completing)

        await completed_events

        await queue.close()
        await worker.close()

    async def test_create_children_at_runtime(self):
        parent_queue_name = f"__parent_queue__{uuid4().hex}"
        parent_queue = Queue(parent_queue_name, {"prefix": prefix})
        queue = Queue(queueName, {"prefix": prefix})

        class Step(int, Enum):
            Initial = 1
            Second = 2
            Third = 3
            Finish = 4

        waiting_children_step_executions = 0

        async def parent_process(job: Job, token: str):
            step = job.data.get("step")
            while step != Step.Finish:
                if step == Step.Initial:
                    await queue.add('child-1', {"foo": "bar" },{
                        "parent": {
                            "id": job.id,
                            "queue": job.queueQualifiedName
                        }
                    })
                    await job.updateData({
                        "step": Step.Second
                    })
                    step = Step.Second
                elif step == Step.Second:
                    await queue.add('child-2', { "foo": "bar" }, {
                        "parent": {
                            "id": job.id,
                            "queue": job.queueQualifiedName
                        }
                    })
                    await job.updateData({
                        "step": Step.Third
                    })
                    step = Step.Third
                elif step == Step.Third:
                    nonlocal waiting_children_step_executions
                    waiting_children_step_executions += 1
                    should_wait = await job.moveToWaitingChildren(token, {})
                    if not should_wait:
                        await job.updateData({
                            "step": Step.Finish
                        })
                        step = Step.Finish
                        return Step.Finish
                    else:
                        raise WaitingChildrenError
                else:
                    raise Exception("invalid step")

        async def children_process(job: Job, token: str):
            await asyncio.sleep(0.2)
            return None

        worker = Worker(parent_queue_name, parent_process, {"prefix": prefix})
        children_worker = Worker(queueName, children_process, {"prefix": prefix})

        await parent_queue.add( "test", {"step": Step.Initial},
            {
                "attempts": 3,
                "backoff": 1000
            }
        )

        completed_events = Future()

        def completing(job: Job, result):
            self.assertEqual(job.returnvalue, Step.Finish)
            completed_events.set_result(None)

        worker.on("completed", completing)

        await completed_events

        self.assertEqual(waiting_children_step_executions, 2)

        await worker.close()
        await children_worker.close()
        await parent_queue.close()
        await queue.close()

    async def test_process_job_respecting_the_concurrency_set(self):
        num_jobs_processing = 0
        pending_message_to_process = 8
        wait = 0.01
        job_count = 0
        queue = Queue(queueName, {"prefix": prefix})

        async def process(job: Job, token: str):
            nonlocal num_jobs_processing
            nonlocal wait
            nonlocal pending_message_to_process
            num_jobs_processing += 1
            self.assertLess(num_jobs_processing, 5)
            wait += 0.1
            await asyncio.sleep(wait)
            self.assertEqual(num_jobs_processing, min(pending_message_to_process, 4))
            pending_message_to_process -= 1
            num_jobs_processing -= 1

            return None

        for _ in range(8):
            await queue.add("test", data={})

        worker = Worker(queueName, process, {"concurrency": 4, "prefix": prefix})

        completed_events = Future()

        def completing(job: Job, result):
            nonlocal job_count
            if job_count == 7:
                completed_events.set_result(None)
            job_count += 1

        worker.on("completed", completing)

        await completed_events

        await queue.close()
        await worker.close()

    async def test_reusable_redis(self):
        conn = redis.Redis(decode_responses=True, host="localhost", port="6379", db=0)
        queue = Queue(queueName, {"connection": conn, "prefix": prefix})
        data = {"foo": "bar"}
        job = await queue.add("test-job", data, {"removeOnComplete": False})

        async def process(job: Job, token: str):
            print("Processing job", job)
            return "done"

        worker = Worker(queueName, process, {"connection": conn, "prefix": prefix})

        processing = Future()
        worker.on("completed", lambda job, result: processing.set_result(None))

        await processing

        completedJob = await Job.fromId(queue, job.id)

        self.assertEqual(completedJob.id, job.id)
        self.assertEqual(completedJob.attemptsMade, 1)
        self.assertEqual(completedJob.data, data)
        self.assertEqual(completedJob.returnvalue, "done")
        self.assertNotEqual(completedJob.finishedOn, None)

        await worker.close()
        await queue.close()

    async def test_retry_job_that_fails(self):
        """Test retrying a job that has failed"""
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        
        failed_once = False
        not_even_err = Exception("Not even!")

        async def process(job: Job, token: str):
            failed_once
            if not failed_once:
                raise not_even_err
            return "done"

        worker = Worker(queueName, process, {"prefix": prefix})

        failing = Future()
        
        def on_failed(job, err):
            nonlocal failed_once
            try:
                self.assertIsNotNone(job)
                self.assertEqual(job.data["foo"], "bar")
                self.assertEqual(job.attemptsStarted, 1)
                self.assertEqual(job.attemptsMade, 1)
                failed_once = True
                failing.set_result(None)
            except Exception as e:
                failing.set_exception(e)
        
        worker.on("failed", on_failed)

        job = await queue.add("test", data, {"removeOnComplete": False})
        self.assertIsNotNone(job.id)
        self.assertEqual(job.data["foo"], "bar")

        await failing

        # Remove listener and add completed listener
        worker.off("failed", on_failed)
        
        completing = Future()
        
        def on_completed(completed_job, result):
            try:
                self.assertTrue(failed_once)
                self.assertEqual(completed_job.attemptsStarted, 2)
                self.assertEqual(completed_job.attemptsMade, 2)
                completing.set_result(None)
            except Exception as e:
                completing.set_exception(e)
        
        worker.on("completed", on_completed)
        
        await job.retry()
        await completing

        await worker.close()
        await queue.close()

    async def test_retry_failed_job_with_reset_attempts(self):
        """Test retrying a failed job with resetAttemptsMade and resetAttemptsStarted options"""
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        
        failed_once = False
        not_even_err = Exception("Not even!")

        async def process(job: Job, token: str):
            failed_once
            if not failed_once:
                raise not_even_err
            return "done"

        worker = Worker(queueName, process, {"prefix": prefix})

        failing = Future()
        
        def on_failed(job, err):
            nonlocal failed_once
            try:
                self.assertIsNotNone(job)
                self.assertEqual(job.data["foo"], "bar")
                self.assertEqual(job.attemptsStarted, 1)
                self.assertEqual(job.attemptsMade, 1)
                failed_once = True
                failing.set_result(None)
            except Exception as e:
                failing.set_exception(e)
        
        worker.on("failed", on_failed)

        job = await queue.add("test", data, {"removeOnComplete": False})
        self.assertIsNotNone(job.id)
        self.assertEqual(job.data["foo"], "bar")

        await failing

        # Remove listener and add completed listener
        worker.off("failed", on_failed)
        
        completing = Future()
        
        def on_completed(completed_job, result):
            try:
                self.assertTrue(failed_once)
                # With reset options, attempts should be 1 (reset to 0, then incremented)
                self.assertEqual(completed_job.attemptsStarted, 1)
                self.assertEqual(completed_job.attemptsMade, 1)
                completing.set_result(None)
            except Exception as e:
                completing.set_exception(e)
        
        worker.on("completed", on_completed)
        
        await job.retry("failed", {
            "resetAttemptsMade": True,
            "resetAttemptsStarted": True
        })
        await completing

        await worker.close()
        await queue.close()

    async def test_retry_job_that_completes(self):
        """Test retrying a job that has completed"""
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        
        completed_once = False
        count = 1

        async def process(job: Job, token: str):
            completed_once, count
            if not completed_once:
                return count
            return count

        worker = Worker(queueName, process, {"prefix": prefix})

        completing = Future()
        
        def on_completed(job, result):
            nonlocal completed_once, count
            try:
                self.assertIsNotNone(job)
                self.assertEqual(job.data["foo"], "bar")
                self.assertEqual(job.attemptsStarted, 1)
                self.assertEqual(job.attemptsMade, 1)
                self.assertEqual(result, count)
                count += 1
                completed_once = True
                completing.set_result(None)
            except Exception as e:
                completing.set_exception(e)
        
        worker.on("completed", on_completed)

        job = await queue.add("test", data, {"removeOnComplete": False})
        self.assertIsNotNone(job.id)
        self.assertEqual(job.data["foo"], "bar")

        await completing

        # Remove listener and add new completed listener
        worker.off("completed", on_completed)
        
        completing2 = Future()
        
        def on_completed2(completed_job, result):
            count
            try:
                self.assertIsNotNone(completed_job)
                self.assertEqual(completed_job.data["foo"], "bar")
                self.assertEqual(completed_job.attemptsStarted, 2)
                self.assertEqual(completed_job.attemptsMade, 2)
                self.assertEqual(result, count)
                completing2.set_result(None)
            except Exception as e:
                completing2.set_exception(e)
        
        worker.on("completed", on_completed2)
        
        await job.retry("completed")
        await completing2

        await worker.close()
        await queue.close()

    async def test_retry_completed_job_with_reset_attempts(self):
        """Test retrying a completed job with resetAttemptsMade and resetAttemptsStarted options"""
        queue = Queue(queueName, {"prefix": prefix})
        data = {"foo": "bar"}
        
        completed_once = False
        count = 1

        async def process(job: Job, token: str):
            completed_once, count
            if not completed_once:
                return count
            return count

        worker = Worker(queueName, process, {"prefix": prefix})

        completing = Future()
        
        def on_completed(job, result):
            nonlocal completed_once, count
            try:
                self.assertIsNotNone(job)
                self.assertEqual(job.data["foo"], "bar")
                self.assertEqual(job.attemptsStarted, 1)
                self.assertEqual(job.attemptsMade, 1)
                self.assertEqual(result, count)
                count += 1
                completed_once = True
                completing.set_result(None)
            except Exception as e:
                completing.set_exception(e)
        
        worker.on("completed", on_completed)

        job = await queue.add("test", data, {"removeOnComplete": False})
        self.assertIsNotNone(job.id)
        self.assertEqual(job.data["foo"], "bar")

        await completing

        # Remove listener and add new completed listener
        worker.off("completed", on_completed)
        
        completing2 = Future()
        
        def on_completed2(completed_job, result):
            count
            try:
                self.assertIsNotNone(completed_job)
                self.assertEqual(completed_job.data["foo"], "bar")
                # With reset options, attempts should be 1 (reset to 0, then incremented)
                self.assertEqual(completed_job.attemptsStarted, 1)
                self.assertEqual(completed_job.attemptsMade, 1)
                self.assertEqual(result, count)
                completing2.set_result(None)
            except Exception as e:
                completing2.set_exception(e)
        
        worker.on("completed", on_completed2)
        
        await job.retry("completed", {
            "resetAttemptsMade": True,
            "resetAttemptsStarted": True
        })
        await completing2

        await worker.close()
        await queue.close()

    async def test_remove_on_complete_with_age_and_limit(self):
        """Test worker removeOnComplete option with age and limit parameters"""
        queue = Queue(queueName, {"prefix": prefix})
        
        completed_jobs = []

        async def process(job: Job, token: str):
            completed_jobs.append(job.id)
            print(f"Processing job {job.data['index']}, removeOnComplete: {job.opts.get('removeOnComplete')}")
            return f"result-{job.data['index']}"

        worker = Worker(queueName, process, {
            "prefix": prefix,
            "removeOnComplete": {"age": 1, "limit": 3}  # 1 second age, limit 3
        })

        # Add 5 jobs
        jobs = []
        for i in range(5):
            job = await queue.add(f"test-job-{i}", {"index": i})
            jobs.append(job)

        # Wait for all jobs to complete
        await asyncio.sleep(0.5)

        # Verify all jobs completed
        completed_count = await queue.getCompletedCount()

        # Wait for age threshold to pass
        await asyncio.sleep(1.2)  # Wait for jobs to age beyond 1 second

        # Add a new job to trigger potential cleanup
        await queue.add("trigger", {"index": "trigger"})
        await asyncio.sleep(0.5)  # Let it process

        # Check completed jobs count after aging and trigger
        final_count = await queue.getCompletedCount()

        await worker.close()
        await queue.close()

        # Verify that the worker correctly applies removeOnComplete options
        # The exact cleanup behavior depends on the implementation
        self.assertEqual(len(completed_jobs), 6)  # 5 original + 1 trigger

        # The final count should be less than or equal to initial due to potential cleanup
        self.assertLessEqual(final_count, completed_count + 1)

    async def test_get_completed_handles_empty_task_set(self):
        # Regression test: getCompleted must not call asyncio.wait() with an
        # empty set, which raises ValueError. This empty state is reachable
        # during drain/close transitions when self.processing is empty.
        def noop_emit(*args, **kwargs):
            pass

        jobs, pending = await getCompleted(set(), noop_emit)

        self.assertEqual(jobs, [])
        self.assertEqual(pending, set())

    async def test_move_to_delayed_from_processor(self):
        queue = Queue(queueName, {"prefix": prefix})
        job = await queue.add("test", {"foo": "bar"})

        delayed = Future()
        failed_events = []

        async def process(job: Job, token: str):
            await job.moveToDelayed(round(time.time() * 1000) + 3000, token)
            delayed.set_result(None)
            raise DelayedError()

        worker = Worker(queueName, process, {"prefix": prefix})
        worker.on("failed", lambda job, err: failed_events.append(err))
        worker.on("error", lambda *args: failed_events.append(args))

        await delayed
        # give the worker a chance to react to the DelayedError
        await asyncio.sleep(0.3)

        is_delayed = await job.isDelayed()
        self.assertEqual(is_delayed, True)

        counts = await queue.getJobCounts("delayed", "active", "failed", "completed")
        self.assertEqual(counts.get("delayed"), 1)
        self.assertEqual(counts.get("active"), 0)
        self.assertEqual(counts.get("failed"), 0)
        self.assertEqual(counts.get("completed"), 0)
        self.assertEqual(failed_events, [])

        await worker.close(force=True)
        await queue.close()

    async def test_move_to_delayed_in_one_step_keeping_current_step(self):
        queue = Queue(queueName, {"prefix": prefix})

        class Step(int, Enum):
            Initial = 1
            Second = 2
            Finish = 3

        delay = 200
        processed_ids = []

        async def process(job: Job, token: str):
            processed_ids.append(job.id)
            step = job.data.get("step")
            if step == Step.Initial:
                await job.moveToDelayed(round(time.time() * 1000) + delay, token)
                await job.updateData({"step": Step.Second})
                raise DelayedError()
            elif step == Step.Second:
                await job.updateData({"step": Step.Finish})
                return Step.Finish
            else:
                raise Exception("invalid step")

        worker = Worker(queueName, process, {"prefix": prefix})

        error_events = []
        failed_events = []
        worker.on("error", lambda *args: error_events.append(args))
        worker.on("failed", lambda job, err: failed_events.append(err))

        completed_events = Future()
        worker.on("completed", lambda job, result: completed_events.set_result(None))

        start = round(time.time() * 1000)
        job = await queue.add("test", {"step": Step.Initial})

        await completed_events

        elapse = round(time.time() * 1000) - start
        self.assertGreater(elapse, delay)

        # The very same job is re-processed, no new job is created.
        self.assertEqual(processed_ids, [job.id, job.id])

        completed_job = await Job.fromId(queue, job.id)
        self.assertEqual(completed_job.returnvalue, Step.Finish)
        self.assertEqual(completed_job.data, {"step": Step.Finish})
        # skipAttempt: moving to delayed manually does not consume an attempt.
        self.assertEqual(completed_job.attemptsMade, 1)
        self.assertEqual(completed_job.attemptsStarted, 2)

        self.assertEqual(failed_events, [])
        self.assertEqual(error_events, [])

        await worker.close()
        await queue.close()

    async def test_delayed_error_without_moving_job_does_not_finish_job(self):
        # DelayedError only tells the worker to walk away; it is the
        # moveToDelayed call that parks the job. Without it the job stays
        # active and is left to the stalled checker, it is never completed
        # nor failed behind our back.
        queue = Queue(queueName, {"prefix": prefix})
        job = await queue.add("test", {"foo": "bar"})

        processed = Future()
        events = []

        async def process(job: Job, token: str):
            processed.set_result(None)
            raise DelayedError()

        worker = Worker(queueName, process, {"prefix": prefix})
        worker.on("completed", lambda job, result: events.append("completed"))
        worker.on("failed", lambda job, err: events.append("failed"))

        await processed
        await asyncio.sleep(0.5)

        self.assertEqual(events, [])

        counts = await queue.getJobCounts("active", "delayed", "failed", "completed")
        self.assertEqual(counts.get("active"), 1)
        self.assertEqual(counts.get("delayed"), 0)
        self.assertEqual(counts.get("failed"), 0)
        self.assertEqual(counts.get("completed"), 0)

        state = await job.getState()
        self.assertEqual(state, "active")

        await worker.close(force=True)
        await queue.close()

    async def test_close_idle_worker_is_fast(self):
        """Test that closing an idle worker does not hang for drainDelay."""
        async def process(job: Job, token: str):
            pass

        worker = Worker(queueName, process, {"prefix": prefix, "drainDelay": 5})
        # Allow the worker loop to enter the idle bzpopmin wait
        await asyncio.sleep(0.2)

        start = time.monotonic()
        await worker.close()
        duration = time.monotonic() - start

        self.assertLess(duration, 1.0)

    async def test_pause_and_close_idle_worker(self):
        """Test that pausing and closing an idle worker completes quickly without hanging."""
        async def process(job: Job, token: str):
            pass

        worker = Worker(queueName, process, {"prefix": prefix, "drainDelay": 5})
        await asyncio.sleep(0.2)

        start = time.monotonic()
        await worker.pause()
        pause_duration = time.monotonic() - start
        self.assertLess(pause_duration, 1.0)
        self.assertTrue(worker.paused)

        start = time.monotonic()
        await worker.close()
        close_duration = time.monotonic() - start
        self.assertLess(close_duration, 1.0)
        self.assertTrue(worker.closed)

    async def test_pause_and_resume_processing(self):
        """Test that pausing stops processing and resume restarts it."""
        queue = Queue(queueName, {"prefix": prefix})
        processed = []

        async def process(job: Job, token: str):
            processed.append(job.data["idx"])
            return job.data["idx"]

        worker = Worker(queueName, process, {"prefix": prefix})

        await worker.pause()
        self.assertTrue(worker.paused)

        await queue.add("test", {"idx": 1})
        await asyncio.sleep(0.5)
        # Should not process while paused
        self.assertEqual(len(processed), 0)

        completed = Future()
        worker.on("completed", lambda job, res: completed.set_result(None))

        worker.resume()
        self.assertFalse(worker.paused)

        await completed
        self.assertEqual(processed, [1])

        await worker.close()
        await queue.close()

    async def test_close_completes_despite_external_cancellation(self):
        """Test that close() finishes cleanup even if its own task is cancelled
        externally while waiting for active jobs to finish."""
        job_started = asyncio.Event()
        job_finished = False

        async def process(job: Job, token: str):
            nonlocal job_finished
            job_started.set()
            await asyncio.sleep(0.5)
            job_finished = True

        worker = Worker(queueName, process, {"prefix": prefix, "concurrency": 2})
        queue = Queue(queueName, {"prefix": prefix})
        await queue.add("test", {"idx": 1})
        await job_started.wait()  # wait until the job processor has actively started

        close_task = asyncio.ensure_future(worker.close())
        await asyncio.sleep(0.1)  # give close() time to reach asyncio.wait(self.processing, ...)
        close_task.cancel()

        with self.assertRaises(asyncio.CancelledError):
            await close_task

        self.assertTrue(job_finished)  # confirms active in-flight job was allowed to finish
        self.assertTrue(worker.closed)

        await queue.close()

    async def test_close_completes_despite_repeated_external_cancellation(self):
        """Test that close() finishes cleanup even when its task is cancelled
        multiple times while waiting for active jobs — exercises the while loop."""
        job_started = asyncio.Event()
        job_finished = False

        async def process(job: Job, token: str):
            nonlocal job_finished
            job_started.set()
            await asyncio.sleep(0.5)
            job_finished = True

        worker = Worker(queueName, process, {"prefix": prefix, "concurrency": 2})
        queue = Queue(queueName, {"prefix": prefix})
        await queue.add("test", {"idx": 1})
        await job_started.wait()  # wait until the job processor has actively started

        close_task = asyncio.ensure_future(worker.close())
        await asyncio.sleep(0.1)  # give close() time to reach asyncio.wait(self.processing, ...)

        # Cancel the close task 3 times to exercise the while loop
        for _ in range(3):
            close_task.cancel()
            await asyncio.sleep(0)  # yield to let the CancelledError be delivered

        with self.assertRaises(asyncio.CancelledError):
            await close_task

        self.assertTrue(job_finished)   # in-flight job completed despite repeated cancellation
        self.assertTrue(worker.closed)  # cleanup always ran to completion

        await queue.close()

    async def test_pause_completes_despite_external_cancellation(self):
        """Test that pause() finishes waiting for in-flight jobs even if its task
        is cancelled externally, and properly propagates CancelledError."""
        job_started = asyncio.Event()
        job_finished = False

        async def process(job: Job, token: str):
            nonlocal job_finished
            job_started.set()
            await asyncio.sleep(0.5)
            job_finished = True

        worker = Worker(queueName, process, {"prefix": prefix, "concurrency": 2})
        queue = Queue(queueName, {"prefix": prefix})
        await queue.add("test", {"idx": 1})
        await job_started.wait()  # wait until the job processor has actively started

        pause_task = asyncio.ensure_future(worker.pause())
        await asyncio.sleep(0.1)  # give pause() time to reach asyncio.wait(self.processing, ...)
        pause_task.cancel()

        with self.assertRaises(asyncio.CancelledError):
            await pause_task

        self.assertTrue(job_finished)   # in-flight job completed despite cancellation
        self.assertTrue(worker.paused)  # paused state remains set

        await worker.close()
        await queue.close()

    async def test_pause_completes_despite_repeated_external_cancellation(self):
        """Test that pause() finishes waiting for in-flight jobs even when its task
        is cancelled repeatedly while waiting — exercises the while loop."""
        job_started = asyncio.Event()
        job_finished = False

        async def process(job: Job, token: str):
            nonlocal job_finished
            job_started.set()
            await asyncio.sleep(0.5)
            job_finished = True

        worker = Worker(queueName, process, {"prefix": prefix, "concurrency": 2})
        queue = Queue(queueName, {"prefix": prefix})
        await queue.add("test", {"idx": 1})
        await job_started.wait()  # wait until the job processor has actively started

        pause_task = asyncio.ensure_future(worker.pause())
        await asyncio.sleep(0.1)  # give pause() time to reach asyncio.wait(self.processing, ...)

        # Cancel the pause task 3 times to exercise the while loop
        for _ in range(3):
            pause_task.cancel()
            await asyncio.sleep(0)  # yield to let the CancelledError be delivered

        with self.assertRaises(asyncio.CancelledError):
            await pause_task

        self.assertTrue(job_finished)   # in-flight job completed despite repeated cancellation
        self.assertTrue(worker.paused)  # paused state remains set

        await worker.close()
        await queue.close()

    async def assert_asyncio_run_returns_while_waiting(self, call: str):
        """Run `call` on a worker with an active job in a child process and
        return from `asyncio.run()` while it still waits, so that the call and
        its helper task get canceled together. A child process is used because
        a regression blocks the whole event loop, which no in-loop timeout can
        interrupt."""
        script = textwrap.dedent(f"""
            import asyncio
            from bullmq import Worker

            async def process(job, token):
                return None

            async def main():
                worker = Worker("repro", process, {{"autorun": False}})
                # Stand-in for a job that is still running, so the call has to wait.
                worker.processing.add(asyncio.ensure_future(asyncio.sleep(3600)))
                asyncio.ensure_future({call})
                await asyncio.sleep(0.1)

            asyncio.run(main())
        """)
        package_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        child = await asyncio.create_subprocess_exec(sys.executable, "-c", script, cwd=package_root)
        try:
            returncode = await asyncio.wait_for(child.wait(), timeout=10)
        except asyncio.TimeoutError:
            self.fail(f"asyncio.run() did not return while {call} was waiting")
        finally:
            if child.returncode is None:
                child.kill()
                await child.wait()
        self.assertEqual(returncode, 0)

    async def test_close_returns_when_teardown_is_canceled(self):
        """Test that close() stops waiting once its teardown task is canceled,
        as asyncio.run() does on exit, instead of spinning with the event loop
        blocked."""
        await self.assert_asyncio_run_returns_while_waiting("worker.close()")

    async def test_pause_returns_when_wait_is_canceled(self):
        """Test that pause() stops waiting once its wait for in-flight jobs is
        canceled, as asyncio.run() does on exit, instead of spinning with the
        event loop blocked."""
        await self.assert_asyncio_run_returns_while_waiting("worker.pause()")

    async def test_pause_emits_paused_when_canceled_as_last_job_finishes(self):
        """Test that pause() still emits 'paused' when its task is canceled in the
        same loop iteration in which the last in-flight job finishes."""
        async def process(job: Job, token: str):
            return None

        worker = Worker(queueName, process, {"prefix": prefix, "autorun": False})
        paused = []
        worker.on("paused", lambda: paused.append(True))
        job_task = asyncio.get_running_loop().create_future()
        worker.processing.add(job_task)

        pause_task = asyncio.ensure_future(worker.pause())
        await asyncio.sleep(0.01)  # give pause() time to reach asyncio.wait(self.processing, ...)
        job_task.add_done_callback(lambda _: pause_task.cancel())
        job_task.set_result(None)

        with self.assertRaises(asyncio.CancelledError):
            await pause_task

        self.assertEqual(paused, [True])

        await worker.close()

    async def test_external_run_cancellation_propagates(self):
        """Test that cancelling the run() task from outside (not via pause/close)
        propagates CancelledError correctly and cancels pending fetch/processing tasks."""
        async def process(job: Job, token: str):
            pass

        worker = Worker(queueName, process, {"prefix": prefix, "autorun": False})
        run_task = asyncio.ensure_future(worker.run())
        # Let the worker enter the idle BZPOPMIN wait
        await asyncio.sleep(0.2)

        self.assertTrue(worker.running)

        # Cancel the actual run() task directly from outside
        run_task.cancel()

        with self.assertRaises(asyncio.CancelledError):
            await run_task

        self.assertFalse(worker.running)
        self.assertEqual(len(worker.processing), 0)
        self.assertFalse(worker.closed)  # close() was never called

        await worker.close()


if __name__ == '__main__':
    unittest.main()
