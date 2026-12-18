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

  @JsonProperty("next")
  public final NextJobData next;

  @JsonProperty("finishedOn")
  public final long finishedOn;

  public MoveToFinishedResult(
      boolean finished,
      long removedOnComplete,
      long removedOnFail,
      boolean parentFailed,
      boolean parentCompleted,
      NextJobData next,
      long finishedOn) {
    this.finished = finished;
    this.removedOnComplete = removedOnComplete;
    this.removedOnFail = removedOnFail;
    this.parentFailed = parentFailed;
    this.parentCompleted = parentCompleted;
    this.next = next;
    this.finishedOn = finishedOn;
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
    private NextJobData next;
    private long finishedOn;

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

    public Builder next(NextJobData next) {
      this.next = next;
      return this;
    }

    public Builder finishedOn(long finishedOn) {
      this.finishedOn = finishedOn;
      return this;
    }

    public MoveToFinishedResult build() {
      return new MoveToFinishedResult(
          finished,
          removedOnComplete,
          removedOnFail,
          parentFailed,
          parentCompleted,
          next,
          finishedOn);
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
