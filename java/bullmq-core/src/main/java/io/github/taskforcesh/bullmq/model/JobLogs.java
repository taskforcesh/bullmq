package io.github.taskforcesh.bullmq.model;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Job logs container. Matches C# JobLogs structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class JobLogs {

  @JsonProperty("logs")
  public final List<String> logs;

  @JsonProperty("count")
  public final long count;

  public JobLogs(List<String> logs, long count) {
    this.logs = logs;
    this.count = count;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private List<String> logs;
    private long count;

    public Builder logs(List<String> logs) {
      this.logs = logs;
      return this;
    }

    public Builder count(long count) {
      this.count = count;
      return this;
    }

    public JobLogs build() {
      return new JobLogs(logs, count);
    }
  }

  @Override
  public String toString() {
    return "JobLogs{" + "logs=" + (logs != null ? logs.size() : 0) + ", count=" + count + '}';
  }
}
