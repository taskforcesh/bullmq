package io.github.taskforcesh.bullmq.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Queue event entry decoded from the Redis event stream. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class EventEntry {

  @JsonProperty("id")
  public final String id;

  @JsonProperty("event")
  public final String event;

  @JsonProperty("jobId")
  public final String jobId;

  @JsonProperty("jobName")
  public final String jobName;

  @JsonProperty("jobData")
  public final String jobData;

  @JsonProperty("jobOpts")
  public final String jobOpts;

  @JsonProperty("timestamp")
  public final long timestamp;

  @JsonProperty("attemptsMade")
  public final int attemptsMade;

  @JsonProperty("returnValue")
  public final String returnValue;

  @JsonProperty("failedReason")
  public final String failedReason;

  @JsonProperty("stackTrace")
  public final String stackTrace;

  @JsonProperty("prev")
  public final String prev;

  @JsonProperty("next")
  public final String next;

  @JsonProperty("progress")
  public final Object progress;

  @JsonProperty("delay")
  public final long delay;

  @JsonProperty("priority")
  public final int priority;

  @JsonProperty("count")
  public final long count;

  @JsonProperty("deduplicationId")
  public final String deduplicationId;

  @JsonProperty("deduplicatedJobId")
  public final String deduplicatedJobId;

  public EventEntry(
      String id,
      String event,
      String jobId,
      String jobName,
      String jobData,
      String jobOpts,
      long timestamp,
      int attemptsMade,
      String returnValue,
      String failedReason,
      String stackTrace,
      String prev,
      String next,
      Object progress,
      long delay,
      int priority) {
    this(
        id,
        event,
        jobId,
        jobName,
        jobData,
        jobOpts,
        timestamp,
        attemptsMade,
        returnValue,
        failedReason,
        stackTrace,
        prev,
        next,
        progress,
        delay,
        priority,
        0L,
        null,
        null);
  }

  public EventEntry(
      String id,
      String event,
      String jobId,
      String jobName,
      String jobData,
      String jobOpts,
      long timestamp,
      int attemptsMade,
      String returnValue,
      String failedReason,
      String stackTrace,
      String prev,
      String next,
      Object progress,
      long delay,
      int priority,
      long count,
      String deduplicationId,
      String deduplicatedJobId) {
    this.id = id;
    this.event = event;
    this.jobId = jobId;
    this.jobName = jobName;
    this.jobData = jobData;
    this.jobOpts = jobOpts;
    this.timestamp = timestamp;
    this.attemptsMade = attemptsMade;
    this.returnValue = returnValue;
    this.failedReason = failedReason;
    this.stackTrace = stackTrace;
    this.prev = prev;
    this.next = next;
    this.progress = progress;
    this.delay = delay;
    this.priority = priority;
    this.count = count;
    this.deduplicationId = deduplicationId;
    this.deduplicatedJobId = deduplicatedJobId;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String id;
    private String event;
    private String jobId;
    private String jobName;
    private String jobData;
    private String jobOpts;
    private long timestamp;
    private int attemptsMade;
    private String returnValue;
    private String failedReason;
    private String stackTrace;
    private String prev;
    private String next;
    private Object progress;
    private long delay;
    private int priority;
    private long count;
    private String deduplicationId;
    private String deduplicatedJobId;

    public Builder id(String id) {
      this.id = id;
      return this;
    }

    public Builder event(String event) {
      this.event = event;
      return this;
    }

    public Builder jobId(String jobId) {
      this.jobId = jobId;
      return this;
    }

    public Builder jobName(String jobName) {
      this.jobName = jobName;
      return this;
    }

    public Builder jobData(String jobData) {
      this.jobData = jobData;
      return this;
    }

    public Builder jobOpts(String jobOpts) {
      this.jobOpts = jobOpts;
      return this;
    }

    public Builder timestamp(long timestamp) {
      this.timestamp = timestamp;
      return this;
    }

    public Builder attemptsMade(int attemptsMade) {
      this.attemptsMade = attemptsMade;
      return this;
    }

    public Builder returnValue(String returnValue) {
      this.returnValue = returnValue;
      return this;
    }

    public Builder failedReason(String failedReason) {
      this.failedReason = failedReason;
      return this;
    }

    public Builder stackTrace(String stackTrace) {
      this.stackTrace = stackTrace;
      return this;
    }

    public Builder prev(String prev) {
      this.prev = prev;
      return this;
    }

    public Builder next(String next) {
      this.next = next;
      return this;
    }

    public Builder progress(Object progress) {
      this.progress = progress;
      return this;
    }

    public Builder delay(long delay) {
      this.delay = delay;
      return this;
    }

    public Builder priority(int priority) {
      this.priority = priority;
      return this;
    }

    public Builder count(long count) {
      this.count = count;
      return this;
    }

    public Builder deduplicationId(String deduplicationId) {
      this.deduplicationId = deduplicationId;
      return this;
    }

    public Builder deduplicatedJobId(String deduplicatedJobId) {
      this.deduplicatedJobId = deduplicatedJobId;
      return this;
    }

    public EventEntry build() {
      return new EventEntry(
          id,
          event,
          jobId,
          jobName,
          jobData,
          jobOpts,
          timestamp,
          attemptsMade,
          returnValue,
          failedReason,
          stackTrace,
          prev,
          next,
          progress,
          delay,
          priority,
          count,
          deduplicationId,
          deduplicatedJobId);
    }
  }

  @Override
  public String toString() {
    return "EventEntry{"
        + "id='"
        + id
        + '\''
        + ", event='"
        + event
        + '\''
        + ", jobId='"
        + jobId
        + '\''
        + ", timestamp="
        + timestamp
        + '}';
  }
}
