package io.github.taskforcesh.bullmq.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Result of adding a job scheduler. Matches C# SchedulerResult structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class SchedulerResult {

  @JsonProperty("jobId")
  public final String jobId;

  @JsonProperty("delay")
  public final long delay;

  public SchedulerResult(String jobId, long delay) {
    this.jobId = jobId;
    this.delay = delay;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private String jobId;
    private long delay;

    public Builder jobId(String jobId) {
      this.jobId = jobId;
      return this;
    }

    public Builder delay(long delay) {
      this.delay = delay;
      return this;
    }

    public SchedulerResult build() {
      return new SchedulerResult(jobId, delay);
    }
  }

  @Override
  public String toString() {
    return "SchedulerResult{" + "jobId='" + jobId + '\'' + ", delay=" + delay + '}';
  }
}
