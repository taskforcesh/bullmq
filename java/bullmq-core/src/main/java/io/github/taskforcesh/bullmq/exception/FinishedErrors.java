package io.github.taskforcesh.bullmq.exception;

/** Error codes for finished job operations. Matches C# FinishedErrors exactly. */
public final class FinishedErrors {

  private FinishedErrors() {
    // Constants class
  }

  public static final String JOB_NOT_FOUND = "JOB_NOT_FOUND";
  public static final String JOB_LOCKED = "JOB_LOCKED";
  public static final String JOB_NOT_ACTIVE = "JOB_NOT_ACTIVE";
  public static final String JOB_ALREADY_FINISHED = "JOB_ALREADY_FINISHED";
  public static final String PARENT_NOT_FOUND = "PARENT_NOT_FOUND";
  public static final String INVALID_JOB_STATE = "INVALID_JOB_STATE";
}
