"""
Tests for bullmq.utils helpers that do not need a Redis connection.
"""

import asyncio
import logging
import unittest

from bullmq.utils import extract_result


def failed_task(exc: Exception) -> asyncio.Future:
    loop = asyncio.new_event_loop()
    try:
        future = loop.create_future()
        future.set_exception(exc)
        return future
    finally:
        loop.close()


class TestExtractResult(unittest.TestCase):
    def test_returns_result_of_successful_task(self):
        loop = asyncio.new_event_loop()
        try:
            future = loop.create_future()
            future.set_result("done")
        finally:
            loop.close()

        self.assertEqual(extract_result(future, lambda *args: None), "done")

    def test_failure_is_logged_through_bullmq_logger_and_emitted(self):
        error = ValueError("boom")
        emitted = []

        with self.assertLogs("bullmq", level="ERROR") as logs:
            result = extract_result(failed_task(error), lambda *args: emitted.append(args))

        self.assertIsNone(result)
        self.assertEqual(emitted, [("error", error)])
        self.assertEqual(len(logs.records), 1)
        self.assertIs(logs.records[0].exc_info[1], error)

    def test_failure_output_can_be_silenced_by_the_application(self):
        records = []
        handler = logging.Handler()
        handler.emit = records.append
        bullmq_logger = logging.getLogger("bullmq")
        previous_level = bullmq_logger.level
        bullmq_logger.addHandler(handler)
        bullmq_logger.setLevel(logging.CRITICAL)
        try:
            extract_result(failed_task(ValueError("secret")), lambda *args: None)
        finally:
            bullmq_logger.setLevel(previous_level)
            bullmq_logger.removeHandler(handler)

        self.assertEqual(records, [])

    def test_connection_closed_by_server_is_ignored(self):
        emitted = []

        with self.assertNoLogs("bullmq", level="ERROR"):
            extract_result(
                failed_task(Exception("Connection closed by server.")),
                lambda *args: emitted.append(args),
            )

        self.assertEqual(emitted, [])


if __name__ == "__main__":
    unittest.main()
