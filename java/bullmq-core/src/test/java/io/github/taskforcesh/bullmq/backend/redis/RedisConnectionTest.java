package io.github.taskforcesh.bullmq.backend.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.test.RedisTestBase;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisURI;

/**
 * Covers the connection helpers: cluster construction, dedicated blocking connections and close.
 */
class RedisConnectionTest extends RedisTestBase {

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
      byte[] key = "dedicated".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      assertThat(dedicated.strings().set(key, "ok".getBytes())).isEqualTo("OK");
      assertThat(dedicated.strings().get(key)).isEqualTo("ok".getBytes());
      byte[] zset = "blocking-zset".getBytes(java.nio.charset.StandardCharsets.UTF_8);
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

  @Test
  void dedicatedConnectionPropagatesClientOptionsAndRetryStrategy() {
    RedisConnection connection =
        RedisConnection.builder()
            .host(getRedisHost())
            .port(getRedisPort())
            .timeout(Duration.ofSeconds(10))
            .enableOfflineQueue(false)
            .enableReadyCheck(false)
            .retryStrategy(new ConnectionOptions.RetryStrategy(2, Duration.ofMillis(100)))
            .build();
    connection.connect();
    RedisConnection dedicated = null;
    try {
      dedicated = connection.newDedicatedConnection("-events");
      assertThat(dedicated.disconnectedBehavior())
          .isEqualTo(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
      assertThat(dedicated.clientOptions().isPingBeforeActivateConnection()).isFalse();
      assertThat(dedicated.clientOptions().isAutoReconnect()).isTrue();
      assertThat(dedicated.blockingStreams()).isNotNull();
    } finally {
      if (dedicated != null) {
        dedicated.close();
      }
      connection.closeBlocking();
      connection.close();
    }
  }
}
