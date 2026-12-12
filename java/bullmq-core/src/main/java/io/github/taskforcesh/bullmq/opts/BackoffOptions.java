package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Backoff options for job retries. Matches C# BackoffOptions structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class BackoffOptions {

  @JsonProperty("type")
  public final String type;

  @JsonProperty("delay")
  public final long delay;

  @JsonProperty("jitter")
  public final double jitter;

  public BackoffOptions(String type, long delay, double jitter) {
    this.type = type;
    this.delay = delay;
    this.jitter = jitter;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String type = "fixed";
    private long delay = 0;
    private double jitter = 0;

    public Builder type(String type) {
      this.type = type;
      return this;
    }

    public Builder delay(long delay) {
      this.delay = delay;
      return this;
    }

    public Builder jitter(double jitter) {
      this.jitter = jitter;
      return this;
    }

    public BackoffOptions build() {
      return new BackoffOptions(type, delay, jitter);
    }
  }

  public static BackoffOptions fixed(long delay) {
    return new BackoffOptions("fixed", delay, 0);
  }

  public static BackoffOptions exponential(long delay) {
    return new BackoffOptions("exponential", delay, 0);
  }

  public static BackoffOptions custom(String type, long delay) {
    return new BackoffOptions(type, delay, 0);
  }
}
