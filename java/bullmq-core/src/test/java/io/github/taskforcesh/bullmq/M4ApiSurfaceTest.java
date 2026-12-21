package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.exception.DelayedException;
import io.github.taskforcesh.bullmq.exception.RateLimitException;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;

/** Covers the public API surface introduced by M4 (exceptions, options and convenience methods). */
class M4ApiSurfaceTest {

  @Test
  void controlFlowExceptionsExposeDefaultAndCustomMessages() {
    assertThat(new DelayedException()).hasMessage(DelayedException.DEFAULT_MESSAGE);
    assertThat(new DelayedException("custom-delayed")).hasMessage("custom-delayed");
    assertThat(new RateLimitException()).hasMessage(RateLimitException.DEFAULT_MESSAGE);
    assertThat(new RateLimitException("custom-rate")).hasMessage("custom-rate");
  }

  @Test
  void queueEventsOptionsExposeAllConstructorsAndBuilderValues() {
    QueueEventsOptions legacy = new QueueEventsOptions("legacy", null, "1-0", false, null, null);
    assertThat(legacy.blockingTimeout).isEqualTo(10000);
    assertThat(legacy.lastEventId).isEqualTo("1-0");
    assertThat(legacy.autorun).isFalse();

    QueueEventsOptions metrics =
        new QueueEventsOptions(
            "metrics",
            null,
            "2-0",
            true,
            1234,
            new QueueEventsOptions.QueueEventsMetricsOptions(true),
            new QueueEventsOptions.TelemetryOptions(true, "meta"));
    assertThat(metrics.blockingTimeout).isEqualTo(1234);
    assertThat(metrics.metrics.enabled).isTrue();
    assertThat(metrics.telemetry.enabled).isTrue();
    assertThat(metrics.telemetry.metadata).isEqualTo("meta");

    QueueEventsOptions built =
        QueueEventsOptions.builder()
            .name("built")
            .lastEventId("3-0")
            .autorun(false)
            .blockingTimeout(99)
            .metrics(new QueueEventsOptions.QueueEventsMetricsOptions(false))
            .telemetry(new QueueEventsOptions.TelemetryOptions(false, null))
            .build();
    assertThat(built.name).isEqualTo("built");
    assertThat(built.lastEventId).isEqualTo("3-0");
    assertThat(built.blockingTimeout).isEqualTo(99);
    assertThat(built.metrics.enabled).isFalse();
    assertThat(built.telemetry.enabled).isFalse();
  }
}
