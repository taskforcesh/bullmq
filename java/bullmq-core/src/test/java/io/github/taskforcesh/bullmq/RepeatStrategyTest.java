package io.github.taskforcesh.bullmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.taskforcesh.bullmq.opts.RepeatOptions;

/** Unit tests for {@link RepeatStrategy}, ported from the reference C# RepeatStrategy. */
class RepeatStrategyTest {

  private static long iso(String text) {
    return Instant.parse(text).toEpochMilli();
  }

  @Test
  void everyComputesNextAlignedBoundary() {
    assertThat(RepeatStrategy.getNextMillis(0, RepeatOptions.every(1000))).isEqualTo(1000L);
    assertThat(RepeatStrategy.getNextMillis(1500, RepeatOptions.every(1000))).isEqualTo(2000L);
    assertThat(RepeatStrategy.getNextMillis(1000, RepeatOptions.every(1000))).isEqualTo(2000L);
  }

  @Test
  void everyWithImmediatelyReturnsCurrentAlignedBoundary() {
    var opts = RepeatOptions.builder().every(1000).immediately(true).build();
    assertThat(RepeatStrategy.getNextMillis(1500, opts)).isEqualTo(1000L);
    assertThat(RepeatStrategy.getNextMillis(1000, opts)).isEqualTo(1000L);
    assertThat(RepeatStrategy.getNextMillis(2000, opts)).isEqualTo(2000L);
  }

  @Test
  void cronAndEveryTogetherThrowsWithExactMessage() {
    var opts = RepeatOptions.builder().cron("* * * * *").every(1000).build();
    assertThatThrownBy(() -> RepeatStrategy.getNextMillis(0, opts))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Both .pattern and .every options are defined for this repeatable job");
  }

  @Test
  void nonPositiveEveryThrowsWithExactMessage() {
    assertThatThrownBy(() -> RepeatStrategy.getNextMillis(0, RepeatOptions.every(0)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(".every must be a positive number of milliseconds");
    assertThatThrownBy(() -> RepeatStrategy.getNextMillis(0, RepeatOptions.every(-100)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(".every must be a positive number of milliseconds");
  }

  @Test
  void noRepeatOptionsReturnsNull() {
    assertThat(RepeatStrategy.getNextMillis(123456L, RepeatOptions.builder().build())).isNull();
  }

  @Test
  void cronNextMinuteInUtcIsStrictlyAfterBase() {
    assertThat(RepeatStrategy.getNextMillis(60_000L, RepeatOptions.cron("* * * * *")))
        .isEqualTo(120_000L);
  }

  @Test
  void cronNextDayAtMidnightInUtc() {
    long base = iso("2024-01-01T00:00:00Z");
    assertThat(RepeatStrategy.getNextMillis(base, RepeatOptions.cron("0 0 * * *")))
        .isEqualTo(iso("2024-01-02T00:00:00Z"));
  }

  @Test
  void cronSpecificTimeInUtc() {
    long base = iso("2024-01-01T01:00:00Z");
    assertThat(RepeatStrategy.getNextMillis(base, RepeatOptions.cron("30 2 * * *")))
        .isEqualTo(iso("2024-01-01T02:30:00Z"));
  }

  @Test
  void sixFieldCronWithSecondsIsStrictlyAfterBase() {
    assertThat(RepeatStrategy.getNextMillis(60_000L, RepeatOptions.cron("* * * * * *")))
        .isEqualTo(61_000L);
    assertThat(RepeatStrategy.getNextMillis(60_000L, RepeatOptions.cron("*/15 * * * * *")))
        .isEqualTo(75_000L);
    assertThat(RepeatStrategy.getNextMillis(60_000L, RepeatOptions.cron("0 * * * * *")))
        .isEqualTo(120_000L);
  }

  @Test
  void cronRespectsTimezoneOffsetWithoutDst() {
    long base = iso("2024-01-01T10:00:00Z");
    var opts = RepeatOptions.builder().cron("0 9 * * *").tz("America/Sao_Paulo").build();
    // 09:00 in Sao Paulo (UTC-3) is 12:00 UTC.
    assertThat(RepeatStrategy.getNextMillis(base, opts)).isEqualTo(iso("2024-01-01T12:00:00Z"));
  }

  @Test
  void cronRespectsTimezoneWithDst() {
    long base = iso("2024-07-01T00:00:00Z");
    var opts = RepeatOptions.builder().cron("0 12 * * *").tz("Europe/Berlin").build();
    // 12:00 in Berlin during CEST (UTC+2) is 10:00 UTC.
    assertThat(RepeatStrategy.getNextMillis(base, opts)).isEqualTo(iso("2024-07-01T10:00:00Z"));
  }

  @Test
  void cronUsesFutureStartDateAsBase() {
    long base = iso("2024-01-01T00:00:00Z");
    var opts =
        RepeatOptions.builder().cron("0 0 * * *").startDate(iso("2024-06-01T00:00:00Z")).build();
    assertThat(RepeatStrategy.getNextMillis(base, opts)).isEqualTo(iso("2024-06-02T00:00:00Z"));
  }

  @Test
  void cronIgnoresStartDateInThePast() {
    long base = iso("2024-03-01T00:00:00Z");
    var opts =
        RepeatOptions.builder().cron("0 0 * * *").startDate(iso("2024-01-01T00:00:00Z")).build();
    assertThat(RepeatStrategy.getNextMillis(base, opts)).isEqualTo(iso("2024-03-02T00:00:00Z"));
  }

  @Test
  void cronWithImmediatelyReturnsNow() {
    long before = System.currentTimeMillis();
    var opts = RepeatOptions.builder().cron("0 0 1 1 *").immediately(true).build();
    Long next = RepeatStrategy.getNextMillis(iso("2020-01-01T00:00:00Z"), opts);
    long after = System.currentTimeMillis();
    assertThat(next).isBetween(before, after);
  }

  @Test
  void cronWithoutOccurrenceReturnsNull() {
    assertThat(
            RepeatStrategy.getNextMillis(
                iso("2024-01-01T00:00:00Z"), RepeatOptions.cron("0 0 31 2 *")))
        .isNull();
  }

  @Test
  void invalidCronExpressionsThrow() {
    assertThatThrownBy(() -> RepeatStrategy.getNextMillis(0, RepeatOptions.cron("61 * * * *")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Invalid cron field");
    assertThatThrownBy(() -> RepeatStrategy.getNextMillis(0, RepeatOptions.cron("* * * *")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Only 5-field");
    assertThatThrownBy(() -> RepeatStrategy.getNextMillis(0, RepeatOptions.cron("*/0 * * * *")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Invalid cron step");
    assertThatThrownBy(() -> RepeatStrategy.getNextMillis(0, RepeatOptions.cron("abc * * * *")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Invalid cron field");
  }

  @Test
  void cronDayAndWeekdayRestrictionsCombineOrIsolate() {
    // Both day-of-month and weekday restricted: cron matches only when both match.
    long base = iso("2024-01-01T00:00:00Z"); // Monday, January 1st
    assertThat(RepeatStrategy.getNextMillis(base, RepeatOptions.cron("0 0 1 * 1")))
        .isEqualTo(iso("2024-04-01T00:00:00Z"));
    // Only weekday restricted.
    assertThat(RepeatStrategy.getNextMillis(base, RepeatOptions.cron("0 0 * * 1")))
        .isEqualTo(iso("2024-01-08T00:00:00Z"));
  }

  @Test
  void cronSupportsRangeAndSingleStepFields() {
    long base = iso("2024-01-01T00:00:00Z");
    assertThat(RepeatStrategy.getNextMillis(base, RepeatOptions.cron("0 0 1-3 * *")))
        .isEqualTo(iso("2024-01-02T00:00:00Z"));
    long justBefore = iso("2024-01-01T00:00:00Z") - 1;
    assertThat(RepeatStrategy.getNextMillis(justBefore, RepeatOptions.cron("0 0 1-3 * *")))
        .isEqualTo(iso("2024-01-01T00:00:00Z"));
    // Single value with slash means from that value up to the maximum field bound.
    assertThat(RepeatStrategy.getNextMillis(base, RepeatOptions.cron("5/15 * * * *")))
        .isEqualTo(iso("2024-01-01T00:05:00Z"));
  }

  @Test
  void invalidTimezoneAndBlankCronAreRejected() {
    assertThatThrownBy(
            () ->
                RepeatStrategy.getNextMillis(
                    0, RepeatOptions.builder().cron("* * * * *").tz("Not/AZone").build()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid timezone: Not/AZone");
    assertThatThrownBy(
            () -> RepeatStrategy.getNextMillis(0, RepeatOptions.builder().cron("   ").build()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("cron expression is required");
  }

  @Test
  void toMillisSupportsInstantAndDateOnlyIsoStrings() {
    assertThat(RepeatStrategy.toMillis("2024-01-01T00:00:00.123Z"))
        .isEqualTo(iso("2024-01-01T00:00:00.123Z"));
    assertThat(RepeatStrategy.toMillis("2024-01-01")).isEqualTo(iso("2024-01-01T00:00:00Z"));
  }

  @Test
  void toMillisCoercesNumbersStringsAndIsoDates() {
    assertThat(RepeatStrategy.toMillis(null)).isNull();
    assertThat(RepeatStrategy.toMillis(123L)).isEqualTo(123L);
    assertThat(RepeatStrategy.toMillis(456)).isEqualTo(456L);
    assertThat(RepeatStrategy.toMillis(789.9d)).isEqualTo(789L);
    assertThat(RepeatStrategy.toMillis("1000")).isEqualTo(1000L);
    assertThat(RepeatStrategy.toMillis("2024-01-01T00:00:00Z"))
        .isEqualTo(iso("2024-01-01T00:00:00Z"));
    assertThat(RepeatStrategy.toMillis("2024-01-01T00:00:00.000+02:00"))
        .isEqualTo(iso("2023-12-31T22:00:00Z"));
    assertThat(RepeatStrategy.toMillis("2024-01-01T00:00:00"))
        .isEqualTo(iso("2024-01-01T00:00:00Z"));
    assertThat(RepeatStrategy.toMillis("not-a-date")).isNull();
    assertThat(RepeatStrategy.toMillis("")).isNull();
    assertThat(RepeatStrategy.toMillis(new Object())).isNull();
  }
}
