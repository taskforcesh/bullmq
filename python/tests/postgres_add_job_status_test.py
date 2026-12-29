"""
Unit tests for the ``[id, status]`` results of the Postgres ``*_status`` add
commands. They mock the queries, so no server is needed, but they import the
Postgres backend and therefore need ``psycopg`` (only collected on the Postgres
backend run, see conftest.py).
"""

import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock

from bullmq.backends.postgres_backend import PostgresBackend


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
