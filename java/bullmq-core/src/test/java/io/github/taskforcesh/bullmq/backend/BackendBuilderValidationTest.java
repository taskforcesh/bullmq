package io.github.taskforcesh.bullmq.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;

/** Unit coverage for BackendBuilder option mapping without opening a network connection. */
class BackendBuilderValidationTest {

  private static QueueBaseOptions queueOptions() {
    return QueueBaseOptions.builder()
        .name("q")
        .prefix("pre")
        .connection(ConnectionOptions.builder().build())
        .build();
  }

  @Test
  void buildMapsPasswordSentinelClusterAndSslOptions() {
    ConnectionOptions withPassword = ConnectionOptions.builder().password("secret").build();
    IQueueBackend standalone = BackendBuilder.create(withPassword, queueOptions()).build();
    assertThat(standalone).isInstanceOf(RedisBackend.class);
    assertThat(standalone.getKeys().getName()).isEqualTo("q");
    standalone.close();

    ConnectionOptions sentinelWithNodes =
        ConnectionOptions.builder()
            .sentinelMaster("master")
            .sentinelNodes(List.of(new ConnectionOptions.SentinelNode("h1", 26379)))
            .build();
    IQueueBackend sentinelNodes = BackendBuilder.create(sentinelWithNodes, queueOptions()).build();
    assertThat(sentinelNodes).isInstanceOf(RedisBackend.class);
    sentinelNodes.close();

    ConnectionOptions cluster =
        ConnectionOptions.builder()
            .password("secret")
            .useSsl(true)
            .database(2)
            .timeout(Duration.ofSeconds(3))
            .clusterNodes(List.of(new ConnectionOptions.ClusterNode("h2", 6379)))
            .build();
    IQueueBackend clusterBackend = BackendBuilder.create(cluster, queueOptions()).build();
    assertThat(clusterBackend).isInstanceOf(RedisBackend.class);
    clusterBackend.close();

    ConnectionOptions clusterNoPassword =
        ConnectionOptions.builder()
            .clusterNodes(List.of(new ConnectionOptions.ClusterNode("h3", 6380)))
            .build();
    IQueueBackend plainCluster = BackendBuilder.create(clusterNoPassword, queueOptions()).build();
    assertThat(plainCluster).isInstanceOf(RedisBackend.class);
    plainCluster.close();
  }

  @Test
  void buildMapsConnectionTuningOptions() {
    ConnectionOptions tuned =
        ConnectionOptions.builder()
            .enableOfflineQueue(false)
            .enableReadyCheck(false)
            .retryStrategy(new ConnectionOptions.RetryStrategy(5, Duration.ofMillis(250)))
            .build();
    IQueueBackend backend = BackendBuilder.create(tuned, queueOptions()).build();
    try {
      assertThat(backend).isInstanceOf(RedisBackend.class);
    } finally {
      backend.close();
    }
  }

  @Test
  void rejectsIncompleteSentinelConfiguration() {
    ConnectionOptions sentinelNoNodes =
        ConnectionOptions.builder().sentinelMaster("master").build();
    assertThatThrownBy(() -> BackendBuilder.create(sentinelNoNodes, queueOptions()).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("sentinelNodes");

    ConnectionOptions nodesNoMaster =
        ConnectionOptions.builder()
            .sentinelNodes(List.of(new ConnectionOptions.SentinelNode("h1", 26379)))
            .build();
    assertThatThrownBy(() -> BackendBuilder.create(nodesNoMaster, queueOptions()).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("sentinelMaster");
  }

  @Test
  void rejectsUnsupportedMaxRetriesPerRequestValue() {
    ConnectionOptions unsupported = ConnectionOptions.builder().maxRetriesPerRequest(7).build();
    assertThatThrownBy(() -> BackendBuilder.create(unsupported, queueOptions()).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxRetriesPerRequest")
        .hasMessageContaining("retryStrategy");
  }

  @Test
  void emptyPasswordAndInvalidTimeoutBehaveAsDocumented() {
    ConnectionOptions emptyPassword = ConnectionOptions.builder().password("").build();
    IQueueBackend backend = BackendBuilder.create(emptyPassword, queueOptions()).build();
    assertThat(backend).isInstanceOf(RedisBackend.class);
    backend.close();

    ConnectionOptions zeroTimeout = ConnectionOptions.builder().timeout(Duration.ZERO).build();
    assertThatThrownBy(() -> BackendBuilder.create(zeroTimeout, queueOptions()).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("timeout");
  }
}
