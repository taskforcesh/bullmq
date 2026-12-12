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
      long finishedOn) {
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
          finishedOn);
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
