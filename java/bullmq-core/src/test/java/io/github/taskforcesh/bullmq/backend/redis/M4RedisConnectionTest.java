package io.github.taskforcesh.bullmq.backend.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.test.RedisTestBase;
import io.lettuce.core.RedisURI;

/**
 * Covers the M4 connection helpers: cluster construction, dedicated blocking connections and close.
 */
class M4RedisConnectionTest extends RedisTestBase {

  @Test
  void clusterConnectionTracksClosedState() {
    RedisURI uri = RedisURI.create("redis://127.0.0.1:6379");
    RedisConnection cluster = new RedisConnection(List.of(uri), null, Duration.ofSeconds(5));
    try {
      assertThat(cluster.isClosed()).isFalse();
    } finally {
      cluster.close();
    }
    assertThat(cluster.isClosed()).isTrue();
  }

  @Test
  void dedicatedConnectionAndBlockingCommandsWorkWithoutClientName() {
    RedisURI uri =
        RedisURI.builder()
            .withHost(getRedisHost())
            .withPort(getRedisPort())
            .withTimeout(Duration.ofSeconds(10))
            .build();
    RedisConnection connection = new RedisConnection(uri, null, Duration.ofSeconds(10));
    connection.connect();
    RedisConnection dedicated = null;
    try {
      dedicated = connection.newDedicatedConnection(null);
      dedicated.connect();
      assertThat(dedicated.isClosed()).isFalse();
      byte[] key = "m4:dedicated".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      assertThat(dedicated.strings().set(key, "ok".getBytes())).isEqualTo("OK");
      assertThat(dedicated.strings().get(key)).isEqualTo("ok".getBytes());
      byte[] zset = "m4:blocking-zset".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      dedicated.blockingZsets().zadd(zset, 1, "member".getBytes());
      assertThat(dedicated.blockingZsets().zcard(zset)).isEqualTo(1);
    } finally {
      if (dedicated != null) {
        dedicated.close();
      }
      connection.closeBlocking();
      connection.close();
    }
    assertThat(dedicated.isClosed()).isTrue();
  }
}
