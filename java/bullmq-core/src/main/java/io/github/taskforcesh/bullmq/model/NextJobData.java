package io.github.taskforcesh.bullmq.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Next job data returned from moveToActive. Matches C# NextJobData structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class NextJobData {

  @JsonProperty("id")
  public final String id;

  @JsonProperty("name")
  public final String name;

  @JsonProperty("delay")
  public final long delay;

  @JsonProperty("timestamp")
  public final long timestamp;

  @JsonProperty("data")
  public final String data;

  @JsonProperty("opts")
  public final String opts;

  @JsonProperty("returnValue")
  public final String returnValue;

  @JsonProperty("failedReason")
  public final String failedReason;

  @JsonProperty("processedOn")
  public final long processedOn;

  @JsonProperty("finishedOn")
  public final long finishedOn;

  @JsonProperty("attemptsMade")
  public final int attemptsMade;

  @JsonProperty("attempts")
  public final int attempts;

  @JsonProperty("repeatJobKey")
  public final String repeatJobKey;

  @JsonProperty("prevMillis")
  public final String prevMillis;

  /** Non-zero when the queue is rate limited; the worker must wait before fetching again. */
  @JsonProperty("rateLimitDelay")
  public final long rateLimitDelay;

  /** Timestamp of the next delayed job, or zero when there is none. */
  @JsonProperty("delayUntil")
  public final long delayUntil;

  /** Deferred failure message stored under {@code defa}, consumed before processing. */
  @JsonProperty("deferredFailure")
  public final String deferredFailure;

  public NextJobData(
      String id,
      String name,
      long delay,
      long timestamp,
      String data,
      String opts,
      String returnValue,
      String failedReason,
      long processedOn,
      long finishedOn,
      int attemptsMade,
      int attempts,
      String repeatJobKey,
      String prevMillis,
      long rateLimitDelay,
      long delayUntil) {
    this(
        id,
        name,
        delay,
        timestamp,
        data,
        opts,
        returnValue,
        failedReason,
        processedOn,
        finishedOn,
        attemptsMade,
        attempts,
        repeatJobKey,
        prevMillis,
        rateLimitDelay,
        delayUntil,
        null);
  }

  public NextJobData(
      String id,
      String name,
      long delay,
      long timestamp,
      String data,
      String opts,
      String returnValue,
      String failedReason,
      long processedOn,
      long finishedOn,
      int attemptsMade,
      int attempts,
      String repeatJobKey,
      String prevMillis,
      long rateLimitDelay,
      long delayUntil,
      String deferredFailure) {
    this.id = id;
    this.name = name;
    this.delay = delay;
    this.timestamp = timestamp;
    this.data = data;
    this.opts = opts;
    this.returnValue = returnValue;
    this.failedReason = failedReason;
    this.processedOn = processedOn;
    this.finishedOn = finishedOn;
    this.attemptsMade = attemptsMade;
    this.attempts = attempts;
    this.repeatJobKey = repeatJobKey;
    this.prevMillis = prevMillis;
    this.rateLimitDelay = rateLimitDelay;
    this.delayUntil = delayUntil;
    this.deferredFailure = deferredFailure;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String id;
    private String name;
    private long delay;
    private long timestamp;
    private String data;
    private String opts;
    private String returnValue;
    private String failedReason;
    private long processedOn;
    private long finishedOn;
    private int attemptsMade;
    private int attempts;
    private String repeatJobKey;
    private String prevMillis;
    private long rateLimitDelay;
    private long delayUntil;
    private String deferredFailure;

    public Builder id(String id) {
      this.id = id;
      return this;
    }

    public Builder name(String name) {
      this.name = name;
      return this;
    }

    public Builder delay(long delay) {
      this.delay = delay;
      return this;
    }

    public Builder timestamp(long timestamp) {
      this.timestamp = timestamp;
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

    public Builder returnValue(String returnValue) {
      this.returnValue = returnValue;
      return this;
    }

    public Builder failedReason(String failedReason) {
      this.failedReason = failedReason;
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

    public Builder attemptsMade(int attemptsMade) {
      this.attemptsMade = attemptsMade;
      return this;
    }

    public Builder attempts(int attempts) {
      this.attempts = attempts;
      return this;
    }

    public Builder repeatJobKey(String repeatJobKey) {
      this.repeatJobKey = repeatJobKey;
      return this;
    }

    public Builder prevMillis(String prevMillis) {
      this.prevMillis = prevMillis;
      return this;
    }

    public Builder rateLimitDelay(long rateLimitDelay) {
      this.rateLimitDelay = rateLimitDelay;
      return this;
    }

    public Builder delayUntil(long delayUntil) {
      this.delayUntil = delayUntil;
      return this;
    }

    public Builder deferredFailure(String deferredFailure) {
      this.deferredFailure = deferredFailure;
      return this;
    }

    public NextJobData build() {
      return new NextJobData(
          id,
          name,
          delay,
          timestamp,
          data,
          opts,
          returnValue,
          failedReason,
          processedOn,
          finishedOn,
          attemptsMade,
          attempts,
          repeatJobKey,
          prevMillis,
          rateLimitDelay,
          delayUntil,
          deferredFailure);
    }
  }

  @Override
  public String toString() {
    return "NextJobData{"
        + "id='"
        + id
        + '\''
        + ", name='"
        + name
        + '\''
        + ", delay="
        + delay
        + ", timestamp="
        + timestamp
        + '}';
  }
}
