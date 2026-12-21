package io.github.taskforcesh.bullmq.opts;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Tests for the options introduced by the M4 worker/events engine. */
class M4OptionsTest {

  @Test
  void workerOptionsDefaultMaximumRateLimitDelayAndKeepBuilderValue() {
    WorkerOptions defaults = WorkerOptions.builder().build();
    assertThat(defaults.maximumRateLimitDelay).isEqualTo(30000);

    WorkerOptions custom =
        WorkerOptions.builder().maximumRateLimitDelay(1234).lockRenewalInterval(50).build();
    assertThat(custom.maximumRateLimitDelay).isEqualTo(1234);
    assertThat(custom.lockRenewalInterval).isEqualTo(50);
  }

  @Test
  void queueEventsOptionsDefaultBlockingTimeoutAndKeepBuilderValue() {
    QueueEventsOptions defaults = QueueEventsOptions.builder().build();
    assertThat(defaults.blockingTimeout).isEqualTo(10000);

    QueueEventsOptions custom = QueueEventsOptions.builder().blockingTimeout(2500).build();
    assertThat(custom.blockingTimeout).isEqualTo(2500);
  }

  @Test
  void explicitConstructorsRetainM4Values() {
    WorkerOptions worker =
        new WorkerOptions(
            "worker", null, 2, null, 1000, 2000, 3, 500, 100, true, true, 50, 999, null, null,
            null);
    assertThat(worker.maximumRateLimitDelay).isEqualTo(999);

    QueueEventsOptions events =
        new QueueEventsOptions("events", null, "1-0", true, 777, null, null);
    assertThat(events.blockingTimeout).isEqualTo(777);
    assertThat(events.lastEventId).isEqualTo("1-0");
  }
}
