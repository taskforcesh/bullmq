package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Job options matching C# JobsOptions exactly. Uses short field names for MessagePack encoding: de,
 * fpof, cpof, idof, rdof, kl, roc, rof
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class JobsOptions {

  // Standard fields
  @JsonProperty("timestamp")
  public final Long timestamp;

  @JsonProperty("priority")
  public final Integer priority;

  @JsonProperty("delay")
  public final Long delay;

  @JsonProperty("attempts")
  public final Integer attempts;

  @JsonProperty("backoff")
  public final Object backoff; // number | BackoffOptions

  @JsonProperty("lifo")
  public final Boolean lifo;

  @JsonProperty("removeOnComplete")
  public final Object removeOnComplete; // boolean | number | KeepJobs

  @JsonProperty("removeOnFail")
  public final Object removeOnFail; // boolean | number | KeepJobs

  @JsonProperty("keepLogs")
  public final Integer keepLogs;

  @JsonProperty("stackTraceLimit")
  public final Integer stackTraceLimit;

  @JsonProperty("sizeLimit")
  public final Long sizeLimit;

  // Compressable fields (short names for MessagePack)
  @JsonProperty("de")
  public final DeduplicationOptions deduplication;

  @JsonProperty("fpof")
  public final Boolean failParentOnFailure;

  @JsonProperty("cpof")
  public final Boolean continueParentOnFailure;

  @JsonProperty("idof")
  public final Boolean ignoreDependencyOnFailure;

  @JsonProperty("rdof")
  public final Boolean removeDependencyOnFailure;

  @JsonProperty("kl")
  public final Integer keepLogsCompressed; // alias for keepLogs

  @JsonProperty("roc")
  public final Object removeOnCompleteCompressed; // alias for removeOnComplete

  @JsonProperty("rof")
  public final Object removeOnFailCompressed; // alias for removeOnFail

  @JsonProperty("parent")
  public final ParentOptions parent;

  @JsonProperty("repeatJobKey")
  public final String repeatJobKey;

  @JsonProperty("prevMillis")
  public final Long prevMillis;

  @JsonProperty("jobId")
  public final String jobId;

  public JobsOptions(
      Long timestamp,
      Integer priority,
      Long delay,
      Integer attempts,
      Object backoff,
      Boolean lifo,
      Object removeOnComplete,
      Object removeOnFail,
      Integer keepLogs,
      Integer stackTraceLimit,
      Long sizeLimit,
      DeduplicationOptions deduplication,
      Boolean failParentOnFailure,
      Boolean continueParentOnFailure,
      Boolean ignoreDependencyOnFailure,
      Boolean removeDependencyOnFailure,
      Integer keepLogsCompressed,
      Object removeOnCompleteCompressed,
      Object removeOnFailCompressed,
      ParentOptions parent,
      String repeatJobKey,
      Long prevMillis,
      String jobId) {
    this.timestamp = timestamp;
    this.priority = priority;
    this.delay = delay;
    this.attempts = attempts;
    this.backoff = backoff;
    this.lifo = lifo;
    this.removeOnComplete = removeOnComplete;
    this.removeOnFail = removeOnFail;
    this.keepLogs = keepLogs;
    this.stackTraceLimit = stackTraceLimit;
    this.sizeLimit = sizeLimit;
    this.deduplication = deduplication;
    this.failParentOnFailure = failParentOnFailure;
    this.continueParentOnFailure = continueParentOnFailure;
    this.ignoreDependencyOnFailure = ignoreDependencyOnFailure;
    this.removeDependencyOnFailure = removeDependencyOnFailure;
    this.keepLogsCompressed = keepLogsCompressed;
    this.removeOnCompleteCompressed = removeOnCompleteCompressed;
    this.removeOnFailCompressed = removeOnFailCompressed;
    this.parent = parent;
    this.repeatJobKey = repeatJobKey;
    this.prevMillis = prevMillis;
    this.jobId = jobId;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private Long timestamp;
    private Integer priority;
    private Long delay;
    private Integer attempts;
    private Object backoff;
    private Boolean lifo;
    private Object removeOnComplete;
    private Object removeOnFail;
    private Integer keepLogs;
    private Integer stackTraceLimit;
    private Long sizeLimit;
    private DeduplicationOptions deduplication;
    private Boolean failParentOnFailure;
    private Boolean continueParentOnFailure;
    private Boolean ignoreDependencyOnFailure;
    private Boolean removeDependencyOnFailure;
    private ParentOptions parent;
    private String repeatJobKey;
    private Long prevMillis;
    private String jobId;

    public Builder timestamp(Long timestamp) {
      this.timestamp = timestamp;
      return this;
    }

    public Builder priority(Integer priority) {
      this.priority = priority;
      return this;
    }

    public Builder delay(Long delay) {
      this.delay = delay;
      return this;
    }

    public Builder attempts(Integer attempts) {
      this.attempts = attempts;
      return this;
    }

    public Builder backoff(Object backoff) {
      this.backoff = backoff;
      return this;
    }

    public Builder lifo(Boolean lifo) {
      this.lifo = lifo;
      return this;
    }

    public Builder removeOnComplete(Object removeOnComplete) {
      this.removeOnComplete = removeOnComplete;
      return this;
    }

    public Builder removeOnFail(Object removeOnFail) {
      this.removeOnFail = removeOnFail;
      return this;
    }

    public Builder keepLogs(Integer keepLogs) {
      this.keepLogs = keepLogs;
      return this;
    }

    public Builder stackTraceLimit(Integer stackTraceLimit) {
      this.stackTraceLimit = stackTraceLimit;
      return this;
    }

    public Builder sizeLimit(Long sizeLimit) {
      this.sizeLimit = sizeLimit;
      return this;
    }

    public Builder deduplication(DeduplicationOptions deduplication) {
      this.deduplication = deduplication;
      return this;
    }

    public Builder failParentOnFailure(Boolean failParentOnFailure) {
      this.failParentOnFailure = failParentOnFailure;
      return this;
    }

    public Builder continueParentOnFailure(Boolean continueParentOnFailure) {
      this.continueParentOnFailure = continueParentOnFailure;
      return this;
    }

    public Builder ignoreDependencyOnFailure(Boolean ignoreDependencyOnFailure) {
      this.ignoreDependencyOnFailure = ignoreDependencyOnFailure;
      return this;
    }

    public Builder removeDependencyOnFailure(Boolean removeDependencyOnFailure) {
      this.removeDependencyOnFailure = removeDependencyOnFailure;
      return this;
    }

    public Builder parent(ParentOptions parent) {
      this.parent = parent;
      return this;
    }

    public Builder repeatJobKey(String repeatJobKey) {
      this.repeatJobKey = repeatJobKey;
      return this;
    }

    public Builder prevMillis(Long prevMillis) {
      this.prevMillis = prevMillis;
      return this;
    }

    public Builder jobId(String jobId) {
      this.jobId = jobId;
      return this;
    }

    public JobsOptions build() {
      return new JobsOptions(
          timestamp,
          priority,
          delay,
          attempts,
          backoff,
          lifo,
          removeOnComplete,
          removeOnFail,
          keepLogs,
          stackTraceLimit,
          sizeLimit,
          deduplication,
          failParentOnFailure,
          continueParentOnFailure,
          ignoreDependencyOnFailure,
          removeDependencyOnFailure,
          keepLogs,
          removeOnComplete,
          removeOnFail,
          parent,
          repeatJobKey,
          prevMillis,
          jobId);
    }
  }

  /** Creates default job options. */
  public static JobsOptions defaultOptions() {
    return new JobsOptions(
        null, 0, 0L, 1, null, false, false, false, 0, 0, null, null, false, false, false, false,
        null, null, null, null, null, null, null);
  }
}
