package io.github.taskforcesh.bullmq.opts;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link RepeatOptions} serialization and fluent builder. */
class RepeatOptionsTest {

  @Test
  void jsonRoundTripPreservesAllFields() {
    var opts =
        RepeatOptions.builder()
            .cron("*/5 * * * *")
            .tz("Europe/Berlin")
            .limit(10)
            .startDate(1700000000000L)
            .endDate(1800000000000L)
            .immediately(true)
            .offset(250L)
            .build();

    String json = opts.toJson();
    assertThat(json).contains("\"immediately\":true").contains("\"offset\":250");

    var restored = RepeatOptions.fromJson(json);
    assertThat(restored.getCron()).isEqualTo("*/5 * * * *");
    assertThat(restored.getEvery()).isNull();
    assertThat(restored.getTz()).isEqualTo("Europe/Berlin");
    assertThat(restored.getLimit()).isEqualTo(10);
    assertThat(restored.getStartDate()).isEqualTo(1700000000000L);
    assertThat(restored.getEndDate()).isEqualTo(1800000000000L);
    assertThat(restored.getImmediately()).isTrue();
    assertThat(restored.getOffset()).isEqualTo(250L);
  }

  @Test
  void jsonRoundTripPreservesEveryAndOmittedOptionalFields() {
    var opts = RepeatOptions.every(5000);
    String json = opts.toJson();
    assertThat(json).doesNotContain("immediately").doesNotContain("offset");

    var restored = RepeatOptions.fromJson(json);
    assertThat(restored.getEvery()).isEqualTo(5000L);
    assertThat(restored.getCron()).isNull();
    assertThat(restored.getImmediately()).isNull();
    assertThat(restored.getOffset()).isNull();
  }

  @Test
  void fromJsonReadsImmediatelyFalseAndOffset() {
    var opts = RepeatOptions.fromJson("{\"every\":1000,\"immediately\":false,\"offset\":50}");
    assertThat(opts.getEvery()).isEqualTo(1000L);
    assertThat(opts.getImmediately()).isFalse();
    assertThat(opts.getOffset()).isEqualTo(50L);
  }
}
