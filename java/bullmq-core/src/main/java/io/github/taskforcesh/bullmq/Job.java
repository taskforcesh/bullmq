package io.github.taskforcesh.bullmq;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.MoveToDelayedOptions;
import io.github.taskforcesh.bullmq.backend.MoveToFinishedOptions;
import io.github.taskforcesh.bullmq.backend.ReprocessJobOptions;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.model.MoveToFinishedResult;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;
import io.github.taskforcesh.bullmq.opts.RepeatOptions;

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
  private final JobsOptions opts;
  private final Map<String, Object> parent;
  private final String parentKey;
  private final String deduplicationId;
  private final RepeatOptions repeat;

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
    this.opts = parseOpts(data != null ? data.opts : null);
    this.parent = parseParent(data != null ? data.parent : null);
    this.parentKey =
        data != null && data.parentKey != null
            ? data.parentKey
            : (parent != null && parent.get("queueKey") != null && parent.get("id") != null
                ? parent.get("queueKey") + ":" + parent.get("id")
                : null);
    this.deduplicationId =
        data != null && data.deduplicationId != null
            ? data.deduplicationId
            : (this.opts.deduplication != null ? this.opts.deduplication.id : null);
    this.repeat = parseRepeat(data != null ? data.opts : null);
  }

  // =========================================================================
  // Factories & option validation (M3 / SA3-03)
  // =========================================================================

  /**
   * Validates option combinations rejected by the reference runtimes.
   *
   * @param opts job options
   * @param hasParent whether the job is a child of another job
   * @throws IllegalArgumentException when the options are contradictory
   */
  public static void validateOptions(JobsOptions opts, boolean hasParent) {
    if (opts == null) {
      return;
    }
    var enabled = new ArrayList<String>();
    if (Boolean.TRUE.equals(opts.removeDependencyOnFailure)) {
      enabled.add("removeDependencyOnFailure");
    }
    if (Boolean.TRUE.equals(opts.failParentOnFailure)) {
      enabled.add("failParentOnFailure");
    }
    if (Boolean.TRUE.equals(opts.continueParentOnFailure)) {
      enabled.add("continueParentOnFailure");
    }
    if (Boolean.TRUE.equals(opts.ignoreDependencyOnFailure)) {
      enabled.add("ignoreDependencyOnFailure");
    }
    if (enabled.size() > 1) {
      throw new IllegalArgumentException(
          "The following options cannot be used together: " + String.join(", ", enabled));
    }
    if (opts.jobId != null && opts.jobId.contains(":") && opts.jobId.split(":", -1).length != 3) {
      throw new IllegalArgumentException("Custom Id cannot contain :");
    }
    if (opts.deduplication != null && hasParent) {
      throw new IllegalArgumentException(
          "Deduplication and parent options cannot be used together");
    }
  }

  /** Creates a job, validates its options and adds it to the backend queue. */
  public static CompletionStage<Job> create(
      IQueueBackend backend, String queueName, String name, String data, JobsOptions opts) {
    JobsOptions effective = opts != null ? opts : JobsOptions.builder().build();
    validateOptions(effective, effective.parent != null);
    long timestamp = effective.timestamp != null ? effective.timestamp : System.currentTimeMillis();
    String jsonData = data != null ? data : "{}";
    int attempts = effective.attempts != null ? effective.attempts : 1;
    int priority = effective.priority != null ? effective.priority : 0;
    long delay = effective.delay != null ? effective.delay : 0L;
    var addOptions = toAddJobOptions(queueName, null, name, jsonData, effective);
    return backend
        .addJob(addOptions)
        .thenApply(
            id -> {
              var jobData =
                  JobData.builder()
                      .id(id)
                      .name(name)
                      .data(jsonData)
                      .opts(toOptsJson(effective))
                      .timestamp(timestamp)
                      .priority(priority)
                      .delay(delay)
                      .attempts(attempts)
                      .attemptsMade(0)
                      .attemptsStarted(0)
                      .repeatJobKey(effective.repeatJobKey)
                      .deduplicationId(
                          effective.deduplication != null ? effective.deduplication.id : null)
                      .build();
              return new Job(backend, id, queueName, jobData);
            });
  }

  /** Rehydrates a job from its persisted Redis representation. */
  public static Job fromJson(IQueueBackend backend, String queueName, JobData raw, String jobId) {
    if (raw == null) {
      return null;
    }
    return new Job(backend, jobId != null ? jobId : raw.id, queueName, raw);
  }

  /** Rehydrates a job from its persisted Redis representation. */
  public static Job fromJson(IQueueBackend backend, String queueName, JobData raw) {
    return fromJson(backend, queueName, raw, null);
  }

  /** Fetches a job by id, returning {@code null} when it does not exist. */
  public static CompletionStage<Job> fromId(IQueueBackend backend, String queueName, String jobId) {
    return backend.getJob(jobId).thenApply(raw -> fromJson(backend, queueName, raw, jobId));
  }

  /** Builds an in-memory job instance for a flow node before/while it is inserted. */
  static Job fromFlowOptions(
      IQueueBackend backend,
      String queueName,
      String id,
      String name,
      String data,
      JobsOptions opts,
      Map<String, Object> parent,
      String parentKey) {
    JobsOptions effective = opts != null ? opts : JobsOptions.builder().build();
    String jsonParent = null;
    if (parent != null) {
      try {
        jsonParent = JSON.writeValueAsString(parent);
      } catch (Exception e) {
        jsonParent = null;
      }
    }
    String jsonData = data != null ? data : "{}";
    var jobData =
        JobData.builder()
            .id(id)
            .name(name)
            .data(jsonData)
            .opts(toOptsJson(effective))
            .timestamp(
                effective.timestamp != null ? effective.timestamp : System.currentTimeMillis())
            .priority(effective.priority != null ? effective.priority : 0)
            .delay(effective.delay != null ? effective.delay : 0L)
            .attempts(effective.attempts != null ? effective.attempts : 1)
            .attemptsMade(0)
            .attemptsStarted(0)
            .repeatJobKey(effective.repeatJobKey)
            .deduplicationId(effective.deduplication != null ? effective.deduplication.id : null)
            .parent(jsonParent)
            .parentKey(parentKey)
            .build();
    return new Job(backend, id, queueName, jobData);
  }

  static AddJobOptions toAddJobOptions(
      String queueName, String prefix, String name, String data, JobsOptions opts) {
    JobsOptions o = opts != null ? opts : JobsOptions.builder().build();
    Long ts = o.timestamp != null ? o.timestamp : System.currentTimeMillis();
    ParentOptions parent = null;
    if (o.parent != null) {
      Boolean fpof =
          o.failParentOnFailure != null ? o.failParentOnFailure : o.parent.failParentOnFailure;
      Boolean cpof =
          o.continueParentOnFailure != null
              ? o.continueParentOnFailure
              : o.parent.continueParentOnFailure;
      Boolean idof =
          o.ignoreDependencyOnFailure != null
              ? o.ignoreDependencyOnFailure
              : o.parent.ignoreDependencyOnFailure;
      Boolean rdof =
          o.removeDependencyOnFailure != null
              ? o.removeDependencyOnFailure
              : o.parent.removeDependencyOnFailure;
      parent =
          ParentOptions.builder()
              .id(o.parent.id)
              .queue(o.parent.queue)
              .failParentOnFailure(fpof)
              .continueParentOnFailure(cpof)
              .ignoreDependencyOnFailure(idof)
              .removeDependencyOnFailure(rdof)
              .build();
    }
    return new AddJobOptions(
        queueName,
        prefix,
        name,
        data != null ? data : "{}",
        null,
        o.jobId,
        ts,
        o.priority != null ? o.priority : 0,
        o.delay != null ? o.delay : 0L,
        o.attempts != null ? o.attempts : 1,
        toBackoff(o.backoff),
        Boolean.TRUE.equals(o.lifo),
        o.removeOnComplete != null ? o.removeOnComplete : false,
        o.removeOnFail != null ? o.removeOnFail : false,
        o.keepLogs != null ? o.keepLogs : 0,
        o.stackTraceLimit != null ? o.stackTraceLimit : 0,
        o.sizeLimit != null ? o.sizeLimit : 0L,
        parent,
        o.deduplication,
        o.repeatJobKey,
        o.prevMillis != null ? o.prevMillis : 0L);
  }

  private static BackoffOptions toBackoff(Object backoff) {
    if (backoff instanceof BackoffOptions b) {
      return b;
    }
    if (backoff instanceof Number n) {
      return BackoffOptions.fixed(n.longValue());
    }
    if (backoff instanceof Map<?, ?> m && m.get("type") != null) {
      var builder = BackoffOptions.builder().type(String.valueOf(m.get("type")));
      if (m.get("delay") instanceof Number d) builder.delay(d.longValue());
      if (m.get("jitter") instanceof Number j) {
        double value = j.doubleValue();
        if (value >= 0 && value <= 1) builder.jitter(value);
      }
      return builder.build();
    }
    return null;
  }

  private static String toOptsJson(JobsOptions opts) {
    try {
      return JSON.writeValueAsString(opts);
    } catch (Exception e) {
      return "{}";
    }
  }

  private static JobsOptions parseOpts(String optsJson) {
    var builder = JobsOptions.builder();
    if (optsJson == null || optsJson.isBlank()) {
      return builder.build();
    }
    try {
      JsonNode root = JSON.readTree(optsJson);
      if (!root.isObject()) {
        return builder.build();
      }
      JsonNode dedup = root.has("de") ? root.get("de") : root.get("deduplication");
      if (dedup != null && dedup.isObject()) {
        var db = DeduplicationOptions.builder();
        if (dedup.hasNonNull("id")) db.id(dedup.get("id").asText());
        if (dedup.hasNonNull("ttl")) db.ttl(dedup.get("ttl").asLong());
        if (dedup.hasNonNull("extend")) db.extend(dedup.get("extend").asBoolean());
        if (dedup.hasNonNull("replace")) db.replace(dedup.get("replace").asBoolean());
        if (dedup.hasNonNull("reschedule")) db.reschedule(dedup.get("reschedule").asBoolean());
        if (dedup.hasNonNull("keepLastIfActive"))
          db.keepLastIfActive(dedup.get("keepLastIfActive").asBoolean());
        builder.deduplication(db.build());
      }
      if (root.hasNonNull("attempts") && root.get("attempts").isNumber()) {
        builder.attempts(root.get("attempts").asInt());
      }
      if (root.hasNonNull("delay") && root.get("delay").isNumber()) {
        builder.delay(root.get("delay").asLong());
      }
      if (root.hasNonNull("priority") && root.get("priority").isNumber()) {
        builder.priority(root.get("priority").asInt());
      }
      JsonNode backoff = root.get("backoff");
      if (backoff != null && backoff.isObject()) {
        var bb = BackoffOptions.builder();
        if (backoff.hasNonNull("type")) bb.type(backoff.get("type").asText());
        if (backoff.hasNonNull("delay")) bb.delay(backoff.get("delay").asLong());
        if (backoff.hasNonNull("jitter")) {
          double jitter = backoff.get("jitter").asDouble();
          if (jitter >= 0 && jitter <= 1) bb.jitter(jitter);
        }
        builder.backoff(bb.build());
      } else if (backoff != null && backoff.isNumber()) {
        builder.backoff(backoff.asLong());
      }
      if (root.hasNonNull("lifo")) builder.lifo(root.get("lifo").asBoolean());
      if (root.hasNonNull("kl")) builder.keepLogs(root.get("kl").asInt());
      if (root.hasNonNull("keepLogs")) builder.keepLogs(root.get("keepLogs").asInt());
      if (root.hasNonNull("fpof")) builder.failParentOnFailure(root.get("fpof").asBoolean());
      if (root.hasNonNull("cpof")) builder.continueParentOnFailure(root.get("cpof").asBoolean());
      if (root.hasNonNull("idof")) builder.ignoreDependencyOnFailure(root.get("idof").asBoolean());
      if (root.hasNonNull("rdof")) builder.removeDependencyOnFailure(root.get("rdof").asBoolean());
      if (root.hasNonNull("repeatJobKey")) builder.repeatJobKey(root.get("repeatJobKey").asText());
      if (root.hasNonNull("rjk")) builder.repeatJobKey(root.get("rjk").asText());
      if (root.hasNonNull("prevMillis")) builder.prevMillis(root.get("prevMillis").asLong());
      if (root.hasNonNull("jobId")) builder.jobId(root.get("jobId").asText());
      return builder.build();
    } catch (Exception e) {
      return builder.build();
    }
  }

  private static Map<String, Object> parseParent(String parentJson) {
    if (parentJson == null || parentJson.isBlank()) {
      return null;
    }
    try {
      JsonNode root = JSON.readTree(parentJson);
      if (root == null || !root.isObject()) {
        return null;
      }
      var result = new LinkedHashMap<String, Object>();
      root.fields()
          .forEachRemaining(
              entry -> {
                JsonNode value = entry.getValue();
                if (value.isTextual()) result.put(entry.getKey(), value.asText());
                else if (value.isBoolean()) result.put(entry.getKey(), value.asBoolean());
                else if (value.isNumber()) result.put(entry.getKey(), value.numberValue());
                else if (value.isNull()) result.put(entry.getKey(), null);
                else result.put(entry.getKey(), value.toString());
              });
      return result;
    } catch (Exception e) {
      return null;
    }
  }

  private static RepeatOptions parseRepeat(String optsJson) {
    if (optsJson == null || optsJson.isBlank()) {
      return null;
    }
    try {
      JsonNode root = JSON.readTree(optsJson);
      if (root == null || !root.isObject()) {
        return null;
      }
      JsonNode repeat = root.get("repeat");
      if (repeat == null || !repeat.isObject()) {
        return null;
      }
      var b = RepeatOptions.builder();
      if (repeat.hasNonNull("pattern")) b.cron(repeat.get("pattern").asText());
      if (repeat.hasNonNull("cron")) b.cron(repeat.get("cron").asText());
      if (repeat.hasNonNull("every")) b.every(repeat.get("every").asLong());
      if (repeat.hasNonNull("limit")) b.limit(repeat.get("limit").asInt());
      if (repeat.hasNonNull("tz")) b.tz(repeat.get("tz").asText());
      if (repeat.hasNonNull("startDate")) b.startDate(repeat.get("startDate").asLong());
      if (repeat.hasNonNull("endDate")) b.endDate(repeat.get("endDate").asLong());
      if (repeat.hasNonNull("immediately")) b.immediately(repeat.get("immediately").asBoolean());
      if (repeat.hasNonNull("offset")) b.offset(repeat.get("offset").asLong());
      return b.build();
    } catch (Exception e) {
      return null;
    }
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

  /** Alias for {@link #getDataString()}. */
  public String getDataJson() {
    return getDataString();
  }

  /** Returns the parsed job options. */
  public JobsOptions getOpts() {
    return opts;
  }

  /** Returns the stored parent descriptor ({@code id, queueKey, ...flags}) or null. */
  public Map<String, Object> getParent() {
    return parent;
  }

  /** Returns the parent job key ({@code prefix:queue:id}) or null. */
  public String getParentKey() {
    return parentKey;
  }

  /** Returns the deduplication id when the job was added with deduplication. */
  public String getDeduplicationId() {
    return deduplicationId;
  }

  /** Returns the repeat options parsed from the persisted options, or null. */
  public RepeatOptions getRepeat() {
    return repeat;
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
   * Retries a failed job using the legacy active-job retry path.
   *
   * @param maxJobs Maximum jobs to process in the retry batch
   */
  public CompletionStage<Boolean> retry(int maxJobs) {
    return backend.retryJob(jobId, queueName, maxJobs);
  }

  /** Retries this job from the {@code failed} state by moving it back to wait. */
  public CompletionStage<Boolean> retry() {
    return retry("failed");
  }

  /** Retries this job from the given finished state ({@code failed} or {@code completed}). */
  public CompletionStage<Boolean> retry(String state) {
    return backend
        .reprocessJob(new ReprocessJobOptions(jobId, queueName, null, state, false, false))
        .thenApply(id -> id != null && !id.isEmpty());
  }

  /** Removes the deduplication key only when this job still owns it. */
  public CompletionStage<Boolean> removeDeduplicationKey() {
    if (deduplicationId == null) {
      return CompletableFuture.completedFuture(false);
    }
    return backend.removeDeduplicationKey(deduplicationId, jobId).thenApply(count -> count > 0);
  }

  /** Moves this active job back to the wait list and returns the remaining rate-limit ttl. */
  public CompletionStage<Long> moveToWait() {
    return moveToWait("0");
  }

  /** Moves this active job back to the wait list using the given lock token. */
  public CompletionStage<Long> moveToWait(String token) {
    return backend.moveJobFromActiveToWait(jobId, token != null ? token : "0");
  }

  /** Moves this active parent job to waiting-children when it still has pending children. */
  public CompletionStage<Boolean> moveToWaitingChildren(String token) {
    return moveToWaitingChildren(token, null);
  }

  /** Moves this active parent job to waiting-children when it still has pending children. */
  public CompletionStage<Boolean> moveToWaitingChildren(String token, String childKey) {
    return backend.moveToWaitingChildren(jobId, token != null ? token : "0", childKey);
  }

  /** Returns the processed children values keyed by child key (JSON values parsed). */
  public CompletionStage<Map<String, Object>> getChildrenValues() {
    return backend
        .getProcessedChildrenValues(jobId)
        .thenApply(
            raw -> {
              var result = new LinkedHashMap<String, Object>();
              raw.forEach(
                  (k, v) -> {
                    if (v == null || v.isEmpty()) {
                      result.put(k, null);
                    } else {
                      try {
                        result.put(k, JSON.readValue(v, Object.class));
                      } catch (Exception e) {
                        result.put(k, v);
                      }
                    }
                  });
              return result;
            });
  }

  /** Returns ignored children failures keyed by child key. */
  public CompletionStage<Map<String, String>> getIgnoredChildrenFailures() {
    return backend.getIgnoredChildrenFailures(jobId);
  }

  /** Removes unprocessed children of this parent job. */
  public CompletionStage<Void> removeUnprocessedChildren() {
    return backend.removeUnprocessedChildren(jobId).thenApply(ignored -> null);
  }

  /** Alias for {@link #moveToWait(String)} matching the reference name. */
  public CompletionStage<Long> moveToWaitAsync(String token) {
    return moveToWait(token);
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

  /** Removes this job and its children (default). */
  public CompletionStage<Boolean> remove() {
    return remove(true);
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

  /** Appends a log row and returns the total log count (honoring the job keepLogs option). */
  public CompletionStage<Long> log(String logRow) {
    return backend.addLogWithCount(jobId, logRow, optionInt("keepLogs", optionInt("kl", 0)));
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
