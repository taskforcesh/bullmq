package io.github.taskforcesh.bullmq;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.*;
import io.github.taskforcesh.bullmq.model.*;
import io.github.taskforcesh.bullmq.opts.*;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * Job Scheduler for managing repeatable/cron jobs.
 * Supports adding, removing, and querying scheduled jobs with various patterns:
 * - Fixed interval (every N milliseconds)
 * - Cron expressions
 * - One-time delayed execution
 */
public final class JobScheduler {

    private final IQueueBackend backend;
    private final String queueName;
    private final String prefix;

    /**
     * Creates a new JobScheduler instance.
     * @param backend Backend implementation
     * @param queueName Queue name for scheduled jobs
     * @param prefix Key prefix (default: "bull")
     */
    public JobScheduler(IQueueBackend backend, String queueName, String prefix) {
        this.backend = backend;
        this.queueName = queueName;
        this.prefix = prefix;
    }

    /**
     * Creates a JobScheduler with default "bull" prefix.
     */
    public JobScheduler(IQueueBackend backend, String queueName) {
        this(backend, queueName, "bull");
    }

    /**
     * Gets the queue name.
     */
    public String getQueueName() {
        return queueName;
    }

    // =========================================================================
    // Scheduler Management
    // =========================================================================

    /**
     * Upserts a job scheduler (repeatable job).
     * Creates a new scheduler or updates an existing one with the same ID.
     * @param options Scheduler options
     * @return CompletionStage with scheduler result
     */
    public CompletionStage<SchedulerResult> upsertJobScheduler(UpsertJobSchedulerOptions options) {
        return backend.upsertJobScheduler(options);
    }

    /**
     * Adds a repeatable job with fixed interval.
     * @param name Job name
     * @param data Job data
     * @param intervalMs Interval in milliseconds
     * @param options Additional options
     * @return CompletionStage with scheduler result
     */
    public CompletionStage<SchedulerResult> addRepeatableJob(
            String name,
            String data,
            long intervalMs,
            RepeatOptions options) {

        var repeatJson = RepeatOptions.builder()
            .every(intervalMs)
            .limit(options.getLimit())
            .tz(options.getTz())
            .startDate(options.getStartDate())
            .endDate(options.getEndDate())
            .build()
            .toJson();

        var schedulerOpts = new UpsertJobSchedulerOptions(
            generateSchedulerId(name, intervalMs, null),
            name,
            data,
            null, // opts - job options, separate from repeat options
            repeatJson,
            System.currentTimeMillis() + intervalMs,
            0,
            getTimezoneOffset(options.getTz())
        );

        return backend.upsertJobScheduler(schedulerOpts);
    }

    /**
     * Adds a repeatable job with cron expression.
     * @param name Job name
     * @param data Job data
     * @param cron Cron expression (e.g., "0 0 * * *" for daily at midnight)
     * @param options Additional options
     * @return CompletionStage with scheduler result
     */
    public CompletionStage<SchedulerResult> addCronJob(
            String name,
            String data,
            String cron,
            RepeatOptions options) {

        var repeatJson = RepeatOptions.builder()
            .cron(cron)
            .tz(options.getTz())
            .limit(options.getLimit())
            .startDate(options.getStartDate())
            .endDate(options.getEndDate())
            .build()
            .toJson();

        var schedulerOpts = new UpsertJobSchedulerOptions(
            generateSchedulerId(name, 0, cron),
            name,
            data,
            null, // opts - job options, separate from repeat options
            repeatJson,
            System.currentTimeMillis() + 60000, // Next minute
            0,
            getTimezoneOffset(options.getTz())
        );

        return backend.upsertJobScheduler(schedulerOpts);
    }

    /**
     * Adds a one-time delayed job (not repeatable).
     * @param name Job name
     * @param data Job data
     * @param delayMs Delay in milliseconds before execution
     * @param options Additional options
     * @return CompletionStage with scheduler result
     */
    public CompletionStage<SchedulerResult> addDelayedJob(
            String name,
            String data,
            long delayMs,
            RepeatOptions options) {

        var repeatJson = RepeatOptions.builder()
            .every(delayMs)
            .limit(1)
            .build()
            .toJson();

        var schedulerOpts = new UpsertJobSchedulerOptions(
            generateSchedulerId(name, delayMs, null),
            name,
            data,
            null, // opts - job options, separate from repeat options
            repeatJson,
            System.currentTimeMillis() + delayMs,
            0,
            getTimezoneOffset(options.getTz())
        );

        return backend.upsertJobScheduler(schedulerOpts);
    }

    /**
     * Removes a job scheduler by ID.
     * @param schedulerId Scheduler ID
     * @return CompletionStage with success status
     */
    public CompletionStage<Boolean> removeJobScheduler(String schedulerId) {
        return backend.removeJobScheduler(schedulerId);
    }

    /**
     * Gets a job scheduler by ID.
     * @param schedulerId Scheduler ID
     * @return CompletionStage with scheduler data
     */
    public CompletionStage<SchedulerData> getJobScheduler(String schedulerId) {
        return backend.getJobScheduler(schedulerId);
    }

    /**
     * Gets all job schedulers with pagination.
     * @param start Start index
     * @param end End index
     * @return CompletionStage with list of scheduler data
     */
    public CompletionStage<List<SchedulerData>> getJobSchedulers(int start, int end) {
        return backend.getJobSchedulers(start, end);
    }

    /**
     * Gets total schedulers count.
     * @return CompletionStage with count
     */
    public CompletionStage<Long> getSchedulersCount() {
        return backend.getSchedulersCount();
    }

    /**
     * Gets next delayed job timestamps (for scheduler processing).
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

    private static int getTimezoneOffset(String tz) {
        if (tz == null || tz.isEmpty()) {
            return 0;
        }
        try {
            return java.time.ZoneId.of(tz)
                .getRules()
                .getOffset(java.time.Instant.now())
                .getTotalSeconds();
        } catch (Exception e) {
            return 0;
        }
    }
}