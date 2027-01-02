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
    var builder =
        RepeatOptions.builder()
            .every(intervalMs)
            .immediately(effective.getImmediately())
            .offset(effective.getOffset());
    if (effective.getLimit() != null) builder.limit(effective.getLimit());
    if (effective.getTz() != null) builder.tz(effective.getTz());
    if (effective.getStartDate() != null) builder.startDate(effective.getStartDate());
    if (effective.getEndDate() != null) builder.endDate(effective.getEndDate());
    var repeat = builder.build();
    var repeatJson = repeat.toJson();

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
    Long next = RepeatStrategy.getNextMillis(base, repeat);
    if (next == null || (end != null && next > end)) {
      return java.util.concurrent.CompletableFuture.failedFuture(
          new IllegalArgumentException("No repeat occurrence before endDate"));
    }
    long nextMillis = next;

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
    var builder =
        RepeatOptions.builder()
            .cron(cron)
            .immediately(effective.getImmediately())
            .offset(effective.getOffset());
    if (effective.getTz() != null) builder.tz(effective.getTz());
    if (effective.getLimit() != null) builder.limit(effective.getLimit());
    if (effective.getStartDate() != null) builder.startDate(effective.getStartDate());
    if (effective.getEndDate() != null) builder.endDate(effective.getEndDate());
    var repeat = builder.build();
    var repeatJson = repeat.toJson();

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
    Long next = RepeatStrategy.getNextMillis(from, repeat);
    if (next == null || (end != null && next > end)) {
      return java.util.concurrent.CompletableFuture.failedFuture(
          new IllegalArgumentException("No cron occurrence before endDate: " + cron));
    }
    long nextMillis = next;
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
    long effectiveDelay = Math.max(0, delayMs);
    var repeatJson = RepeatOptions.builder().every(effectiveDelay).limit(1).build().toJson();

    long now = System.currentTimeMillis();
    long nextMillis = now + effectiveDelay;
    var schedulerOpts =
        new UpsertJobSchedulerOptions(
            generateSchedulerId(name, effectiveDelay, null),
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
    sb.append(":").append(cron == null || intervalMs > 0 ? "every:" + intervalMs : "cron:" + cron);
    return sb.toString().replaceAll("[^a-zA-Z0-9_:.-]", "_");
  }

  /**
   * Computes the next occurrence for a cron expression in the configured timezone, honoring the
   * optional end bound. Delegates to {@link RepeatStrategy}.
   */
  static long nextCronMillis(String expression, String tz, long fromMillis) {
    return nextCronMillis(expression, tz, fromMillis, null);
  }

  static long nextCronMillis(String expression, String tz, long fromMillis, Long endExclusive) {
    var opts = RepeatOptions.builder().cron(expression).tz(tz).build();
    Long next = RepeatStrategy.getNextMillis(fromMillis, opts);
    if (next == null || (endExclusive != null && next > endExclusive)) {
      throw new IllegalArgumentException("No cron occurrence before endDate: " + expression);
    }
    return next;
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
