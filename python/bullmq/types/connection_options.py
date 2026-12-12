from dataclasses import dataclass, field
from typing import Any, Sequence, Union

import redis.asyncio as redis
from redis.asyncio.cluster import RedisCluster


@dataclass(frozen=True)
class RedisSentinelOptions:
    """Discover the writable Redis primary for a named Sentinel service.

    Connection options apply to the primary; Sentinel options apply to the
    discovery endpoints (for example, when their credentials differ).
    """

    sentinels: Sequence[tuple[str, int]]
    service_name: str
    connection_kwargs: dict[str, Any] = field(default_factory=dict)
    sentinel_kwargs: dict[str, Any] = field(default_factory=dict)


ConnectionOptions = Union[dict[str, Any], str, redis.Redis, RedisCluster, RedisSentinelOptions]
"""
A Redis URL, connection keyword arguments, a ready redis-py client
(standalone or cluster), or Redis Sentinel configuration.
"""
