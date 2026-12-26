package io.github.taskforcesh.bullmq.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.Queue;
import io.github.taskforcesh.bullmq.spring.metrics.BullMQMetricsAutoConfiguration.BullMQMetricsBinder;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class BullMQMetricsBinderTest {

  @Test
  void bindsQueueGaugesIdempotentlyAndHandlesPausedAndErrors() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BullMQMetricsBinder binder = new BullMQMetricsBinder(registry);
    binder.bindTo(registry);

    Queue paused = mock(Queue.class);
    when(paused.isPaused()).thenReturn(CompletableFuture.completedFuture(true));
    binder.bindQueue("paused", paused);
    binder.bindQueue("paused", paused);

    Gauge pausedGauge = registry.find("bullmq.queue.paused").tag("queue", "paused").gauge();
    assertThat(pausedGauge).isNotNull();
    assertThat(pausedGauge.value()).isEqualTo(1.0);
    assertThat(registry.find("bullmq.queue.paused").tag("queue", "paused").gauges()).hasSize(1);

    Queue failing = mock(Queue.class);
    when(failing.isPaused())
        .thenReturn(CompletableFuture.failedFuture(new RuntimeException("boom")));
    binder.bindQueue("failing", failing);
    Gauge failingGauge = registry.find("bullmq.queue.paused").tag("queue", "failing").gauge();
    assertThat(failingGauge).isNotNull();
    assertThat(failingGauge.value()).isZero();

    Queue active = mock(Queue.class);
    when(active.isPaused()).thenReturn(CompletableFuture.completedFuture(false));
    binder.bindQueue("active", active);
    assertThat(registry.find("bullmq.queue.paused").tag("queue", "active").gauge().value())
        .isZero();
  }

  @Test
  void recordsCountersAndDuration() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    BullMQMetricsBinder binder = new BullMQMetricsBinder(registry);

    binder.recordEnqueued("q");
    binder.recordCompleted("q");
    binder.recordFailed("q");
    binder.recordDuration("q", "w", 5_000_000L);
    binder.recordDuration("q", "w", -1L);

    assertThat(registry.find("bullmq.jobs.enqueued").tag("queue", "q").counter().count())
        .isEqualTo(1.0);
    assertThat(registry.find("bullmq.jobs.completed").tag("queue", "q").counter().count())
        .isEqualTo(1.0);
    assertThat(registry.find("bullmq.jobs.failed").tag("queue", "q").counter().count())
        .isEqualTo(1.0);
    assertThat(
            registry
                .find("bullmq.job.duration")
                .tag("queue", "q")
                .tag("worker", "w")
                .timer()
                .count())
        .isEqualTo(2);
  }
}
