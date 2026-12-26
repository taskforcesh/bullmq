package io.github.taskforcesh.bullmq.model;

/** Job state enum matching C# JobState exactly. */
public enum JobState {
  /** Job is waiting to be processed. */
  WAITING("waiting"),

  /** Job is currently being processed. */
  ACTIVE("active"),

  /** Job has completed successfully. */
  COMPLETED("completed"),

  /** Job has failed. */
  FAILED("failed"),

  /** Job is delayed and waiting for its timestamp. */
  DELAYED("delayed"),

  /** Job is in an unknown state. */
  UNKNOWN("unknown");

  private final String value;

  JobState(String value) {
    this.value = value;
  }

  public String getValue() {
    return value;
  }

  public static JobState fromString(String value) {
    if (value == null) return UNKNOWN;
    for (JobState state : values()) {
      if (state.value.equalsIgnoreCase(value)) {
        return state;
      }
    }
    // States that have no dedicated enum constant but are conceptually waiting.
    if ("prioritized".equalsIgnoreCase(value) || "waiting-children".equalsIgnoreCase(value)) {
      return WAITING;
    }
    return UNKNOWN;
  }

  @Override
  public String toString() {
    return value;
  }
}
