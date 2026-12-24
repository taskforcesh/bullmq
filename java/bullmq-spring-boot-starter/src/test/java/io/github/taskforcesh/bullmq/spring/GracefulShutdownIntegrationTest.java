package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.Worker;
import io.github.taskforcesh.bullmq.backend.BackendBuilder;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.redis.RedisBackend;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.ConnectionOptions;
import io.github.taskforcesh.bullmq.opts.QueueBaseOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;
import io.github.taskforcesh.bullmq.spring.annotation.BullWorker;
import io.github.taskforcesh.bullmq.spring.lifecycle.SmartLifecycleRegistry;

/**
 * Graceful shutdown acceptance tests: in-flight jobs drain within the configured timeout, and
 * forcing shutdown after a timeout cancels the worker token while leaving the active job
 * recoverable by another worker.
 */
class GracefulShutdownIntegrationTest extends SpringTestSupport {

  @Test
  void gracefulShutdownDrainsInFlightJobWithinTimeout() throws Exception {
    String prefix = "graceful-shutdown-" + UUID.randomUUID();
    Map<String, Object> properties = baseProperties(prefix);
    properties.put("bullmq.lifecycle.shutdown-timeout", "10s");
    properties.put("bullmq.lifecycle.force-on-timeout", "true");

    GracefulShutdownWorker workerBean = null;
    ConfigurableApplicationContext context = null;
    CompletableFuture<Void> asyncClose = null;
    try {
      context = startContext(properties, GracefulShutdownConfig.class);
      workerBean = context.getBean(GracefulShutdownWorker.class);
      SmartLifecycleRegistry lifecycle = context.getBean(SmartLifecycleRegistry.class);
      Queue queue = lifecycle.getQueue("graceful");
      assertThat(queue).isNotNull();
      RedisBackend backend = (RedisBackend) queue.getBackend();
      Worker managedWorker = singleWorker(lifecycle);

      Job job = queue.add("graceful-job", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
      assertThat(workerBean.started.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(awaitState(queue, job.getId(), JobState.ACTIVE)).isTrue();
      CancellationToken token = workerBean.token.get();
      assertThat(token).isNotNull();
      assertThat(token.isCancellationRequested()).isFalse();
      assertThat(managedWorker.isRunning()).isTrue();

      asyncClose = CompletableFuture.runAsync(context::close);
      awaitTrue(managedWorker::isClosing, 5_000);

      // The close is now draining the active job instead of cancelling it.
      assertThat(asyncClose.isDone()).isFalse();
      assertThat(token.isCancellationRequested()).isFalse();
      assertThat(awaitState(queue, job.getId(), JobState.ACTIVE)).isTrue();

      workerBean.release.countDown();
      asyncClose.get(15, TimeUnit.SECONDS);

      assertThat(lifecycle.isRunning()).isFalse();
      assertThat(token.isCancellationRequested()).isFalse();
      assertThat(managedWorker.isRunning()).isFalse();
      assertThat(managedWorker.isClosing()).isTrue();
      assertThat(backend.getConnection().isClosed()).isTrue();

      Queue probe = probeQueue(prefix, "graceful");
      try {
        assertThat(awaitState(probe, job.getId(), JobState.COMPLETED)).isTrue();
        JobData completed =
            probe.getJob(job.getId()).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(completed.returnValue).isEqualTo("drained");
      } finally {
        probe.close();
      }
    } finally {
      if (workerBean != null) {
        workerBean.release.countDown();
      }
      if (asyncClose != null) {
        try {
          asyncClose.get(15, TimeUnit.SECONDS);
        } catch (Exception ignored) {
          // The primary assertion failure is more useful than cleanup noise.
        }
      }
      if (context != null && context.isActive()) {
        context.close();
      }
    }
  }

  @Test
  void forcedShutdownCancelsWorkerAndLeavesJobForStalledRecovery() throws Exception {
    String prefix = "forced-shutdown-" + UUID.randomUUID();
    Map<String, Object> properties = baseProperties(prefix);
    properties.put("bullmq.lifecycle.shutdown-timeout", "300ms");
    properties.put("bullmq.lifecycle.force-on-timeout", "true");
    properties.put("bullmq.worker.lock-duration", "300");
    properties.put("bullmq.worker.lock-renewal-interval", "0");

    ForcedShutdownWorker workerBean = null;
    ConfigurableApplicationContext context = null;
    Queue probe = null;
    Worker recoveryWorker = null;
    try {
      context = startContext(properties, ForcedShutdownConfig.class);
      workerBean = context.getBean(ForcedShutdownWorker.class);
      SmartLifecycleRegistry lifecycle = context.getBean(SmartLifecycleRegistry.class);
      Queue queue = lifecycle.getQueue("forced");
      assertThat(queue).isNotNull();
      RedisBackend backend = (RedisBackend) queue.getBackend();
      Worker managedWorker = singleWorker(lifecycle);
      String workerId = workerIdFor(lifecycle, managedWorker);

      Job job = queue.add("forced-job", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
      assertThat(workerBean.started.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(awaitState(queue, job.getId(), JobState.ACTIVE)).isTrue();
      CancellationToken token = workerBean.token.get();
      assertThat(token).isNotNull();
      assertThat(lifecycle.getCancellationToken(workerId)).isSameAs(token);

      long before = System.nanoTime();
      context.close();
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);

      assertThat(elapsedMs).isLessThan(5_000);
      assertThat(lifecycle.isRunning()).isFalse();
      assertThat(token.isCancellationRequested()).isTrue();
      assertThat(managedWorker.isRunning()).isFalse();
      assertThat(managedWorker.isClosing()).isTrue();
      assertThat(backend.getConnection().isClosed()).isTrue();

      probe = probeQueue(prefix, "forced");
      assertThat(awaitState(probe, job.getId(), JobState.ACTIVE)).isTrue();
      JobData stillActive =
          probe.getJob(job.getId()).toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertThat(stillActive.returnValue).isNull();

      recoveryWorker =
          Worker.create(
              probe,
              ignored -> CompletableFuture.completedFuture("recovered"),
              WorkerOptions.builder()
                  .stalledInterval(150)
                  .lockDuration(30_000)
                  .lockRenewalInterval(0)
                  .build());
      recoveryWorker.start();

      assertThat(awaitState(probe, job.getId(), JobState.COMPLETED)).isTrue();
      JobData recovered = probe.getJob(job.getId()).toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertThat(recovered.returnValue).isEqualTo("recovered");
    } finally {
      if (recoveryWorker != null) {
        try {
          recoveryWorker.close(true).toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
          // The primary assertion failure is more useful than cleanup noise.
        }
      }
      if (probe != null) {
        probe.close();
      }
      if (workerBean != null) {
        workerBean.release.countDown();
      }
      if (context != null && context.isActive()) {
        context.close();
      }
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

  private ConfigurableApplicationContext startContext(
      Map<String, Object> properties, Class<?> configurationClass) {
    return new SpringApplicationBuilder(SpringBootTestApplication.class, configurationClass)
        .web(WebApplicationType.NONE)
        .properties(properties)
        .run();
  }

  private static Worker singleWorker(SmartLifecycleRegistry lifecycle) {
    assertThat(lifecycle.getWorkers()).hasSize(1);
    return lifecycle.getWorkers().values().iterator().next();
  }

  private static String workerIdFor(SmartLifecycleRegistry lifecycle, Worker worker) {
    return lifecycle.getWorkers().entrySet().stream()
        .filter(entry -> entry.getValue() == worker)
        .map(Map.Entry::getKey)
        .findFirst()
        .orElseThrow();
  }

  private static void awaitTrue(BooleanSupplier condition, long timeoutMs)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
      Thread.sleep(10);
    }
    assertThat(condition.getAsBoolean()).isTrue();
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
  static class GracefulShutdownConfig {

    @Bean
    GracefulShutdownWorker gracefulShutdownWorker() {
      return new GracefulShutdownWorker();
    }
  }

  @Configuration
  static class ForcedShutdownConfig {

    @Bean
    ForcedShutdownWorker forcedShutdownWorker() {
      return new ForcedShutdownWorker();
    }
  }

  /** Worker whose in-flight job stays active until the test releases it. */
  public static class GracefulShutdownWorker {

    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicReference<CancellationToken> token = new AtomicReference<>();

    @BullWorker(queue = "graceful")
    public String process(Job job, CancellationToken cancellationToken) {
      token.set(cancellationToken);
      started.countDown();
      awaitRelease(release);
      return "drained";
    }
  }

  /** Worker whose processor never finishes before the forced shutdown timeout. */
  public static class ForcedShutdownWorker {

    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicReference<CancellationToken> token = new AtomicReference<>();

    @BullWorker(queue = "forced", lockDuration = 300, lockRenewalInterval = 0)
    public String process(Job job, CancellationToken cancellationToken) {
      token.set(cancellationToken);
      started.countDown();
      awaitRelease(release);
      return "late";
    }
  }

  private static void awaitRelease(CountDownLatch release) {
    boolean released = false;
    while (!released) {
      try {
        released = release.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException ignored) {
        // Keep the job active until the test releases the processor.
      }
    }
  }
}
