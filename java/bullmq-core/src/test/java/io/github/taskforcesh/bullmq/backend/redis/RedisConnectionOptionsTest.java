package io.github.taskforcesh.bullmq.backend.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.redis.RedisConnection.ConnectionConfig;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisURI;
import io.lettuce.core.cluster.ClusterClientOptions;
import io.lettuce.core.resource.Delay;

/** Unit coverage for mapping {@link ConnectionOptions} onto Lettuce client options. */
class RedisConnectionOptionsTest {

  @Test
  void mapsLettuceClientOptionsForStandaloneAndClusterConnections() {
    RedisConnection standalone =
        RedisConnection.builder()
            .enableOfflineQueue(false)
            .enableReadyCheck(false)
            .retryStrategy(new ConnectionOptions.RetryStrategy(0, Duration.ofSeconds(1)))
            .build();
    try {
      assertThat(standalone.clientOptions()).isNotInstanceOf(ClusterClientOptions.class);
      assertThat(standalone.disconnectedBehavior())
          .isEqualTo(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
      assertThat(standalone.clientOptions().isPingBeforeActivateConnection()).isFalse();
      assertThat(standalone.clientOptions().isAutoReconnect()).isFalse();
    } finally {
      standalone.close();
    }

    RedisConnection cluster =
        new RedisConnection(
            List.of(RedisURI.create("redis://127.0.0.1:6379")),
            "cluster-options",
            Duration.ofSeconds(5));
    try {
      assertThat(cluster.clientOptions()).isInstanceOf(ClusterClientOptions.class);
      ClusterClientOptions options = (ClusterClientOptions) cluster.clientOptions();
      assertThat(options.getDisconnectedBehavior())
          .isEqualTo(ClientOptions.DisconnectedBehavior.ACCEPT_COMMANDS);
      assertThat(options.isPingBeforeActivateConnection()).isTrue();
      assertThat(options.isAutoReconnect()).isTrue();
    } finally {
      cluster.close();
    }
  }

  @Test
  void backendBuilderPropagatesTuningOptionsToRedisConnection() {
    ConnectionOptions connectionOptions =
        ConnectionOptions.builder()
            .enableOfflineQueue(false)
            .enableReadyCheck(false)
            .retryStrategy(new ConnectionOptions.RetryStrategy(2, Duration.ofMillis(10)))
            .build();
    QueueBaseOptions queueOptions =
        QueueBaseOptions.builder().name("q").prefix("pre").connection(connectionOptions).build();
    IQueueBackend backend = BackendBuilder.create(connectionOptions, queueOptions).build();
    try {
      RedisConnection connection = ((RedisBackend) backend).getConnection();
      assertThat(connection.disconnectedBehavior())
          .isEqualTo(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
      assertThat(connection.clientOptions().isPingBeforeActivateConnection()).isFalse();
      assertThat(connection.clientOptions().isAutoReconnect()).isTrue();
    } finally {
      backend.close();
    }
  }

  @Test
  void defaultsUseAcceptCommandsAndAutoReconnect() {
    ConnectionConfig defaults = ConnectionConfig.defaults();
    ClientOptions options = defaults.toClientOptions(false);
    assertThat(options.getDisconnectedBehavior())
        .isEqualTo(ClientOptions.DisconnectedBehavior.ACCEPT_COMMANDS);
    assertThat(options.isPingBeforeActivateConnection()).isTrue();
    assertThat(options.isAutoReconnect()).isTrue();
  }

  @Test
  void validatesRetryStrategyValues() {
    assertThatThrownBy(
            () ->
                new ConnectionConfig(
                    true, true, new ConnectionOptions.RetryStrategy(-1, Duration.ofSeconds(1))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxRetries");
    assertThatThrownBy(
            () -> new ConnectionConfig(true, true, new ConnectionOptions.RetryStrategy(1, null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("retryDelay");
    assertThatThrownBy(
            () ->
                new ConnectionConfig(
                    true, true, new ConnectionOptions.RetryStrategy(1, Duration.ZERO)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("retryDelay");
  }

  @Test
  void reconnectDelayUsesFixedDelayAndBoundsAttempts() {
    Delay delay =
        RedisConnection.reconnectDelay(
            new ConnectionOptions.RetryStrategy(2, Duration.ofMillis(50)));
    assertThat(delay.createDelay(1)).isEqualTo(Duration.ofMillis(50));
    assertThat(delay.createDelay(2)).isEqualTo(Duration.ofMillis(50));
    assertThat(delay.createDelay(3)).isEqualTo(Duration.ofMillis(2_000_000_000L));

    Delay unlimited =
        RedisConnection.reconnectDelay(
            new ConnectionOptions.RetryStrategy(0, Duration.ofMillis(25)));
    assertThat(unlimited.createDelay(1)).isEqualTo(Duration.ofMillis(25));
    assertThat(unlimited.createDelay(1000)).isEqualTo(Duration.ofMillis(25));
  }

  @Test
  void builderRejectsInvalidTimeoutAndRetryStrategy() {
    assertThatThrownBy(() -> RedisConnection.builder().timeout(Duration.ZERO).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("timeout");
    assertThatThrownBy(
            () ->
                RedisConnection.builder()
                    .retryStrategy(new ConnectionOptions.RetryStrategy(1, Duration.ZERO))
                    .build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("retryDelay");
  }
}
