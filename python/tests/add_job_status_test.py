"""
Unit tests for parsing the ``[jobId, status]`` result of the add-job
scripts/commands. These do not need a running Redis or Postgres server.
"""

import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock

from bullmq.backends.postgres_backend import PostgresBackend
from bullmq.backends.redis_backend import RedisBackend
from bullmq.utils import parse_add_job_result


class _FakePipeline:
    def __init__(self, results):
        self._results = results

    async def __aenter__(self):
        return self

    async def __aexit__(self, exc_type, exc, tb):
        return False

    async def execute(self):
        return self._results


def _job(job_id=None):
    return SimpleNamespace(
        id=job_id,
        add_status=None,
        name="test",
        data={},
        opts={},
        parent=None,
        parentKey=None,
        deduplication_id=None,
        repeatJobKey=None,
        queue=SimpleNamespace(name="queue"),
    )


class TestParseAddJobResult(unittest.TestCase):
    def test_parses_status_pairs(self):
        self.assertEqual(parse_add_job_result(["1", "added"]), ("1", "added"))
        self.assertEqual(
            parse_add_job_result([b"7", b"deduplicated"]), ("7", "deduplicated")
        )
        self.assertEqual(
            parse_add_job_result(("custom", "duplicated")), ("custom", "duplicated")
        )

    def test_keeps_negative_error_codes(self):
        self.assertEqual(parse_add_job_result(-5), -5)
        self.assertEqual(parse_add_job_result(-7), -7)
        self.assertEqual(parse_add_job_result(["-5", None]), -5)


class TestRedisBackendAddStatus(unittest.IsolatedAsyncioTestCase):
    def _backend(self, pipeline):
        connection = SimpleNamespace(
            conn=SimpleNamespace(pipeline=lambda transaction=True: pipeline),
            commands={},
        )
        return RedisBackend("queue", connection, owns_connection=False)

    async def test_add_job_sets_id_and_status(self):
        backend = self._backend(None)
        backend.scripts.addJob = AsyncMock(return_value=[b"3", b"deduplicated"])
        job = _job()

        job_id = await backend.addJob(job)

        self.assertEqual(job_id, "3")
        self.assertEqual(job.id, "3")
        self.assertEqual(job.add_status, "deduplicated")

    async def test_add_jobs_sets_ids_and_statuses(self):
        pipeline = _FakePipeline([["1", "added"], ["custom", "duplicated"], -5])
        backend = self._backend(pipeline)
        backend.scripts.addJob = AsyncMock()
        jobs = [_job(), _job("custom"), _job()]

        ids = await backend.addJobs(jobs)

        self.assertEqual(ids, ["1", "custom", -5])
        self.assertEqual([j.add_status for j in jobs], ["added", "duplicated", None])
        self.assertEqual(jobs[2].id, -5)


class TestPostgresBackendAddStatus(unittest.IsolatedAsyncioTestCase):
    def _backend(self):
        return PostgresBackend("queue", SimpleNamespace(schema="bullmq"))

    async def test_add_job_uses_status_command(self):
        backend = self._backend()
        backend._run = AsyncMock(
            return_value=SimpleNamespace(
                first_map=lambda: {"result": ["9", "deduplicated"]}
            )
        )
        job = _job()

        job_id = await backend.addJob(job)

        self.assertEqual(job_id, "9")
        self.assertEqual(job.add_status, "deduplicated")
        self.assertEqual(backend._run.await_args.args[0], "add_job_status")

    async def test_add_jobs_uses_bulk_status_command(self):
        backend = self._backend()
        backend._run = AsyncMock(
            return_value=SimpleNamespace(rows=[(["1", "added"],), (["c", "duplicated"],)])
        )
        jobs = [_job(), _job("c")]

        ids = await backend.addJobs(jobs)

        self.assertEqual(ids, ["1", "c"])
        self.assertEqual([j.add_status for j in jobs], ["added", "duplicated"])
        self.assertEqual(backend._run.await_args.args[0], "add_jobs_bulk_status")

    async def test_add_flow_uses_flow_status_command(self):
        backend = self._backend()
        backend._run = AsyncMock(
            return_value=SimpleNamespace(rows=[(["p", "added"],), (["-5", None],)])
        )
        parent, child = _job(), _job()

        ids = await backend.addFlow(
            [{"job": parent, "is_parent": True}, {"job": child, "is_parent": False}]
        )

        # Error codes keep their previous (string id) shape.
        self.assertEqual(ids, ["p", "-5"])
        self.assertEqual(parent.add_status, "added")
        self.assertIsNone(child.add_status)
        self.assertEqual(backend._run.await_args.args[0], "add_flow_status")
