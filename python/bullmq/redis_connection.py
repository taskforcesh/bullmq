import redis.asyncio as redis
from redis.asyncio.cluster import RedisCluster
from typing import Optional
from redis.backoff import ExponentialBackoff
from redis.asyncio.retry import Retry
from redis.exceptions import (
   BusyLoadingError,
   ConnectionError,
   TimeoutError
)
import warnings
import os
from bullmq.types.connection_options import ConnectionOptions
from bullmq.utils import isRedisVersionLowerThan, is_redis_cluster, get_cluster_nodes, get_node_client
from bullmq import __version__ as package_version

basePath = os.path.dirname(os.path.realpath(__file__))

# Script definitions mapping script names to their file names
SCRIPT_DEFINITIONS = {
    "addStandardJob": "addStandardJob-9.lua",
    "addDelayedJob": "addDelayedJob-6.lua",
    "addJobScheduler": "addJobScheduler-11.lua",
    "addParentJob": "addParentJob-6.lua",
    "addPrioritizedJob": "addPrioritizedJob-9.lua",
    "getJobScheduler": "getJobScheduler-1.lua",
    "changePriority": "changePriority-7.lua",
    "cleanJobsInSet": "cleanJobsInSet-3.lua",
    "drain": "drain-5.lua",
    "extendLock": "extendLock-2.lua",
    "extendLocks": "extendLocks-1.lua",
    "getCounts": "getCounts-1.lua",
    "getCountsPerPriority": "getCountsPerPriority-2.lua",
    "getJobs": "getJobs-1.lua",
    "getMetrics": "getMetrics-2.lua",
    "getRanges": "getRanges-1.lua",
    "getState": "getState-8.lua",
    "getStateV2": "getStateV2-8.lua",
    "isJobInList": "isJobInList-1.lua",
    "moveJobFromActiveToWait": "moveJobFromActiveToWait-9.lua",
    "moveStalledJobsToWait": "moveStalledJobsToWait-9.lua",
    "moveToActive": "moveToActive-11.lua",
    "moveToDelayed": "moveToDelayed-11.lua",
    "moveToFinished": "moveToFinished-14.lua",
    "moveToWaitingChildren": "moveToWaitingChildren-7.lua",
    "obliterate": "obliterate-2.lua",
    "pause": "pause-7.lua",
    "promote": "promote-9.lua",
    "releaseParentIfNoPendingDependencies": "releaseParentIfNoPendingDependencies-2.lua",
    "removeJob": "removeJob-2.lua",
    "removeJobScheduler": "removeJobScheduler-3.lua",
    "reprocessJob": "reprocessJob-9.lua",
    "retryJob": "retryJob-11.lua",
    "moveJobsToWait": "moveJobsToWait-10.lua",
    "saveStacktrace": "saveStacktrace-1.lua",
    "updateData": "updateData-1.lua",
    "updateJobScheduler": "updateJobScheduler-12.lua",
    "updateProgress": "updateProgress-3.lua",
}


def loadScript(name: str) -> str:
    """
    Load a Lua script by name from the commands directory.
    """
    with open(f"{basePath}/commands/{name}", "r") as file:
        return file.read()


class RedisConnection:
    """
    RedisConnection class
    """

    minimum_version = '5.0.0'
    recommended_minimum_version = '6.2.0'

    capabilities = {
        "canBlockFor1Ms": True,
        "canDoubleTimeout": False
    }

    def __init__(
        self,
        redisOpts: ConnectionOptions = {},
        skipVersionCheck: bool = False,
        skipWaitingForReady: bool = False,
        blockingTimeout: Optional[float] = None,
    ):
        if skipWaitingForReady:
            warnings.warn(
                "skipWaitingForReady is deprecated and has no effect. It will be removed in a future release.",
                DeprecationWarning,
                stacklevel=2,
            )
        self.version: Optional[str] = None
        self.skipVersionCheck = skipVersionCheck
        retry = Retry(ExponentialBackoff(cap=20, base=1), 20)
        retry_errors = [BusyLoadingError, ConnectionError, TimeoutError]

        if isinstance(redisOpts, (redis.Redis, RedisCluster)):
            self.conn = redisOpts
        elif isinstance(redisOpts, dict):
            defaultOpts = {
                "host": "localhost",
                "port": 6379,
                "db": 0,
                "password": None,
                "username": None,
            }
            finalOpts = {**defaultOpts, **redisOpts}
            finalOpts.pop('single_connection_client', None)

            self.conn = redis.Redis(decode_responses=True, retry=retry, retry_on_error=retry_errors, single_connection_client=True, **finalOpts)
        else:
            self.conn = redis.from_url(redisOpts, decode_responses=True, retry=retry,
                retry_on_error=retry_errors, single_connection_client=True)

        if blockingTimeout is not None and self.conn is not redisOpts:
            self._ensure_socket_timeout_exceeds(blockingTimeout)

        if self.conn is not redisOpts and not (
            isinstance(redisOpts, dict)
            and ("driver_info" in redisOpts or "lib_name" in redisOpts)
        ):
            self._add_driver_info()

        self.commands = {}
        self.loadCommands()

    def _add_driver_info(self) -> None:
        """
        Identify BullMQ to the Redis server through redis-py's client
        identification (``CLIENT SETINFO``), so BullMQ connections show up as
        ``redis-py(bullmq_vX.Y.Z)`` in ``CLIENT LIST``. Uses the ``DriverInfo``
        API on redis-py >= 7.2 and falls back to ``lib_name`` on older
        versions; ``lib_version`` is left to redis-py's own default. Only
        clients created by this class are tagged: user-provided client
        instances, and options that already carry ``driver_info`` or
        ``lib_name``, are left untouched.
        """
        pool = getattr(self.conn, "connection_pool", None)
        connection_kwargs = getattr(pool, "connection_kwargs", None)
        if not isinstance(connection_kwargs, dict):
            return
        try:
            from redis.driver_info import DriverInfo
        except ImportError:
            connection_kwargs["lib_name"] = f"redis-py(bullmq_v{package_version})"
            return
        connection_kwargs["driver_info"] = DriverInfo().add_upstream_driver(
            "bullmq", package_version
        )

    def _ensure_socket_timeout_exceeds(self, blocking_timeout: float) -> None:
        """
        Make sure a client-side socket read cannot time out before a blocking
        command (BZPOPMIN, XREAD BLOCK, ...) of up to ``blocking_timeout``
        seconds returns. redis-py >= 8 defaults ``socket_timeout`` to 5s,
        which would otherwise abort longer blocking calls and make the retry
        layer silently reconnect. Only clients created by this class are
        adjusted; user-provided client instances are left untouched.
        """
        pool = getattr(self.conn, "connection_pool", None)
        connection_kwargs = getattr(pool, "connection_kwargs", None)
        if not isinstance(connection_kwargs, dict):
            return
        if blocking_timeout <= 0:
            connection_kwargs["socket_timeout"] = None
            if "orig_socket_timeout" in connection_kwargs:
                connection_kwargs["orig_socket_timeout"] = None
            return
        socket_timeout = connection_kwargs.get("socket_timeout")
        if "socket_timeout" not in connection_kwargs:
            socket_timeout = connection_kwargs.get("orig_socket_timeout")
        if socket_timeout is not None and socket_timeout <= blocking_timeout:
            adjusted_timeout = blocking_timeout + socket_timeout
            connection_kwargs["socket_timeout"] = adjusted_timeout
            if "orig_socket_timeout" in connection_kwargs:
                connection_kwargs["orig_socket_timeout"] = adjusted_timeout

    def loadCommands(self) -> None:
        """
        Load and register all Lua scripts on the Redis client.
        This is called once during initialization to avoid re-registering
        scripts on every Scripts instance creation.
        """
        for name, filename in SCRIPT_DEFINITIONS.items():
            self.commands[name] = self.conn.register_script(loadScript(filename))

    def disconnect(self):
        """
        Disconnect from Redis
        """
        return self.conn.disconnect()

    async def close(self) -> None:
        """
        Close the connection
        """
        return await self.conn.aclose()

    async def getRedisVersion(self) -> Optional[str]:
        if self.version is not None:
            return self.version

        # Mirror the JS RedisConnection: when skipVersionCheck is enabled we
        # report the minimum supported version without calling INFO. This lets
        # callers bypass the version comparison while still getting capability
        # flags consistent with a baseline-compatible Redis.
        if self.skipVersionCheck:
            self.version = self.minimum_version
            self.capabilities = {
                "canBlockFor1Ms": not isRedisVersionLowerThan(self.version, '7.0.8'),
                "canDoubleTimeout": not isRedisVersionLowerThan(self.version, '6.0.0'),
            }
            return self.version

        doc = await self.conn.info()
        if doc.get("maxmemory_policy") != "noeviction":
            warnings.warn(f'IMPORTANT! Eviction policy is {doc.get("maxmemory_policy")}. It should be "noeviction"')

        self.version = doc.get("redis_version")

        self.capabilities = {
            "canBlockFor1Ms": not isRedisVersionLowerThan(self.version, '7.0.8'),
            "canDoubleTimeout": not isRedisVersionLowerThan(self.version, '6.0.0')
        }
        return self.version

    async def cluster_nodes(self) -> list:
        """
        The nodes of a cluster client, connecting first: a fresh redis-py
        RedisCluster only discovers its nodes when it first connects.
        """
        if isinstance(self.conn, RedisCluster):
            await self.conn.initialize()
        return get_cluster_nodes(self.conn)

    async def set_client_name(self, name: str) -> None:
        if not name:
            return

        self.client_name = name

        if is_redis_cluster(self.conn):
            for node in await self.cluster_nodes():
                node_client = get_node_client(node)
                self._set_client_name_on_pool(node_client, name)
                await self._set_client_name_on_client(node_client, name)
        else:
            self._set_client_name_on_pool(self.conn, name)
            await self._set_client_name_on_client(self.conn, name)

    async def _set_client_name_on_client(self, client, name: str) -> None:
        if hasattr(client, "client_setname"):
            await client.client_setname(name)
        else:
            await client.execute_command("CLIENT", "SETNAME", name)

    def _set_client_name_on_pool(self, client, name: str) -> None:
        # Cluster nodes hold their connection settings directly, without a pool.
        pool = getattr(client, "connection_pool", client)
        connection_kwargs = getattr(pool, "connection_kwargs", None)
        if isinstance(connection_kwargs, dict):
            connection_kwargs["client_name"] = name
