package io.github.taskforcesh.bullmq.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Result of moving a job to finished state. Matches C# MoveToFinishedResult structure exactly. */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class MoveToFinishedResult {

  @JsonProperty("finished")
  public final boolean finished;

  @JsonProperty("removedOnComplete")
  public final long removedOnComplete;

  @JsonProperty("removedOnFail")
  public final long removedOnFail;

  @JsonProperty("parentFailed")
  public final boolean parentFailed;

  @JsonProperty("parentCompleted")
  public final boolean parentCompleted;

  public MoveToFinishedResult(
      boolean finished,
      long removedOnComplete,
      long removedOnFail,
      boolean parentFailed,
      boolean parentCompleted) {
    this.finished = finished;
    this.removedOnComplete = removedOnComplete;
    this.removedOnFail = removedOnFail;
    this.parentFailed = parentFailed;
    this.parentCompleted = parentCompleted;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private boolean finished;
    private long removedOnComplete;
    private long removedOnFail;
    private boolean parentFailed;
    private boolean parentCompleted;

    public Builder finished(boolean finished) {
      this.finished = finished;
      return this;
    }

    public Builder removedOnComplete(long removedOnComplete) {
      this.removedOnComplete = removedOnComplete;
      return this;
    }

    public Builder removedOnFail(long removedOnFail) {
      this.removedOnFail = removedOnFail;
      return this;
    }

    public Builder parentFailed(boolean parentFailed) {
      this.parentFailed = parentFailed;
      return this;
    }

    public Builder parentCompleted(boolean parentCompleted) {
      this.parentCompleted = parentCompleted;
      return this;
    }

    public MoveToFinishedResult build() {
      return new MoveToFinishedResult(
          finished, removedOnComplete, removedOnFail, parentFailed, parentCompleted);
    }
  }

  @Override
  public String toString() {
    return "MoveToFinishedResult{"
        + "finished="
        + finished
        + ", removedOnComplete="
        + removedOnComplete
        + ", removedOnFail="
        + removedOnFail
        + ", parentFailed="
        + parentFailed
        + ", parentCompleted="
        + parentCompleted
        + '}';
  }
}
