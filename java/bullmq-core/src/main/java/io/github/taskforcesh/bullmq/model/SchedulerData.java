package io.github.taskforcesh.bullmq.model;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Job scheduler data returned from Redis. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class SchedulerData {

  @JsonProperty("raw")
  public final List<String> raw;

  @JsonProperty("next")
  public final Long next;

  public SchedulerData(List<String> raw, Long next) {
    this.raw = raw;
    this.next = next;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private List<String> raw;
    private Long next;

    public Builder raw(List<String> raw) {
      this.raw = raw;
      return this;
    }

    public Builder next(Long next) {
      this.next = next;
      return this;
    }

    public SchedulerData build() {
      return new SchedulerData(raw, next);
    }
  }

  @Override
  public String toString() {
    return "SchedulerData{" + "raw=" + raw + ", next=" + next + '}';
  }
}
