package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.taskforcesh.bullmq.Job;
import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.spring.annotation.BullWorker;
import io.github.taskforcesh.bullmq.spring.lifecycle.SmartLifecycleRegistry;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@SpringBootTest(
    classes = {SpringBootTestApplication.class, BullMQMetricsIntegrationTest.MetricsConfig.class},
    properties = {
      "bullmq.prefix=metrics",
      "bullmq.events.blocking-timeout=300",
      "bullmq.worker.lock-renewal-interval=0",
      "bullmq.worker.concurrency=3",
      "bullmq.queues.metrics.default-job-options.attempts=1"
    })
class BullMQMetricsIntegrationTest extends SpringTestSupport {

  @Autowired private MeterRegistry registry;
  @Autowired private BullMQMetricsBinder binder;
  @Autowired private SmartLifecycleRegistry lifecycle;

  @Autowired
  @Qualifier("bullMQQueues")
  private Map<String, Queue> queues;

  @Test
  void recordsJobCountersTimersAndGaugesWithExpectedNamesAndTags() throws Exception {
    Queue queue = queues.get("metrics");
    String workerId =
        lifecycle.getWorkers().entrySet().stream()
            .filter(entry -> entry.getValue().getQueue().getName().equals("metrics"))
            .map(Map.Entry::getKey)
            .findFirst()
            .orElseThrow();

    Job ok = queue.add("ok", "{}").toCompletableFuture().get(10, TimeUnit.SECONDS);
    assertThat(awaitState(queue, ok.getId(), JobState.COMPLETED)).isTrue();
    Job failed =
        queue
            .add("fail", "{}", JobsOptions.builder().attempts(1).build())
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    assertThat(awaitState(queue, failed.getId(), JobState.FAILED)).isTrue();

    await(() -> completedCount("metrics") >= 1 && failedCount("metrics") >= 1);
    assertThat(completedCount("metrics")).isGreaterThanOrEqualTo(1.0);
    assertThat(failedCount("metrics")).isGreaterThanOrEqualTo(1.0);

    Counter enqueued = registry.find("bullmq.jobs.enqueued").tag("queue", "metrics").counter();
    assertThat(enqueued).isNotNull();
    assertThat(enqueued.count()).isGreaterThanOrEqualTo(2.0);

    Timer timer =
        registry
            .find("bullmq.job.duration")
            .tag("queue", "metrics")
            .tag("worker", workerId)
            .timer();
    assertThat(timer).isNotNull();
    assertThat(timer.count()).isGreaterThanOrEqualTo(2);
    assertThat(timer.totalTime(TimeUnit.NANOSECONDS)).isGreaterThanOrEqualTo(0);

    Gauge paused = registry.find("bullmq.queue.paused").tag("queue", "metrics").gauge();
    assertThat(paused).isNotNull();
    assertThat(paused.value()).isZero();

    await(() -> activeGauge(workerId) == 0.0);
    assertThat(activeGauge(workerId)).isZero();

    Gauge concurrency =
        registry
            .find("bullmq.worker.concurrency")
            .tag("queue", "metrics")
            .tag("worker", workerId)
            .gauge();
    assertThat(concurrency).isNotNull();
    assertThat(concurrency.value()).isEqualTo(3.0);

    Gauge rateLimited =
        registry
            .find("bullmq.rate.limited")
            .tag("queue", "metrics")
            .tag("worker", workerId)
            .gauge();
    assertThat(rateLimited).isNotNull();
    assertThat(rateLimited.value()).isZero();

    binder.bindTo(registry);
  }

  private double completedCount(String queue) {
    Counter counter = registry.find("bullmq.jobs.completed").tag("queue", queue).counter();
    return counter != null ? counter.count() : 0.0;
  }

  private double failedCount(String queue) {
    Counter counter = registry.find("bullmq.jobs.failed").tag("queue", queue).counter();
    return counter != null ? counter.count() : 0.0;
  }

  private double activeGauge(String workerId) {
    Gauge gauge =
        registry.find("bullmq.jobs.active").tag("queue", "metrics").tag("worker", workerId).gauge();
    return gauge != null ? gauge.value() : 0.0;
  }

  private static void await(BooleanSupplier condition) throws Exception {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Condition was not met within the timeout");
  }

  @FunctionalInterface
  private interface BooleanSupplier {
    boolean getAsBoolean();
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
  static class MetricsConfig {

    @Bean
    SimpleMeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }

    @Bean
    MetricsWorker metricsWorker() {
      return new MetricsWorker();
    }
  }

  public static class MetricsWorker {

    private final AtomicInteger processed = new AtomicInteger();

    @BullWorker(queue = "metrics")
    public String process(Job job) {
      processed.incrementAndGet();
      if ("fail".equals(job.getName())) {
        throw new IllegalStateException("metrics-failure");
      }
      return "ok";
    }
  }
}
