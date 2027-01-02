package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.spring.annotation.BullWorker;
import io.github.taskforcesh.bullmq.spring.lifecycle.SmartLifecycleRegistry;

class BullMQLifecycleIntegrationTest extends SpringTestSupport {

  @Test
  void gracefulShutdownDrainsInFlightJobsAndClosesResources() throws Exception {
    String prefix = "lifecycle-graceful";
    Map<String, Object> properties = baseProperties(prefix);
    properties.put("bullmq.lifecycle.shutdown-timeout", "10s");

    ConfigurableApplicationContext context = startContext(properties);
    LifecycleWorker workerBean = context.getBean(LifecycleWorker.class);
    SmartLifecycleRegistry lifecycle = context.getBean(SmartLifecycleRegistry.class);
    Queue queue = lifecycle.getQueue("lifecycle");
    assertThat(queue).isNotNull();
    RedisBackend backend = (RedisBackend) queue.getBackend();

    Job job = queue.add("graceful", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
    assertThat(workerBean.started.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(awaitState(queue, job.getId(), JobState.ACTIVE)).isTrue();

    // Run the close on a separate thread so the test can observe it waiting for the in-flight job.
    CompletableFuture<Void> asyncClose =
        CompletableFuture.runAsync(
            () -> {
              try {
                context.close();
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            });
    Thread.sleep(250);
    assertThat(asyncClose.isDone()).isFalse();

    workerBean.release.countDown();
    asyncClose.get(15, TimeUnit.SECONDS);
    assertThat(lifecycle.isRunning()).isFalse();
    assertThat(backend.getConnection().isClosed()).isTrue();

    Queue probe = probeQueue(prefix, "lifecycle");
    try {
      assertThat(awaitState(probe, job.getId(), JobState.COMPLETED)).isTrue();
      assertThat(
              probe.getJob(job.getId()).toCompletableFuture().get(5, TimeUnit.SECONDS).returnValue)
          .isEqualTo("done");
    } finally {
      probe.close();
    }
  }

  @Test
  void forcedShutdownLeavesActiveJobForStallRecovery() throws Exception {
    String prefix = "lifecycle-force";
    Map<String, Object> properties = baseProperties(prefix);
    properties.put("bullmq.lifecycle.shutdown-timeout", "200ms");
    properties.put("bullmq.lifecycle.force-on-timeout", "true");

    ConfigurableApplicationContext context = startContext(properties);
    LifecycleWorker workerBean = context.getBean(LifecycleWorker.class);
    SmartLifecycleRegistry lifecycle = context.getBean(SmartLifecycleRegistry.class);
    Queue queue = lifecycle.getQueue("lifecycle");
    assertThat(queue).isNotNull();
    RedisBackend backend = (RedisBackend) queue.getBackend();

    Job job = queue.add("forced", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
    assertThat(workerBean.started.await(5, TimeUnit.SECONDS)).isTrue();

    long before = System.currentTimeMillis();
    context.close();
    long elapsed = System.currentTimeMillis() - before;
    try {
      assertThat(elapsed).isLessThan(5_000);
      assertThat(lifecycle.isRunning()).isFalse();
      assertThat(backend.getConnection().isClosed()).isTrue();

      Queue probe = probeQueue(prefix, "lifecycle");
      try {
        assertThat(awaitState(probe, job.getId(), JobState.ACTIVE)).isTrue();
      } finally {
        probe.close();
      }
    } finally {
      workerBean.release.countDown();
    }
  }

  @Test
  void shutdownWithoutForceWaitsForInFlightJobAfterTimeout() throws Exception {
    String prefix = "lifecycle-wait";
    Map<String, Object> properties = baseProperties(prefix);
    properties.put("bullmq.lifecycle.shutdown-timeout", "100ms");
    properties.put("bullmq.lifecycle.force-on-timeout", "false");

    ConfigurableApplicationContext context = startContext(properties);
    LifecycleWorker workerBean = context.getBean(LifecycleWorker.class);
    SmartLifecycleRegistry lifecycle = context.getBean(SmartLifecycleRegistry.class);
    Queue queue = lifecycle.getQueue("lifecycle");
    assertThat(queue).isNotNull();
    Job job = queue.add("wait", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
    assertThat(workerBean.started.await(5, TimeUnit.SECONDS)).isTrue();

    CompletableFuture<Void> asyncClose =
        CompletableFuture.runAsync(
            () -> {
              try {
                context.close();
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            });
    Thread.sleep(300);
    assertThat(asyncClose.isDone()).isFalse();
    workerBean.release.countDown();
    asyncClose.get(15, TimeUnit.SECONDS);

    Queue probe = probeQueue(prefix, "lifecycle");
    try {
      assertThat(awaitState(probe, job.getId(), JobState.COMPLETED)).isTrue();
    } finally {
      probe.close();
    }
  }

  private Map<String, Object> baseProperties(String prefix) {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("bullmq.redis.host", REDIS.getRedisHost());
    properties.put("bullmq.redis.port", REDIS.getRedisPort());
    properties.put("bullmq.prefix", prefix);
    properties.put("bullmq.events.blocking-timeout", "300");
    properties.put("bullmq.worker.lock-renewal-interval", "0");
    return properties;
  }

  private ConfigurableApplicationContext startContext(Map<String, Object> properties) {
    return new SpringApplicationBuilder(SpringBootTestApplication.class, LifecycleTestConfig.class)
        .web(WebApplicationType.NONE)
        .properties(properties)
        .run();
  }

  private Queue probeQueue(String prefix, String queueName) {
    ConnectionOptions connection =
        ConnectionOptions.builder()
            .host(REDIS.getRedisHost())
            .port(REDIS.getRedisPort())
            .timeout(Duration.ofSeconds(10))
            .build();
    QueueBaseOptions options =
        QueueBaseOptions.builder().name(queueName).prefix(prefix).connection(connection).build();
    IQueueBackend backend =
        BackendBuilder.create(connection, options)
            .buildAndWaitReady(Duration.ofSeconds(10), Duration.ofMillis(100));
    Queue queue = new Queue(backend, queueName, prefix);
    queue.connect();
    return queue;
  }

  private static boolean awaitState(Queue queue, String jobId, JobState expected) throws Exception {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      JobState state = queue.getState(jobId).toCompletableFuture().get(5, TimeUnit.SECONDS);
      if (state == expected) {
        return true;
      }
      Thread.sleep(25);
    }
    return false;
  }

  @Configuration
  static class LifecycleTestConfig {

    @Bean
    LifecycleWorker lifecycleWorker() {
      return new LifecycleWorker();
    }
  }

  public static class LifecycleWorker {

    volatile CountDownLatch started = new CountDownLatch(1);
    volatile CountDownLatch release = new CountDownLatch(1);

    @BullWorker(queue = "lifecycle")
    public String process(Job job) {
      started.countDown();
      boolean released = false;
      while (!released) {
        try {
          released = release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
          // Keep the job active until the test releases the processor.
        }
      }
      return "done";
    }
  }
}
