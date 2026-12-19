import asyncio
import os
import shutil
import socket
import subprocess
import time

import pytest
from redis.asyncio.retry import Retry
from redis.asyncio.sentinel import Sentinel
from redis.backoff import NoBackoff
from redis.exceptions import ConnectionError, TimeoutError

from bullmq import Queue, RedisSentinelOptions, Worker


def _free_ports(count):
    sockets = [socket.socket() for _ in range(count)]
    try:
        for sock in sockets:
            sock.bind(("127.0.0.1", 0))
        return [sock.getsockname()[1] for sock in sockets]
    finally:
        for sock in sockets:
            sock.close()


def _eventually(check, timeout=20):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(0.1)
    raise AssertionError("Redis Sentinel did not reach the expected topology")


@pytest.fixture
def sentinel_topology(tmp_path):
    if os.environ.get("BULLMQ_TEST_SENTINEL") != "1":
        pytest.skip("set BULLMQ_TEST_SENTINEL=1 to run the Redis Sentinel integration test")
    redis_server = shutil.which("redis-server")
    redis_cli = shutil.which("redis-cli")
    if not redis_server or not redis_cli:
        pytest.fail("redis-server and redis-cli must be on PATH")

    primary, replica, sentinel = _free_ports(3)
    processes = []

    def command(port, *args):
        return subprocess.run(
            [redis_cli, "-p", str(port), *args], capture_output=True, text=True, timeout=2
        ).stdout.strip()

    def launch(port, extra="", mode=()):
        config = tmp_path / f"{port}.conf"
        config.write_text(
            f"bind 127.0.0.1\nport {port}\ndir {tmp_path}\n"
            f"logfile {tmp_path / f'{port}.log'}\nsave \"\"\n{extra}",
            encoding="utf-8",
        )
        child = subprocess.Popen(
            [redis_server, str(config), *mode],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        processes.append(child)
        _eventually(lambda: command(port, "PING") == "PONG")
        return child

    try:
        primary_process = launch(primary)
        launch(replica, f"replicaof 127.0.0.1 {primary}\n")
        _eventually(lambda: "master_link_status:up" in command(replica, "INFO", "replication"))
        launch(
            sentinel,
            f"sentinel monitor bullmq-test 127.0.0.1 {primary} 1\n"
            "sentinel down-after-milliseconds bullmq-test 500\n"
            "sentinel failover-timeout bullmq-test 4000\n",
            mode=("--sentinel",),
        )
        _eventually(
            lambda: str(replica) in command(sentinel, "SENTINEL", "REPLICAS", "bullmq-test")
        )
        yield primary_process, replica, sentinel
    finally:
        for child in reversed(processes):
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait()


@pytest.mark.timeout(60)
def test_sentinel_worker_keeps_processing_after_primary_failover(sentinel_topology):
    asyncio.run(_exercise_worker_failover(*sentinel_topology))


async def _exercise_worker_failover(primary_process, replica, sentinel):
    nodes = [("127.0.0.1", sentinel)]
    options = RedisSentinelOptions(
        nodes,
        "bullmq-test",
        connection_kwargs={"retry": Retry(NoBackoff(), 0), "socket_connect_timeout": 0.5},
        sentinel_kwargs={"socket_timeout": 0.5},
    )
    completed = asyncio.Queue()

    async def process(job, token):
        return job.data

    queue = Queue("sentinel-test", {"connection": options})
    worker = Worker("sentinel-test", process, {"connection": options, "drainDelay": 1, "runRetryDelay": 100})
    worker.on("completed", lambda job, result: completed.put_nowait(result))
    try:
        await queue.add("before-failover", {"phase": 1})
        assert await asyncio.wait_for(completed.get(), 5) == {"phase": 1}

        primary_process.terminate()
        await asyncio.to_thread(primary_process.wait, timeout=3)
        async with Sentinel(nodes, socket_timeout=0.5) as monitor:
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                try:
                    if (await monitor.discover_master("bullmq-test"))[1] == replica:
                        break
                except (ConnectionError, TimeoutError):
                    pass
                await asyncio.sleep(0.1)
            else:
                pytest.fail("Sentinel did not promote the replica")

        await asyncio.wait_for(queue.add("after-failover", {"phase": 2}), 20)
        assert await asyncio.wait_for(completed.get(), 10) == {"phase": 2}
    finally:
        await asyncio.wait_for(worker.close(force=True), 5)
        await queue.close()
