package io.github.taskforcesh.bullmq;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.MoveToDelayedOptions;
import io.github.taskforcesh.bullmq.backend.MoveToFinishedOptions;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.model.MoveToFinishedResult;

/** High-level job representation. Provides a fluent API for job operations. */
public final class Job {

  private static final ObjectMapper JSON = new ObjectMapper();

  private final IQueueBackend backend;
  private final String jobId;
  private final String queueName;
  private final String workerName;
  private final long lockDuration;
  private final Object limiter;
  private JobData data;

  Job(IQueueBackend backend, String jobId, String queueName, JobData data) {
    this(backend, jobId, queueName, data, "bull", 30000L, null);
  }

  Job(
      IQueueBackend backend,
      String jobId,
      String queueName,
      JobData data,
      String workerName,
      long lockDuration,
      Object limiter) {
    this.backend = backend;
    this.jobId = jobId;
    this.queueName = queueName;
    this.data = data;
    this.workerName = workerName != null ? workerName : "bull";
    this.lockDuration = lockDuration > 0 ? lockDuration : 30000L;
    this.limiter = limiter;
  }

  /** Gets the job ID. */
  public String getId() {
    return jobId;
  }

  /** Gets the queue name this job belongs to. */
  public String getQueueName() {
    return queueName;
  }

  /** Gets the job data (name, payload, options, etc.). */
  public JobData getData() {
    return data;
  }

  /** Gets the job name. */
  public String getName() {
    return data != null ? data.name : null;
  }

  /** Gets the job payload data. */
  public String getDataString() {
    return data != null ? data.data : null;
  }

  /** Gets the current job state. */
  public CompletionStage<JobState> getState() {
    return backend.getState(jobId);
  }

  /**
   * Updates the job data.
   *
   * @param newData New job data as JSON string
   */
  public CompletionStage<Boolean> updateData(String newData) {
    return backend.updateJobData(jobId, newData);
  }

  /**
   * Updates the job progress.
   *
   * @param progress Progress value (number, object, or string)
   */
  public CompletionStage<Boolean> updateProgress(Object progress) {
    return backend.updateJobProgress(jobId, progress);
  }

  /**
   * Changes the job priority.
   *
   * @param priority New priority (lower = higher priority)
   */
  public CompletionStage<Boolean> changePriority(int priority) {
    return backend.changeJobPriority(jobId, priority);
  }

  /** Promotes a delayed job to the wait list. */
  public CompletionStage<Boolean> promote() {
    return backend.promoteJob(jobId);
  }

  /**
   * Retries a failed job.
   *
   * @param maxJobs Maximum jobs to process in the retry batch
   */
  public CompletionStage<Boolean> retry(int maxJobs) {
    return backend.retryJob(jobId, queueName, maxJobs);
  }

  /**
   * Moves job to finished state (completed or failed).
   *
   * @param options Finish options
   */
  public CompletionStage<MoveToFinishedResult> finish(MoveToFinishedOptions options) {
    return backend.moveToFinished(options);
  }

  /** Marks job as completed successfully without fetching the next job. */
  public CompletionStage<MoveToFinishedResult> complete(String returnValue) {
    return complete(returnValue, "0");
  }

  /** Marks job as completed successfully using the owning lock token. */
  public CompletionStage<MoveToFinishedResult> complete(String returnValue, String token) {
    return complete(returnValue, token, false);
  }

  /** Marks job as completed successfully, optionally fetching the next job in the same slot. */
  public CompletionStage<MoveToFinishedResult> complete(
      String returnValue, String token, boolean fetchNext) {
    return complete(returnValue, token, fetchNext, null, 0, null);
  }

  /** Marks job as completed successfully with all finish options. */
  public CompletionStage<MoveToFinishedResult> complete(
      String returnValue,
      String token,
      boolean fetchNext,
      Object removeOnComplete,
      int keepLogs,
      Map<String, Object> fieldsToUpdate) {
    return backend.moveToFinished(
        finishOptions(
            true,
            returnValue,
            null,
            null,
            token,
            fetchNext,
            removeOnComplete,
            null,
            keepLogs,
            fieldsToUpdate));
  }

  /** Marks job as failed without an owning token (manual operation). */
  public CompletionStage<MoveToFinishedResult> fail(String failedReason, String stackTrace) {
    return fail(failedReason, stackTrace, "0");
  }

  /** Marks job as failed using the owning lock token. */
  public CompletionStage<MoveToFinishedResult> fail(
      String failedReason, String stackTrace, String token) {
    return fail(failedReason, stackTrace, token, false);
  }

  /** Marks job as failed, optionally fetching the next job in the same slot. */
  public CompletionStage<MoveToFinishedResult> fail(
      String failedReason, String stackTrace, String token, boolean fetchNext) {
    return fail(failedReason, stackTrace, token, fetchNext, null, 0, null);
  }

  /** Marks job as failed with all finish options. */
  public CompletionStage<MoveToFinishedResult> fail(
      String failedReason,
      String stackTrace,
      String token,
      boolean fetchNext,
      Object removeOnFail,
      int keepLogs,
      Map<String, Object> fieldsToUpdate) {
    Map<String, Object> fields = new LinkedHashMap<>();
    if (fieldsToUpdate != null) fields.putAll(fieldsToUpdate);
    fields.put("failedReason", failedReason != null ? failedReason : "");
    if (stackTrace != null) fields.put("stacktrace", stackTrace);
    return backend.moveToFinished(
        finishOptions(
            false,
            null,
            failedReason,
            stackTrace,
            token,
            fetchNext,
            null,
            removeOnFail,
            keepLogs,
            fields));
  }

  /**
   * Moves an active job to delayed for a retry, using the owning lock token. This increments {@code
   * atm} in the same atomic script and emits the {@code delayed} event.
   */
  public CompletionStage<MoveToFinishedResult> moveToDelayed(
      String token,
      long delay,
      boolean skipAttempt,
      boolean fetchNext,
      String failedReason,
      String stackTrace) {
    Map<String, Object> fields = new LinkedHashMap<>();
    if (failedReason != null) fields.put("failedReason", failedReason);
    if (stackTrace != null) fields.put("stacktrace", stackTrace);
    return backend.moveToDelayed(
        new MoveToDelayedOptions(
            jobId,
            System.currentTimeMillis() + Math.max(0, delay),
            Math.max(0, delay),
            token,
            skipAttempt,
            fields,
            fetchNext,
            lockDuration,
            workerName,
            limiter));
  }

  /** Returns the configured maximum number of attempts (at least one). */
  public int attempts() {
    return data != null && data.attempts > 0 ? data.attempts : 1;
  }

  /** Returns the number of attempts already made. */
  public int attemptsMade() {
    return data != null ? Math.max(0, data.attemptsMade) : 0;
  }

  /** Reads an option from the persisted job options JSON. */
  public Object option(String name) {
    if (data == null || data.opts == null) return null;
    try {
      var tree = JSON.readTree(data.opts);
      var node = tree.get(name);
      if (node == null || node.isNull()) return null;
      if (node.isBoolean()) return node.booleanValue();
      if (node.isNumber()) return node.numberValue();
      if (node.isTextual()) return node.textValue();
      return JSON.convertValue(node, Map.class);
    } catch (Exception e) {
      return null;
    }
  }

  /** Reads a boolean option, including its compressed short name. */
  private boolean boolOption(String name, String shortName, boolean fallback) {
    Object value = option(name);
    if (value == null) value = option(shortName);
    if (value instanceof Boolean b) return b;
    if (value instanceof String s) return Boolean.parseBoolean(s);
    return fallback;
  }

  private MoveToFinishedOptions finishOptions(
      boolean completed,
      String returnValue,
      String failedReason,
      String stackTrace,
      String token,
      boolean fetchNext,
      Object removeOnComplete,
      Object removeOnFail,
      int keepLogs,
      Map<String, Object> fieldsToUpdate) {
    Object roc = removeOnComplete != null ? removeOnComplete : option("removeOnComplete");
    if (roc == null) roc = option("roc");
    Object rof = removeOnFail != null ? removeOnFail : option("removeOnFail");
    if (rof == null) rof = option("rof");
    int logs = keepLogs > 0 ? keepLogs : optionInt("keepLogs", optionInt("kl", 0));
    return new MoveToFinishedOptions(
        jobId,
        completed,
        returnValue,
        failedReason,
        stackTrace,
        roc,
        rof,
        logs > 0,
        null,
        null,
        boolOption("ignoreDependencyOnFailure", "idof", false),
        boolOption("removeDependencyOnFailure", "rdof", false),
        boolOption("failParentOnFailure", "fpof", false),
        boolOption("continueParentOnFailure", "cpof", false),
        token != null ? token : "0",
        fetchNext,
        attempts(),
        attemptsMade(),
        lockDuration,
        workerName,
        fieldsToUpdate,
        limiter);
  }

  private int optionInt(String name, int fallback) {
    Object value = option(name);
    if (value instanceof Number n) return n.intValue();
    if (value instanceof String s) {
      try {
        return Integer.parseInt(s);
      } catch (NumberFormatException ignored) {
        return fallback;
      }
    }
    return fallback;
  }

  /**
   * Removes this job.
   *
   * @param removeChildren Whether to remove child jobs (for flows)
   */
  public CompletionStage<Boolean> remove(boolean removeChildren) {
    return backend.removeJob(jobId, removeChildren);
  }

  /** Adds a log entry to this job. */
  public CompletionStage<Void> addLog(String log) {
    return backend.addLog(jobId, log);
  }

  /**
   * Gets logs for this job.
   *
   * @param start Start index (0 = first, negative = from end)
   * @param end End index (-1 = last)
   */
  public CompletionStage<List<String>> getLogs(int start, int end) {
    return backend.getLogs(jobId, start, end);
  }

  /** Saves stack trace for this job. */
  public CompletionStage<Void> saveStacktrace(String stackTrace) {
    return backend.saveStacktrace(jobId, stackTrace);
  }

  /** Gets dependency counts (pending/finished dependencies). */
  public CompletionStage<io.github.taskforcesh.bullmq.backend.DependencyCounts>
      getDependencyCounts() {
    return backend.getDependencyCounts(jobId);
  }

  /** Reprocesses this job (creates a new job with same data). */
  public CompletionStage<String> reprocess(String newJobId) {
    var options =
        new io.github.taskforcesh.bullmq.backend.ReprocessJobOptions(jobId, queueName, newJobId);
    return backend.reprocessJob(options);
  }

  /** Extends the lock for this job (worker use). */
  public CompletionStage<Boolean> extendLock(String token, long duration) {
    return backend.extendLock(jobId, token, duration);
  }

  /** Releases the lock for this job (worker use). */
  public CompletionStage<Boolean> releaseLock(String token) {
    return backend.releaseLock(jobId, token);
  }

  @Override
  public String toString() {
    return "Job{id='" + jobId + "', queue='" + queueName + "', name='" + getName() + "'}";
  }
}
