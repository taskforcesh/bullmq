package io.github.taskforcesh.bullmq.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Job data as stored in Redis. Matches C# JobJson structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class JobData {

  @JsonProperty("id")
  public final String id;

  @JsonProperty("name")
  public final String name;

  @JsonProperty("data")
  public final String data;

  @JsonProperty("opts")
  public final String opts;

  @JsonProperty("timestamp")
  public final long timestamp;

  @JsonProperty("priority")
  public final int priority;

  @JsonProperty("delay")
  public final long delay;

  @JsonProperty("attemptsMade")
  public final int attemptsMade;

  @JsonProperty("attempts")
  public final int attempts;

  @JsonProperty("progress")
  public final Object progress;

  @JsonProperty("returnValue")
  public final String returnValue;

  @JsonProperty("failedReason")
  public final String failedReason;

  @JsonProperty("stackTrace")
  public final String stackTrace;

  @JsonProperty("processedOn")
  public final long processedOn;

  @JsonProperty("finishedOn")
  public final long finishedOn;

  public JobData(
      String id,
      String name,
      String data,
      String opts,
      long timestamp,
      int priority,
      long delay,
      int attemptsMade,
      int attempts,
      Object progress,
      String returnValue,
      String failedReason,
      String stackTrace,
      long processedOn,
      long finishedOn) {
    this.id = id;
    this.name = name;
    this.data = data;
    this.opts = opts;
    this.timestamp = timestamp;
    this.priority = priority;
    this.delay = delay;
    this.attemptsMade = attemptsMade;
    this.attempts = attempts;
    this.progress = progress;
    this.returnValue = returnValue;
    this.failedReason = failedReason;
    this.stackTrace = stackTrace;
    this.processedOn = processedOn;
    this.finishedOn = finishedOn;
  }

  // Builder for easier construction
  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String id;
    private String name;
    private String data;
    private String opts;
    private long timestamp;
    private int priority;
    private long delay;
    private int attemptsMade;
    private int attempts = 1;
    private Object progress;
    private String returnValue;
    private String failedReason;
    private String stackTrace;
    private long processedOn;
    private long finishedOn;

    public Builder id(String id) {
      this.id = id;
      return this;
    }

    public Builder name(String name) {
      this.name = name;
      return this;
    }

    public Builder data(String data) {
      this.data = data;
      return this;
    }

    public Builder opts(String opts) {
      this.opts = opts;
      return this;
    }

    public Builder timestamp(long timestamp) {
      this.timestamp = timestamp;
      return this;
    }

    public Builder priority(int priority) {
      this.priority = priority;
      return this;
    }

    public Builder delay(long delay) {
      this.delay = delay;
      return this;
    }

    public Builder attemptsMade(int attemptsMade) {
      this.attemptsMade = attemptsMade;
      return this;
    }

    public Builder attempts(int attempts) {
      this.attempts = attempts;
      return this;
    }

    public Builder progress(Object progress) {
      this.progress = progress;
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

    public Builder processedOn(long processedOn) {
      this.processedOn = processedOn;
      return this;
    }

    public Builder finishedOn(long finishedOn) {
      this.finishedOn = finishedOn;
      return this;
    }

    public JobData build() {
      return new JobData(
          id,
          name,
          data,
          opts,
          timestamp,
          priority,
          delay,
          attemptsMade,
          attempts,
          progress,
          returnValue,
          failedReason,
          stackTrace,
          processedOn,
          finishedOn);
    }
  }

  @Override
  public String toString() {
    return "JobData{"
        + "id='"
        + id
        + '\''
        + ", name='"
        + name
        + '\''
        + ", timestamp="
        + timestamp
        + ", priority="
        + priority
        + ", delay="
        + delay
        + ", attemptsMade="
        + attemptsMade
        + ", attempts="
        + attempts
        + '}';
  }
}
