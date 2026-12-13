import asyncio
import unittest
import time
from types import SimpleNamespace
from typing import cast
from uuid import uuid4
from unittest.mock import AsyncMock, patch

import psycopg

from bullmq.backends.postgres_backend import _row_to_job_map
from bullmq.backends.postgres_backend import PostgresBackend
from bullmq.backends.postgres_connection import (
    PostgresConnection,
    quote_schema_name,
    run_migrations,
)
from bullmq import Queue, Worker
from bullmq.job import Job


class TestPostgresBackendJobMapping(unittest.TestCase):
    def test_row_to_job_map_json_encodes_plain_strings(self):
        mapped = _row_to_job_map(
            {
                "name": "job",
                "data": "foo",
                "opts": "bar",
                "progress": "baz",
                "attempts_made": 0,
                "attempts_started": 0,
                "stalled_count": 0,
                "priority": 0,
                "stacktrace": [],
                "return_value": "done",
            }
        )

        self.assertEqual(mapped["data"], '"foo"')
        self.assertEqual(mapped["opts"], '"bar"')
        self.assertEqual(mapped["progress"], '"baz"')
        self.assertEqual(mapped["returnvalue"], '"done"')

    def test_job_from_json_round_trips_plain_string_fields(self):
        mapped = _row_to_job_map(
            {
                "name": "job",
                "data": "foo",
                "opts": {},
                "progress": "baz",
                "attempts_made": 0,
                "attempts_started": 0,
                "stalled_count": 0,
                "priority": 0,
                "stacktrace": [],
                "return_value": "done",
            }
        )

        queue = SimpleNamespace(backend=None, qualifiedName="bull:test")
        job = Job.fromJSON(queue, mapped, "1")

        self.assertEqual(job.data, "foo")
        self.assertEqual(job.progress, "baz")
        self.assertEqual(job.returnvalue, "done")

    def test_client_name_includes_schema_namespace(self):
        connection = SimpleNamespace(schema="tenant_a")
        backend = PostgresBackend("queue", connection)

        self.assertEqual(backend.clientName(), "tenant_a:queue")
        self.assertEqual(backend.clientName(":w:worker"), "tenant_a:queue:w:worker")


class TestPostgresBackendFailedReason(unittest.IsolatedAsyncioTestCase):
    async def test_move_to_failed_keeps_failed_reason_as_raw_text(self):
        backend = PostgresBackend(
            "queue", cast(PostgresConnection, SimpleNamespace(schema="bull"))
        )
        backend._run = AsyncMock(return_value=SimpleNamespace())
        backend._collect_metrics = AsyncMock()
        job = cast(
            Job,
            SimpleNamespace(
                id="job-1",
                queue=SimpleNamespace(opts={}),
            ),
        )
        failed_reason = '{"code":"E_FAIL","message":"你好 🌍"}'

        await backend.moveToFailed(
            job,
            failed_reason,
            False,
            "token",
            fetch_next=False,
            fields_to_update={"stacktrace": "[]"},
        )

        call = backend._run.await_args
        self.assertIsNotNone(call)
        assert call is not None
        params = call.args[1]
        self.assertEqual(params[3], failed_reason)


class _FakeCursor:
    def __init__(self, current_version):
        self.current_version = current_version
        self.executed = []

    async def __aenter__(self):
        return self

    async def __aexit__(self, exc_type, exc, tb):
        return False

    async def execute(self, query, params=None):
        self.executed.append((query, params))

    async def fetchone(self):
        return (self.current_version,)


class _FakeConnection:
    def __init__(self, cursor):
        self._cursor = cursor
        self.commit = AsyncMock()

    def cursor(self):
        return self._cursor


class TestRunMigrations(unittest.IsolatedAsyncioTestCase):
    async def test_returns_last_applied_migration_version(self):
        cursor = _FakeCursor(current_version=1)
        conn = _FakeConnection(cursor)

        with patch(
            "bullmq.backends.postgres_connection.sql_loader.migration_files",
            return_value=["0002_functions.sql", "0004_extra.sql"],
        ), patch(
            "bullmq.backends.postgres_connection.sql_loader.load_migration",
            side_effect=lambda filename: f"-- {filename}",
        ):
            version = await run_migrations(conn, skip_version_check=True)

        self.assertEqual(version, 4)
        conn.commit.assert_awaited_once()


class TestPostgresConnection(unittest.IsolatedAsyncioTestCase):
    def test_quote_schema_name_error_message_mentions_dollar_signs(self):
        with self.assertRaisesRegex(
            ValueError,
            r"letters, digits, underscores, or \$",
        ):
            quote_schema_name("bad-name")

    async def test_ensure_job_channel_listens_once_per_connection(self):
        listen_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connection = PostgresConnection()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            AsyncMock(return_value=listen_conn),
        ):
            first = await connection.ensure_job_channel()
            second = await connection.ensure_job_channel()

        self.assertIs(first, second)
        listen_conn.execute.assert_awaited_once_with("LISTEN bullmq_jobs")

    async def test_ensure_job_channel_relistens_after_reconnect(self):
        first_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        second_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(side_effect=[first_conn, second_conn])
        connection = PostgresConnection()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await connection.ensure_job_channel()
            first_conn.closed = True
            await connection.ensure_job_channel()

        self.assertEqual(connect.await_count, 2)
        first_conn.execute.assert_awaited_once_with("LISTEN bullmq_jobs")
        second_conn.execute.assert_awaited_once_with("LISTEN bullmq_jobs")

    async def test_reset_job_channel_forces_new_listen_connection(self):
        first_conn = SimpleNamespace(closed=False, execute=AsyncMock(), close=AsyncMock())
        second_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(side_effect=[first_conn, second_conn])
        connection = PostgresConnection()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await connection.ensure_job_channel()
            await connection.reset_job_channel()
            await connection.ensure_job_channel()

        first_conn.close.assert_awaited_once()
        self.assertEqual(connect.await_count, 2)
        second_conn.execute.assert_awaited_once_with("LISTEN bullmq_jobs")

    async def test_set_application_name_names_only_the_listen_connection(self):
        listen_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(return_value=listen_conn)
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            self.assertIsNone(connection._listen_conn)
            await connection.set_application_name("tenant_a:queue:w:1")

        self.assertEqual(connect.await_count, 1)
        self.assertIs(connection._listen_conn, listen_conn)
        self.assertIsNone(connection._conn)
        connection.wait_until_ready.assert_awaited_once()
        listen_conn.execute.assert_awaited_once_with(
            "SELECT set_config('application_name', %s, false)",
            ("tenant_a:queue:w:1",),
        )

    async def test_listen_connection_reapplies_name_after_reconnect(self):
        first_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        second_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(side_effect=[first_conn, second_conn])
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await connection.set_application_name("tenant_a:queue:w:1")
            first_conn.closed = True
            await connection.listen_connection()

        self.assertEqual(connect.await_count, 2)
        self.assertIsNone(connection._conn)
        second_conn.execute.assert_awaited_once_with(
            "SELECT set_config('application_name', %s, false)",
            ("tenant_a:queue:w:1",),
        )

    async def test_concurrent_set_application_name_opens_one_listen_connection(self):
        listen_conn = SimpleNamespace(closed=False, execute=AsyncMock())

        async def slow_connect(*args, **kwargs):
            await asyncio.sleep(0)
            return listen_conn

        connect = AsyncMock(side_effect=slow_connect)
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await asyncio.gather(
                connection.set_application_name("tenant_a:queue:w:1"),
                connection.set_application_name("tenant_a:queue:w:1"),
            )

        self.assertEqual(connect.await_count, 1)
        listen_conn.execute.assert_awaited_once_with(
            "SELECT set_config('application_name', %s, false)",
            ("tenant_a:queue:w:1",),
        )
        self.assertIsNone(connection._conn)

    async def test_concurrent_set_application_name_keeps_last_name(self):
        naming = asyncio.Event()
        release = asyncio.Event()

        async def slow_execute(query, params):
            naming.set()
            await release.wait()

        listen_conn = SimpleNamespace(closed=False, execute=AsyncMock(side_effect=slow_execute))
        connect = AsyncMock(return_value=listen_conn)
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            first = asyncio.create_task(connection.set_application_name("tenant_a:queue:w:1"))
            await naming.wait()  # the new connection is being named with w:1
            second = asyncio.create_task(connection.set_application_name("tenant_a:queue:w:2"))
            await asyncio.sleep(0)
            release.set()
            await asyncio.gather(first, second)

        self.assertEqual(connect.await_count, 1)
        listen_conn.execute.assert_awaited_with(
            "SELECT set_config('application_name', %s, false)",
            ("tenant_a:queue:w:2",),
        )
        self.assertEqual(connection._application_name, "tenant_a:queue:w:2")

    async def test_concurrent_rename_back_to_previous_name_is_not_skipped(self):
        naming = asyncio.Event()
        release = asyncio.Event()

        async def slow_execute(query, params):
            if params == ("tenant_a:queue:w:2",):
                naming.set()
                await release.wait()

        listen_conn = SimpleNamespace(closed=False, execute=AsyncMock(side_effect=slow_execute))
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()
        connection._listen_conn = listen_conn
        connection._listen_conn_name = "tenant_a:queue:w:1"

        first = asyncio.create_task(connection.set_application_name("tenant_a:queue:w:2"))
        await naming.wait()  # the connection is being renamed to w:2
        second = asyncio.create_task(connection.set_application_name("tenant_a:queue:w:1"))
        await asyncio.sleep(0)
        release.set()
        await asyncio.gather(first, second)

        listen_conn.execute.assert_awaited_with(
            "SELECT set_config('application_name', %s, false)",
            ("tenant_a:queue:w:1",),
        )
        self.assertEqual(connection._listen_conn_name, "tenant_a:queue:w:1")

    async def test_set_application_name_ignores_empty_name(self):
        connect = AsyncMock()
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await connection.set_application_name("")

        connect.assert_not_awaited()
        self.assertIsNone(connection._application_name)

    async def test_listen_connection_enables_tcp_keepalives(self):
        # A worker may block on the LISTEN connection for up to an hour, so a
        # silent drop must be detected in seconds, not after the OS default
        # keepalive idle time.
        listen_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(return_value=listen_conn)
        connection = PostgresConnection()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await connection.listen_connection()

        kwargs = connect.await_args.kwargs
        self.assertEqual(kwargs["keepalives"], 1)
        self.assertEqual(kwargs["keepalives_idle"], 10)

    async def test_set_application_name_updates_existing_listen_connection(self):
        listen_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(return_value=listen_conn)
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await connection.listen_connection()
            self.assertIsNotNone(connection._listen_conn)
            listen_conn.execute.assert_not_awaited()
            await connection.set_application_name("tenant_a:queue:w:2")

        self.assertEqual(connect.await_count, 1)
        self.assertIsNone(connection._conn)
        connection.wait_until_ready.assert_awaited_once()
        listen_conn.execute.assert_awaited_once_with(
            "SELECT set_config('application_name', %s, false)",
            ("tenant_a:queue:w:2",),
        )

    async def test_set_application_name_twice_keeps_last_name_on_listen_connection(self):
        listen_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(return_value=listen_conn)
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await connection.set_application_name("tenant_a:queue:w:1")
            await connection.set_application_name("tenant_a:queue:w:2")

        self.assertEqual(connect.await_count, 1)
        self.assertIsNone(connection._conn)
        self.assertEqual(listen_conn.execute.await_count, 2)
        listen_conn.execute.assert_awaited_with(
            "SELECT set_config('application_name', %s, false)",
            ("tenant_a:queue:w:2",),
        )

    async def test_set_application_name_raises_connect_error_and_retries(self):
        listen_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(
            side_effect=[psycopg.OperationalError("connection refused"), listen_conn]
        )
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            with self.assertRaises(psycopg.OperationalError):
                await connection.set_application_name("tenant_a:queue:w:1")
            await connection.set_application_name("tenant_a:queue:w:1")

        self.assertEqual(connect.await_count, 2)
        listen_conn.execute.assert_awaited_once_with(
            "SELECT set_config('application_name', %s, false)",
            ("tenant_a:queue:w:1",),
        )

    async def test_ensure_job_channel_listens_when_rebuild_is_in_progress(self):
        entered = asyncio.Event()
        gate = asyncio.Event()

        async def second_execute(query, params=None):
            if query.startswith("SELECT set_config"):
                entered.set()
                await gate.wait()

        first_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        second_conn = SimpleNamespace(
            closed=False, execute=AsyncMock(side_effect=second_execute)
        )
        connect = AsyncMock(side_effect=[first_conn, second_conn])
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await connection.set_application_name("tenant_a:queue:w:1")
            await connection.ensure_job_channel()
            first_conn.closed = True

            rebuild = asyncio.create_task(connection.listen_connection())
            await entered.wait()
            subscribe = asyncio.create_task(connection.ensure_job_channel())
            await asyncio.sleep(0)
            gate.set()
            results = await asyncio.gather(rebuild, subscribe)

        second_conn.execute.assert_any_await("LISTEN bullmq_jobs")
        self.assertEqual(results, [second_conn, second_conn])
        self.assertIs(connection._job_channel_listening, True)

    async def test_ensure_job_channel_does_not_mark_rebuilt_connection_as_listening(self):
        entered = asyncio.Event()
        gate = asyncio.Event()

        async def first_execute(query, params=None):
            if query == "LISTEN bullmq_jobs":
                entered.set()
                await gate.wait()

        first_conn = SimpleNamespace(
            closed=False, execute=AsyncMock(side_effect=first_execute)
        )
        second_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(side_effect=[first_conn, second_conn])
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            subscribe = asyncio.create_task(connection.ensure_job_channel())
            await entered.wait()
            first_conn.closed = True
            self.assertIs(await connection.listen_connection(), second_conn)
            gate.set()
            await subscribe

            self.assertIs(connection._job_channel_listening, False)
            result = await connection.ensure_job_channel()

        second_conn.execute.assert_awaited_once_with("LISTEN bullmq_jobs")
        self.assertIs(result, second_conn)

    async def test_ensure_job_channel_keeps_flag_set_by_newer_caller(self):
        entered = asyncio.Event()
        gate = asyncio.Event()

        async def first_execute(query, params=None):
            if query == "LISTEN bullmq_jobs":
                entered.set()
                await gate.wait()

        first_conn = SimpleNamespace(
            closed=False, execute=AsyncMock(side_effect=first_execute)
        )
        second_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(side_effect=[first_conn, second_conn])
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            stale = asyncio.create_task(connection.ensure_job_channel())
            await entered.wait()
            first_conn.closed = True
            await connection.ensure_job_channel()
            gate.set()
            await stale

        self.assertIs(connection._listen_conn, second_conn)
        self.assertIs(connection._job_channel_listening, True)
        second_conn.execute.assert_awaited_once_with("LISTEN bullmq_jobs")

    async def test_ensure_job_channel_does_not_mark_closed_connection_as_listening(self):
        entered = asyncio.Event()
        gate = asyncio.Event()

        async def first_execute(query, params=None):
            if query == "LISTEN bullmq_jobs":
                entered.set()
                await gate.wait()

        first_conn = SimpleNamespace(
            closed=False, execute=AsyncMock(side_effect=first_execute), close=AsyncMock()
        )
        connect = AsyncMock(side_effect=[first_conn])
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            subscribe = asyncio.create_task(connection.ensure_job_channel())
            await entered.wait()
            await connection.close()
            gate.set()
            await subscribe

        self.assertIsNone(connection._listen_conn)
        self.assertIs(connection._job_channel_listening, False)
        self.assertEqual(connect.await_count, 1)

    async def test_listen_connection_closes_new_connection_when_naming_fails(self):
        old_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        failing_conn = SimpleNamespace(
            closed=False,
            execute=AsyncMock(side_effect=psycopg.OperationalError("naming failed")),
            close=AsyncMock(),
        )
        next_conn = SimpleNamespace(closed=False, execute=AsyncMock())
        connect = AsyncMock(side_effect=[old_conn, failing_conn, next_conn])
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            await connection.set_application_name("tenant_a:queue:w:1")
            old_conn.closed = True
            with self.assertRaises(psycopg.OperationalError):
                await connection.listen_connection()
            failing_conn.close.assert_awaited_once()
            self.assertIs(connection._listen_conn, old_conn)

            self.assertIs(await connection.listen_connection(), next_conn)

        self.assertEqual(connect.await_count, 3)

    async def test_listen_connection_raises_naming_error_when_close_fails(self):
        failing_conn = SimpleNamespace(
            closed=False,
            execute=AsyncMock(side_effect=psycopg.OperationalError("naming failed")),
            close=AsyncMock(side_effect=RuntimeError("close failed")),
        )
        connect = AsyncMock(return_value=failing_conn)
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            with self.assertRaisesRegex(psycopg.OperationalError, "naming failed"):
                await connection.set_application_name("tenant_a:queue:w:1")

        failing_conn.close.assert_awaited_once()
        self.assertIsNone(connection._listen_conn)

    async def test_listen_connection_closes_new_connection_when_cancelled(self):
        entered = asyncio.Event()

        async def hang(query, params=None):
            entered.set()
            await asyncio.Event().wait()

        new_conn = SimpleNamespace(
            closed=False, execute=AsyncMock(side_effect=hang), close=AsyncMock()
        )
        connect = AsyncMock(return_value=new_conn)
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            task = asyncio.create_task(
                connection.set_application_name("tenant_a:queue:w:1")
            )
            await entered.wait()
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await task

        new_conn.close.assert_awaited_once()
        self.assertIsNone(connection._listen_conn)

    async def test_listen_connection_closes_new_connection_when_closed_during_rebuild(self):
        entered = asyncio.Event()
        gate = asyncio.Event()

        async def wait_for_gate(query, params=None):
            entered.set()
            await gate.wait()

        new_conn = SimpleNamespace(
            closed=False, execute=AsyncMock(side_effect=wait_for_gate), close=AsyncMock()
        )
        connect = AsyncMock(return_value=new_conn)
        connection = PostgresConnection()
        connection.wait_until_ready = AsyncMock()

        with patch(
            "bullmq.backends.postgres_connection.psycopg.AsyncConnection.connect",
            connect,
        ):
            task = asyncio.create_task(
                connection.set_application_name("tenant_a:queue:w:1")
            )
            await entered.wait()
            await connection.close()
            gate.set()
            with self.assertRaises(psycopg.OperationalError):
                await task

        new_conn.close.assert_awaited_once()
        self.assertIsNone(connection._listen_conn)


class TestPostgresWorkerListing(unittest.IsolatedAsyncioTestCase):
    async def test_get_workers_lists_python_worker_once(self):
        queue_name = f"__test_queue__{uuid4().hex}"
        queue = Queue(queue_name)

        async def process(job, token):
            return None

        worker = Worker(queue_name, process, {"name": "py-w"})

        async def started():
            while not worker.running:
                await asyncio.sleep(0.01)

        try:
            await asyncio.wait_for(started(), timeout=5)

            workers = await queue.get_workers()
        finally:
            await worker.close(force=True)
            await queue.close()

        self.assertEqual(len(workers), 1)


class _FailingNotifiesConnection:
    def __init__(self):
        self.closed = False

    def notifies(self, timeout=None, stop_after=None):
        class _Iter:
            def __aiter__(self):
                return self

            async def __anext__(self):
                raise psycopg.OperationalError("listen connection dropped")

        return _Iter()


class _IdleNotifiesConnection:
    """A LISTEN connection that never receives a NOTIFY (blocks until timeout)."""

    def __init__(self):
        self.closed = False

    def notifies(self, timeout=None, stop_after=None):
        async def _iter():
            await asyncio.sleep(timeout or 0)
            if False:
                yield

        return _iter()


class _FakeWaitConnection:
    def __init__(self):
        self.schema = "bullmq"
        self.ensure_job_channel = AsyncMock(
            side_effect=[_FailingNotifiesConnection(), _IdleNotifiesConnection()]
        )
        self.reset_job_channel = AsyncMock()


class TestPostgresBackendWaitForJob(unittest.IsolatedAsyncioTestCase):
    async def test_wait_for_job_reconnects_listen_channel_after_psycopg_error(self):
        connection = _FakeWaitConnection()
        backend = PostgresBackend("queue", connection)
        # No claimable job when the wait starts; after the dropped LISTEN
        # connection is rebuilt the probe finds the job whose NOTIFY was lost.
        backend._has_waiting_job = AsyncMock(side_effect=[False, True])
        backend._next_delay_ms = AsyncMock(return_value=None)

        marker = await backend.waitForJob(0.2)

        self.assertEqual(marker, ["bullmq_jobs", "queue", 0])
        connection.reset_job_channel.assert_awaited_once()
        self.assertEqual(connection.ensure_job_channel.await_count, 2)

    async def test_wait_for_job_does_not_poll_while_blocked(self):
        # The whole point of the large Postgres `maximumBlockTimeout` is that an
        # idle worker lets the database go quiet, so the wait must rely on
        # LISTEN/NOTIFY only — no periodic claimable-job probing.
        connection = SimpleNamespace(
            schema="bullmq",
            ensure_job_channel=AsyncMock(return_value=_IdleNotifiesConnection()),
            reset_job_channel=AsyncMock(),
        )
        backend = PostgresBackend("queue", connection)
        backend._has_waiting_job = AsyncMock(return_value=False)
        backend._next_delay_ms = AsyncMock(return_value=None)

        marker = await backend.waitForJob(0.2)

        self.assertIsNone(marker)
        self.assertEqual(backend._has_waiting_job.await_count, 1)

    async def test_wait_for_job_returns_future_marker_when_only_delayed_jobs_exist(self):
        connection = SimpleNamespace(
            schema="bullmq",
            ensure_job_channel=AsyncMock(return_value=_IdleNotifiesConnection()),
            reset_job_channel=AsyncMock(),
        )
        backend = PostgresBackend("queue", connection)
        backend._has_waiting_job = AsyncMock(return_value=False)
        backend._next_delay_ms = AsyncMock(side_effect=[500, 500])

        before = int(time.time() * 1000)
        marker = await backend.waitForJob(0.001)
        after = int(time.time() * 1000)
        expected_min = before + 400
        expected_max = after + 600

        self.assertEqual(marker[0], "bullmq_jobs")
        self.assertEqual(marker[1], "queue")
        self.assertGreaterEqual(marker[2], expected_min)
        self.assertLessEqual(marker[2], expected_max)
        self.assertEqual(backend._next_delay_ms.await_count, 2)


class TestPostgresBackendMetrics(unittest.IsolatedAsyncioTestCase):
    async def test_get_metrics_returns_the_redis_shape(self):
        backend = PostgresBackend("queue", SimpleNamespace(schema="bullmq"))
        backend._run = AsyncMock(
            return_value=SimpleNamespace(
                first_map=lambda: {
                    "total": 7,
                    "prev_ts": 1486459440000,
                    "prev_count": 6,
                    "data": [3, 4],
                    "num_points": 2,
                }
            )
        )

        metrics = await backend.getMetrics("completed", 0, 1)

        self.assertEqual(metrics, [["7", "1486459440000", "6"], ["3", "4"], 2])
        backend._run.assert_awaited_once_with(
            "get_metrics", ["queue", "completed", 0, 1]
        )

    async def test_get_metrics_count_is_the_whole_series_not_the_page(self):
        backend = PostgresBackend("queue", SimpleNamespace(schema="bullmq"))
        backend._run = AsyncMock(
            return_value=SimpleNamespace(
                first_map=lambda: {
                    "total": 7,
                    "prev_ts": 0,
                    "prev_count": 0,
                    "data": [3, 4],
                    "num_points": 5,
                }
            )
        )

        metrics = await backend.getMetrics("completed", 0, 1)

        self.assertEqual(metrics[2], 5)

    async def test_get_metrics_without_recorded_metrics(self):
        backend = PostgresBackend("queue", SimpleNamespace(schema="bullmq"))
        backend._run = AsyncMock(
            # get_metrics.sql always returns one row, zeroed when nothing was recorded.
            return_value=SimpleNamespace(
                first_map=lambda: {
                    "total": 0,
                    "prev_ts": 0,
                    "prev_count": 0,
                    "data": [],
                    "num_points": 0,
                }
            )
        )

        metrics = await backend.getMetrics("failed")

        self.assertEqual(metrics, [["0", "0", "0"], [], 0])


class TestPostgresBackendLockExtension(unittest.IsolatedAsyncioTestCase):
    async def test_extend_locks_batches_jobs_in_one_command(self):
        backend = PostgresBackend("queue", SimpleNamespace(schema="bullmq"))
        backend._run = AsyncMock(
            return_value=SimpleNamespace(maps=lambda: [{"id": "job-2"}])
        )

        with patch("bullmq.backends.postgres_backend._now_ms", return_value=123):
            failed = await backend.extendLocks(
                ["job-1", "job-2"],
                ["token-1", "token-2"],
                5000,
            )

        self.assertEqual(failed, ["job-2"])
        backend._run.assert_awaited_once_with(
            "extend_locks",
            ["queue", ["job-1", "job-2"], ["token-1", "token-2"], 5000, 123],
        )
