package io.github.taskforcesh.bullmq;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.BitSet;
import java.util.Objects;

import io.github.taskforcesh.bullmq.opts.RepeatOptions;

/**
 * Computes the next execution time (ms since epoch) for a set of repeat options, supporting both
 * the fixed-interval ({@code every}) and cron ({@code cron}) strategies. Port of the reference C#
 * {@code RepeatStrategy}.
 */
public final class RepeatStrategy {

  private static final int MAX_SEARCH_DAYS = 366 * 8;

  private RepeatStrategy() {}

  /**
   * Returns the next execution time in epoch milliseconds for the supplied repeat options.
   *
   * @param millis the reference time (ms since epoch)
   * @param opts the repeat options
   * @return the next execution time, or {@code null} when the options do not repeat
   * @throws IllegalArgumentException when the options are contradictory, the interval is not
   *     positive, or the cron expression is invalid
   */
  public static Long getNextMillis(long millis, RepeatOptions opts) {
    Objects.requireNonNull(opts, "opts");

    String cron = opts.getCron();
    Long every = opts.getEvery();
    boolean immediately = opts.getImmediately() != null && opts.getImmediately();

    if (cron != null && every != null) {
      throw new IllegalArgumentException(
          "Both .pattern and .every options are defined for this repeatable job");
    }

    if (every != null) {
      if (every <= 0) {
        throw new IllegalArgumentException(".every must be a positive number of milliseconds");
      }

      return (millis / every) * every + (immediately ? 0 : every);
    }

    if (cron == null) {
      return null;
    }

    if (immediately) {
      return System.currentTimeMillis();
    }

    Long startMs = toMillis(opts.getStartDate());
    long baseMs = startMs != null && startMs > millis ? startMs : millis;

    return nextCronMillis(cron, opts.getTz(), baseMs);
  }

  /**
   * Coerces a date-ish value (epoch milliseconds number or ISO 8601 string) to epoch milliseconds.
   *
   * @param value the value to coerce
   * @return epoch milliseconds, or {@code null} when the value cannot be interpreted
   */
  public static Long toMillis(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Number number) {
      return number.longValue();
    }
    if (value instanceof String raw) {
      String text = raw.trim();
      if (text.isEmpty()) {
        return null;
      }
      try {
        return Long.parseLong(text);
      } catch (NumberFormatException ignored) {
        return parseIsoMillis(text);
      }
    }
    return null;
  }

  private static Long parseIsoMillis(String text) {
    try {
      return OffsetDateTime.parse(text).toInstant().toEpochMilli();
    } catch (DateTimeParseException ignored) {
      // try the remaining ISO-8601 shapes
    }
    try {
      return Instant.parse(text).toEpochMilli();
    } catch (DateTimeParseException ignored) {
      // try the remaining ISO-8601 shapes
    }
    try {
      return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli();
    } catch (DateTimeParseException ignored) {
      // try a date-only value
    }
    try {
      return LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
    } catch (DateTimeParseException ignored) {
      return null;
    }
  }

  private static Long nextCronMillis(String expression, String tz, long baseMillis) {
    CronSpec spec = CronSpec.parse(expression);
    ZoneId zone = resolveZone(tz);
    ZonedDateTime base = ZonedDateTime.ofInstant(Instant.ofEpochMilli(baseMillis), zone);

    LocalDate date = base.toLocalDate();
    for (int day = 0; day <= MAX_SEARCH_DAYS; day++, date = date.plusDays(1)) {
      if (!spec.dateMatches(date)) {
        continue;
      }
      for (int hour = 0; hour <= 23; hour++) {
        if (!spec.hours.get(hour)) {
          continue;
        }
        for (int minute = 0; minute <= 59; minute++) {
          if (!spec.minutes.get(minute)) {
            continue;
          }
          for (int second = 0; second <= 59; second++) {
            if (!spec.seconds.get(second)) {
              continue;
            }
            long candidate =
                date.atTime(hour, minute, second).atZone(zone).toInstant().toEpochMilli();
            if (candidate > baseMillis) {
              return candidate;
            }
          }
        }
      }
    }
    return null;
  }

  private static ZoneId resolveZone(String tz) {
    if (tz == null || tz.isBlank()) {
      return ZoneOffset.UTC;
    }
    try {
      return ZoneId.of(tz);
    } catch (DateTimeException e) {
      throw new IllegalArgumentException("Invalid timezone: " + tz, e);
    }
  }

  /** Parsed cron expression supporting 5 fields, or 6 fields when seconds are included. */
  private static final class CronSpec {

    private final BitSet seconds;
    private final BitSet minutes;
    private final BitSet hours;
    private final BitSet days;
    private final BitSet months;
    private final BitSet weekdays;
    private final boolean dayRestricted;
    private final boolean weekdayRestricted;

    private CronSpec(
        BitSet seconds,
        BitSet minutes,
        BitSet hours,
        BitSet days,
        BitSet months,
        BitSet weekdays,
        boolean dayRestricted,
        boolean weekdayRestricted) {
      this.seconds = seconds;
      this.minutes = minutes;
      this.hours = hours;
      this.days = days;
      this.months = months;
      this.weekdays = weekdays;
      this.dayRestricted = dayRestricted;
      this.weekdayRestricted = weekdayRestricted;
    }

    private static CronSpec parse(String expression) {
      if (expression == null || expression.isBlank()) {
        throw new IllegalArgumentException("cron expression is required");
      }
      String[] fields = expression.trim().split("\\s+");
      if (fields.length < 5 || fields.length > 6) {
        throw new IllegalArgumentException(
            "Only 5-field (or 6-field with seconds) cron expressions are supported: " + expression);
      }
      boolean hasSeconds = fields.length == 6;
      int offset = hasSeconds ? 1 : 0;

      BitSet seconds = hasSeconds ? parseCronField(fields[0], 0, 59) : parseCronField("0", 0, 59);
      BitSet minutes = parseCronField(fields[offset], 0, 59);
      BitSet hours = parseCronField(fields[offset + 1], 0, 23);
      BitSet days = parseCronField(fields[offset + 2], 1, 31);
      BitSet months = parseCronField(fields[offset + 3], 1, 12);
      BitSet weekdays = parseCronField(fields[offset + 4], 0, 7);

      return new CronSpec(
          seconds,
          minutes,
          hours,
          days,
          months,
          weekdays,
          !fields[offset + 2].equals("*"),
          !fields[offset + 4].equals("*"));
    }

    private boolean dateMatches(LocalDate date) {
      int dow = date.getDayOfWeek().getValue() % 7; // Sunday = 0
      boolean dayMatch = days.get(date.getDayOfMonth());
      boolean weekdayMatch = weekdays.get(dow) || (dow == 0 && weekdays.get(7));
      boolean dateMatches;
      if (dayRestricted && weekdayRestricted) {
        dateMatches = dayMatch && weekdayMatch;
      } else if (dayRestricted) {
        dateMatches = dayMatch;
      } else if (weekdayRestricted) {
        dateMatches = weekdayMatch;
      } else {
        dateMatches = true;
      }
      return dateMatches && months.get(date.getMonthValue());
    }

    private static BitSet parseCronField(String field, int min, int max) {
      BitSet values = new BitSet(max + 1);
      for (String part : field.split(",")) {
        String base = part;
        int step = 1;
        int slash = part.indexOf('/');
        if (slash >= 0) {
          base = part.substring(0, slash);
          step = parseNumber(part.substring(slash + 1), field);
          if (step <= 0) {
            throw new IllegalArgumentException("Invalid cron step: " + part);
          }
        }
        int from;
        int to;
        if (base.equals("*") || base.equals("?")) {
          from = min;
          to = max;
        } else if (base.contains("-")) {
          String[] bounds = base.split("-", 2);
          from = parseNumber(bounds[0], field);
          to = parseNumber(bounds[1], field);
        } else {
          from = parseNumber(base, field);
          to = part.contains("/") ? max : from;
        }
        if (from < min || to > max || from > to) {
          throw new IllegalArgumentException("Invalid cron field: " + field);
        }
        for (int value = from; value <= to; value += step) {
          values.set(value);
        }
      }
      return values;
    }

    private static int parseNumber(String value, String field) {
      try {
        return Integer.parseInt(value);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("Invalid cron field: " + field, e);
      }
    }
  }
}
