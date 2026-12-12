package io.github.taskforcesh.bullmq;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.MoveToFinishedOptions;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.model.MoveToFinishedResult;

import java.util.concurrent.CompletionStage;

/**
 * High-level job representation.
 * Provides a fluent API for job operations.
 */
public final class Job {

    private final IQueueBackend backend;
    private final String jobId;
    private final String queueName;
    private JobData data;

    Job(IQueueBackend backend, String jobId, String queueName, JobData data) {
        this.backend = backend;
        this.jobId = jobId;
        this.queueName = queueName;
        this.data = data;
    }

    /**
     * Gets the job ID.
     */
    public String getId() {
        return jobId;
    }

    /**
     * Gets the queue name this job belongs to.
     */
    public String getQueueName() {
        return queueName;
    }

    /**
     * Gets the job data (name, payload, options, etc.).
     */
    public JobData getData() {
        return data;
    }

    /**
     * Gets the job name.
     */
    public String getName() {
        return data != null ? data.name : null;
    }

    /**
     * Gets the job payload data.
     */
    public String getDataString() {
        return data != null ? data.data : null;
    }

    /**
     * Gets the current job state.
     */
    public CompletionStage<JobState> getState() {
        return backend.getState(jobId);
    }

    /**
     * Updates the job data.
     * @param newData New job data as JSON string
     */
    public CompletionStage<Boolean> updateData(String newData) {
        return backend.updateJobData(jobId, newData);
    }

    /**
     * Updates the job progress.
     * @param progress Progress value (number, object, or string)
     */
    public CompletionStage<Boolean> updateProgress(Object progress) {
        return backend.updateJobProgress(jobId, progress);
    }

    /**
     * Changes the job priority.
     * @param priority New priority (lower = higher priority)
     */
    public CompletionStage<Boolean> changePriority(int priority) {
        return backend.changeJobPriority(jobId, priority);
    }

    /**
     * Promotes a delayed job to the wait list.
     */
    public CompletionStage<Boolean> promote() {
        return backend.promoteJob(jobId);
    }

    /**
     * Retries a failed job.
     * @param maxJobs Maximum jobs to process in the retry batch
     */
    public CompletionStage<Boolean> retry(int maxJobs) {
        return backend.retryJob(jobId, queueName, maxJobs);
    }

    /**
     * Moves job to finished state (completed or failed).
     * @param options Finish options
     */
    public CompletionStage<MoveToFinishedResult> finish(MoveToFinishedOptions options) {
        return backend.moveToFinished(options);
    }

    /**
     * Marks job as completed successfully.
     * @param returnValue Optional return value
     */
    public CompletionStage<MoveToFinishedResult> complete(String returnValue) {
        boolean keepLogs = false;
        var options = new MoveToFinishedOptions(
            jobId,
            true,
            returnValue,
            null,
            null,
            false,
            false,
            keepLogs,
            null,
            null,
            false,
            false,
            false,
            false
        );
        return backend.moveToFinished(options);
    }

    /**
     * Marks job as failed.
     * @param failedReason Failure reason
     * @param stackTrace Optional stack trace
     */
    public CompletionStage<MoveToFinishedResult> fail(String failedReason, String stackTrace) {
        boolean keepLogs = false;
        var options = new MoveToFinishedOptions(
            jobId,
            false,
            null,
            failedReason,
            stackTrace,
            false,
            false,
            keepLogs,
            null,
            null,
            false,
            false,
            false,
            false
        );
        return backend.moveToFinished(options);
    }

    /**
     * Removes this job.
     * @param removeChildren Whether to remove child jobs (for flows)
     */
    public CompletionStage<Boolean> remove(boolean removeChildren) {
        return backend.removeJob(jobId, removeChildren);
    }

    /**
     * Adds a log entry to this job.
     * @param log Log message
     */
    public CompletionStage<Void> addLog(String log) {
        return backend.addLog(jobId, log);
    }

    /**
     * Gets logs for this job.
     * @param start Start index (0 = first, negative = from end)
     * @param end End index (-1 = last)
     */
    public CompletionStage<java.util.List<String>> getLogs(int start, int end) {
        return backend.getLogs(jobId, start, end);
    }

    /**
     * Saves stack trace for this job.
     * @param stackTrace Stack trace string
     */
    public CompletionStage<Void> saveStacktrace(String stackTrace) {
        return backend.saveStacktrace(jobId, stackTrace);
    }

    /**
     * Gets dependency counts (pending/finished dependencies).
     */
    public CompletionStage<io.github.taskforcesh.bullmq.backend.DependencyCounts> getDependencyCounts() {
        return backend.getDependencyCounts(jobId);
    }

    /**
     * Reprocesses this job (creates a new job with same data).
     * @param newJobId Optional new job ID (auto-generated if not provided)
     */
    public CompletionStage<String> reprocess(String newJobId) {
        var options = new io.github.taskforcesh.bullmq.backend.ReprocessJobOptions(jobId, queueName, newJobId);
        return backend.reprocessJob(options);
    }

    /**
     * Extends the lock for this job (worker use).
     * @param token Lock token
     * @param lockDuration Lock duration in milliseconds
     */
    public CompletionStage<Boolean> extendLock(long token, long lockDuration) {
        return backend.extendLock(jobId, token, lockDuration);
    }

    /**
     * Releases the lock for this job (worker use).
     * @param token Lock token
     */
    public CompletionStage<Boolean> releaseLock(long token) {
        return backend.releaseLock(jobId, token);
    }

    @Override
    public String toString() {
        return "Job{id='" + jobId + "', queue='" + queueName + "', name='" + getName() + "'}";
    }
}