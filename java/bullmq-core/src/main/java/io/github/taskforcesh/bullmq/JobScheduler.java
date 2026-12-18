package io.github.taskforcesh.bullmq;

import java.util.List;
import java.util.concurrent.CompletionStage;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.UpsertJobSchedulerOptions;
import io.github.taskforcesh.bullmq.model.MarkerResult;
import io.github.taskforcesh.bullmq.model.SchedulerData;
import io.github.taskforcesh.bullmq.model.SchedulerResult;
import io.github.taskforcesh.bullmq.opts.RepeatOptions;

/**
 * Job Scheduler for managing repeatable/cron jobs. Supports adding, removing, and querying
 * scheduled jobs with various patterns: - Fixed interval (every N milliseconds) - Cron expressions
 * - One-time delayed execution
 */
public final class JobScheduler {

  private final IQueueBackend backend;
  private final String queueName;
  private final String prefix;

  /**
   * Creates a new JobScheduler instance.
   *
   * @param backend Backend implementation
   * @param queueName Queue name for scheduled jobs
   * @param prefix Key prefix (default: "bull")
   */
  public JobScheduler(IQueueBackend backend, String queueName, String prefix) {
    this.backend = backend;
    this.queueName = queueName;
    this.prefix = prefix;
  }

  /** Creates a JobScheduler with default "bull" prefix. */
  public JobScheduler(IQueueBackend backend, String queueName) {
    this(backend, queueName, "bull");
  }

  /** Gets the queue name. */
  public String getQueueName() {
    return queueName;
  }

  // =========================================================================
  // Scheduler Management
  // =========================================================================

  /**
   * Upserts a job scheduler (repeatable job). Creates a new scheduler or updates an existing one
   * with the same ID.
   *
   * @param options Scheduler options
   * @return CompletionStage with scheduler result
   */
  public CompletionStage<SchedulerResult> upsertJobScheduler(UpsertJobSchedulerOptions options) {
    return backend.upsertJobScheduler(options);
  }

  /**
   * Adds a repeatable job with fixed interval.
   *
   * @param name Job name
   * @param data Job data
   * @param intervalMs Interval in milliseconds
   * @param options Additional options
   * @return CompletionStage with scheduler result
   */
  public CompletionStage<SchedulerResult> addRepeatableJob(
      String name, String data, long intervalMs, RepeatOptions options) {
    if (intervalMs <= 0) {
      return java.util.concurrent.CompletableFuture.failedFuture(
          new IllegalArgumentException("intervalMs must be positive"));
    }
    RepeatOptions effective = options != null ? options : RepeatOptions.builder().build();
    var builder = RepeatOptions.builder().every(intervalMs);
    if (effective.getLimit() != null) builder.limit(effective.getLimit());
    if (effective.getTz() != null) builder.tz(effective.getTz());
    if (effective.getStartDate() != null) builder.startDate(effective.getStartDate());
    if (effective.getEndDate() != null) builder.endDate(effective.getEndDate());
    var repeatJson = builder.build().toJson();

    long now = System.currentTimeMillis();
    Long end = effective.getEndDate();
    if (end != null && now > end) {
      return java.util.concurrent.CompletableFuture.failedFuture(
          new IllegalArgumentException("endDate is in the past"));
    }
    long base =
        effective.getStartDate() != null && effective.getStartDate() > now
            ? effective.getStartDate()
            : now;
    long nextMillis = (base / intervalMs) * intervalMs + intervalMs;

    var schedulerOpts =
        new UpsertJobSchedulerOptions(
            generateSchedulerId(name, intervalMs, null),
            name,
            data,
            null, // opts - job options, separate from repeat options
            repeatJson,
            nextMillis,
            0,
            getTimezoneOffset(effective.getTz(), nextMillis));

    return backend.upsertJobScheduler(schedulerOpts);
  }

  /**
   * Adds a repeatable job with cron expression.
   *
   * @param name Job name
   * @param data Job data
   * @param cron Cron expression (e.g., "0 0 * * *" for daily at midnight)
   * @param options Additional options
   * @return CompletionStage with scheduler result
   */
  public CompletionStage<SchedulerResult> addCronJob(
      String name, String data, String cron, RepeatOptions options) {
    RepeatOptions effective = options != null ? options : RepeatOptions.builder().build();
    var builder = RepeatOptions.builder().cron(cron);
    if (effective.getTz() != null) builder.tz(effective.getTz());
    if (effective.getLimit() != null) builder.limit(effective.getLimit());
    if (effective.getStartDate() != null) builder.startDate(effective.getStartDate());
    if (effective.getEndDate() != null) builder.endDate(effective.getEndDate());
    var repeatJson = builder.build().toJson();

    long now = System.currentTimeMillis();
    Long end = effective.getEndDate();
    if (end != null && now > end) {
      return java.util.concurrent.CompletableFuture.failedFuture(
          new IllegalArgumentException("endDate is in the past"));
    }
    long from =
        effective.getStartDate() != null && effective.getStartDate() > now
            ? effective.getStartDate()
            : now;
    long nextMillis = nextCronMillis(cron, effective.getTz(), from, end);
    if (effective.getLimit() != null && effective.getLimit() <= 0) {
      return java.util.concurrent.CompletableFuture.failedFuture(
          new IllegalArgumentException("limit must be positive"));
    }

    var schedulerOpts =
        new UpsertJobSchedulerOptions(
            generateSchedulerId(name, 0, cron),
            name,
            data,
            null, // opts - job options, separate from repeat options
            repeatJson,
            nextMillis,
            0,
            getTimezoneOffset(effective.getTz(), nextMillis));

    return backend.upsertJobScheduler(schedulerOpts);
  }

  /**
   * Adds a one-time delayed job (not repeatable).
   *
   * @param name Job name
   * @param data Job data
   * @param delayMs Delay in milliseconds before execution
   * @param options Additional options
   * @return CompletionStage with scheduler result
   */
  public CompletionStage<SchedulerResult> addDelayedJob(
      String name, String data, long delayMs, RepeatOptions options) {
    RepeatOptions effective = options != null ? options : RepeatOptions.builder().build();
    var repeatJson = RepeatOptions.builder().every(delayMs).limit(1).build().toJson();

    long now = System.currentTimeMillis();
    long nextMillis = now + Math.max(0, delayMs);
    var schedulerOpts =
        new UpsertJobSchedulerOptions(
            generateSchedulerId(name, delayMs, null),
            name,
            data,
            null, // opts - job options, separate from repeat options
            repeatJson,
            nextMillis,
            0,
            getTimezoneOffset(effective.getTz(), nextMillis));

    return backend.upsertJobScheduler(schedulerOpts);
  }

  /**
   * Removes a job scheduler by ID.
   *
   * @param schedulerId Scheduler ID
   * @return CompletionStage with success status
   */
  public CompletionStage<Boolean> removeJobScheduler(String schedulerId) {
    return backend.removeJobScheduler(schedulerId);
  }

  /**
   * Gets a job scheduler by ID.
   *
   * @param schedulerId Scheduler ID
   * @return CompletionStage with scheduler data
   */
  public CompletionStage<SchedulerData> getJobScheduler(String schedulerId) {
    return backend.getJobScheduler(schedulerId);
  }

  /**
   * Gets all job schedulers with pagination.
   *
   * @param start Start index
   * @param end End index
   * @return CompletionStage with list of scheduler data
   */
  public CompletionStage<List<SchedulerData>> getJobSchedulers(int start, int end) {
    return backend.getJobSchedulers(start, end);
  }

  /**
   * Gets total schedulers count.
   *
   * @return CompletionStage with count
   */
  public CompletionStage<Long> getSchedulersCount() {
    return backend.getSchedulersCount();
  }

  /**
   * Gets next delayed job timestamps (for scheduler processing).
   *
   * @return CompletionStage with list of marker results
   */
  public CompletionStage<List<MarkerResult>> getNextDelayedJobTimestamp() {
    return backend.getNextDelayedJobTimestamp();
  }

  // =========================================================================
  // Convenience Factory Methods
  // =========================================================================

  /**
   * Creates a repeatable job options builder with common defaults.
   *
   * @return RepeatOptions builder
   */
  public static RepeatOptions.Builder repeatOptions() {
    return RepeatOptions.builder();
  }

  // =========================================================================
  // Helper Methods
  // =========================================================================

  private static String generateSchedulerId(String name, long intervalMs, String cron) {
    var sb = new StringBuilder(name);
    sb.append(":").append(intervalMs > 0 ? "every:" + intervalMs : "cron:" + cron);
    return sb.toString().replaceAll("[^a-zA-Z0-9_:.-]", "_");
  }

  /**
   * Computes the next occurrence for a standard 5-field cron expression in the configured timezone,
   * honoring the optional end bound. Supports *, lists, ranges and steps.
   */
  static long nextCronMillis(String expression, String tz, long fromMillis) {
    return nextCronMillis(expression, tz, fromMillis, null);
  }

  static long nextCronMillis(String expression, String tz, long fromMillis, Long endExclusive) {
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
    java.time.ZoneId zone =
        tz == null || tz.isBlank() ? java.time.ZoneOffset.UTC : java.time.ZoneId.of(tz);
    java.time.ZonedDateTime cursor =
        java.time.ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(fromMillis), zone);
    if (hasSeconds) {
      cursor = cursor.plusSeconds(1).withNano(0);
    } else {
      cursor = cursor.plusMinutes(1).withSecond(0).withNano(0);
    }

    java.util.BitSet seconds =
        hasSeconds ? parseCronField(fields[0], 0, 59) : java.util.BitSet.valueOf(new long[] {1L});
    int stepSeconds = hasSeconds ? 1 : 60;
    java.util.BitSet minutes = parseCronField(fields[offset], 0, 59);
    java.util.BitSet hours = parseCronField(fields[offset + 1], 0, 23);
    java.util.BitSet days = parseCronField(fields[offset + 2], 1, 31);
    java.util.BitSet months = parseCronField(fields[offset + 3], 1, 12);
    java.util.BitSet weekdays = parseCronField(fields[offset + 4], 0, 7);
    boolean dayRestricted = !fields[offset + 2].equals("*");
    boolean weekdayRestricted = !fields[offset + 4].equals("*");
    long maxMillis =
        endExclusive != null
            ? endExclusive
            : cursor.toInstant().toEpochMilli() + 60_000L * 60 * 24 * 366 * 8;
    if (hasSeconds) {
      cursor = cursor.withNano(0);
    }
    for (int i = 0; i < 60 * 24 * 366 * 8; i++) {
      long candidate = cursor.toInstant().toEpochMilli();
      if (candidate > maxMillis) {
        throw new IllegalArgumentException("No cron occurrence before endDate: " + expression);
      }
      int dow = cursor.getDayOfWeek().getValue() % 7; // Sunday=0
      boolean dayMatch = days.get(cursor.getDayOfMonth());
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
      if (dateMatches
          && months.get(cursor.getMonthValue())
          && hours.get(cursor.getHour())
          && minutes.get(cursor.getMinute())
          && seconds.get(cursor.getSecond())) {
        if (candidate < fromMillis) {
          cursor = cursor.plusSeconds(stepSeconds);
          continue;
        }
        return candidate;
      }
      cursor = cursor.plusSeconds(stepSeconds);
    }
    throw new IllegalArgumentException("No cron occurrence found for expression: " + expression);
  }

  private static java.util.BitSet parseCronField(String field, int min, int max) {
    java.util.BitSet values = new java.util.BitSet(max + 1);
    for (String part : field.split(",")) {
      String base = part;
      int step = 1;
      int slash = part.indexOf('/');
      if (slash >= 0) {
        base = part.substring(0, slash);
        step = Integer.parseInt(part.substring(slash + 1));
        if (step <= 0) throw new IllegalArgumentException("Invalid cron step: " + part);
      }
      int from;
      int to;
      if (base.equals("*") || base.equals("?")) {
        from = min;
        to = max;
      } else if (base.contains("-")) {
        String[] bounds = base.split("-", 2);
        from = Integer.parseInt(bounds[0]);
        to = Integer.parseInt(bounds[1]);
      } else {
        from = Integer.parseInt(base);
        to = part.contains("/") ? max : from;
      }
      if (from < min || to > max || from > to) {
        throw new IllegalArgumentException("Invalid cron field: " + field);
      }
      for (int v = from; v <= to; v += step) values.set(v);
    }
    return values;
  }

  private static int getTimezoneOffset(String tz, long atMillis) {
    if (tz == null || tz.isEmpty()) {
      return 0;
    }
    try {
      return java.time.ZoneId.of(tz)
          .getRules()
          .getOffset(java.time.Instant.ofEpochMilli(atMillis))
          .getTotalSeconds();
    } catch (Exception e) {
      return 0;
    }
  }
}
