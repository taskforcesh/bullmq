package io.github.taskforcesh.bullmq.opts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Rate limiter options. Matches C# RateLimiterOptions structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class RateLimiterOptions {

  @JsonProperty("max")
  public final int max;

  @JsonProperty("duration")
  public final long duration;

  @JsonProperty("groupKey")
  public final String groupKey;

  public RateLimiterOptions(int max, long duration, String groupKey) {
    this.max = max;
    this.duration = duration;
    this.groupKey = groupKey;
  }

  public int maxJobs() {
    return max;
  }

  public long windowMs() {
    return duration;
  }

  public String key() {
    return groupKey != null ? groupKey : "default";
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private int max;
    private long duration;
    private String groupKey;

    public Builder max(int max) {
      this.max = max;
      return this;
    }

    public Builder duration(long duration) {
      this.duration = duration;
      return this;
    }

    public Builder groupKey(String groupKey) {
      this.groupKey = groupKey;
      return this;
    }

    public RateLimiterOptions build() {
      return new RateLimiterOptions(max, duration, groupKey);
    }
  }
}
