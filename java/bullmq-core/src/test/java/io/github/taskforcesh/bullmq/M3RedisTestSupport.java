package io.github.taskforcesh.bullmq;

import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.test.RedisTestBase;

/** Shared setup helpers for the M3 integration tests. */
abstract class M3RedisTestSupport extends RedisTestBase {

  protected static final String PREFIX = "bull";

  protected ConnectionOptions connectionOptions() {
    return ConnectionOptions.builder()
        .host(getRedisHost())
        .port(getRedisPort())
        .timeout(Duration.ofSeconds(30))
        .build();
  }

  protected RedisBackend createBackend(String queueName) {
    var queueOptions =
        QueueBaseOptions.builder()
            .name(queueName)
            .prefix(PREFIX)
            .connection(connectionOptions())
            .build();
    return (RedisBackend)
        BackendBuilder.create(connectionOptions(), queueOptions)
            .buildAndWaitReady(Duration.ofSeconds(30), Duration.ofMillis(100));
  }

  protected static <T> T await(CompletionStage<T> stage) {
    try {
      return stage.toCompletableFuture().get(30, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new AssertionError("Async operation failed", e);
    }
  }
}
