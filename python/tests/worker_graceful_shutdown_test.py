import asyncio
import unittest
from unittest.mock import AsyncMock, patch

from bullmq import Worker


class TestGracefulShutdown(unittest.IsolatedAsyncioTestCase):
    async def test_lock_manager_stays_open_until_all_processors_finish(self):
        with patch("bullmq.worker.create_backend") as backend:
            backend.return_value.setName = AsyncMock()
            backend.return_value.close = AsyncMock()
            worker = Worker("drain", None, {"concurrency": 2})

        first = asyncio.Event()
        last = asyncio.Event()

        async def processor(gate):
            await gate.wait()

        async def first_drained():
            while len(worker.processing) == 2:
                await asyncio.sleep(0)

        worker.processing = {
            asyncio.create_task(processor(first)),
            asyncio.create_task(processor(last)),
        }
        running = asyncio.create_task(worker.run())
        closing = asyncio.create_task(worker.close())
        try:
            await asyncio.sleep(0)
            self.assertTrue(worker.closing)
            first.set()
            await asyncio.wait_for(first_drained(), 2)
            self.assertEqual(len(worker.processing), 1)
            self.assertFalse(worker.lockManager.closed)
        finally:
            last.set()
            await asyncio.wait_for(asyncio.gather(running, closing), 2)
        self.assertTrue(worker.lockManager.closed)
