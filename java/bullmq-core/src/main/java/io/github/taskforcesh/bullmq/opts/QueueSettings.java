package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Queue settings. Matches C# QueueSettings structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class QueueSettings {

  @JsonProperty("lockDuration")
  public final long lockDuration;

  @JsonProperty("stalledInterval")
  public final long stalledInterval;

  @JsonProperty("maxStalledCount")
  public final int maxStalledCount;

  @JsonProperty("guardInterval")
  public final long guardInterval;

  public QueueSettings(
      long lockDuration, long stalledInterval, int maxStalledCount, long guardInterval) {
    this.lockDuration = lockDuration;
    this.stalledInterval = stalledInterval;
    this.maxStalledCount = maxStalledCount;
    this.guardInterval = guardInterval;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private long lockDuration = 30000;
    private long stalledInterval = 30000;
    private int maxStalledCount = 2;
    private long guardInterval = 5000;

    public Builder lockDuration(long lockDuration) {
      this.lockDuration = lockDuration;
      return this;
    }

    public Builder stalledInterval(long stalledInterval) {
      this.stalledInterval = stalledInterval;
      return this;
    }

    public Builder maxStalledCount(int maxStalledCount) {
      this.maxStalledCount = maxStalledCount;
      return this;
    }

    public Builder guardInterval(long guardInterval) {
      this.guardInterval = guardInterval;
      return this;
    }

    public QueueSettings build() {
      return new QueueSettings(lockDuration, stalledInterval, maxStalledCount, guardInterval);
    }
  }
}
