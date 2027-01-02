package io.github.taskforcesh.bullmq.exception;

/** Base exception for BullMQ operations. */
public class BullMQException extends RuntimeException {

  private final String code;

  public BullMQException(String message) {
    super(message);
    this.code = null;
  }

  public BullMQException(String message, Throwable cause) {
    super(message, cause);
    this.code = null;
  }

  public BullMQException(String code, String message) {
    super(message);
    this.code = code;
  }

  public BullMQException(String code, String message, Throwable cause) {
    super(message, cause);
    this.code = code;
  }

  public String getCode() {
    return code;
  }

  public static BullMQException jobNotFound(String jobId) {
    return new BullMQException(FinishedErrors.JOB_NOT_FOUND, "Job not found: " + jobId);
  }

  public static BullMQException jobLocked(String jobId) {
    return new BullMQException(FinishedErrors.JOB_LOCKED, "Job is locked: " + jobId);
  }

  public static BullMQException jobNotActive(String jobId) {
    return new BullMQException(FinishedErrors.JOB_NOT_ACTIVE, "Job is not active: " + jobId);
  }

  public static BullMQException jobAlreadyFinished(String jobId) {
    return new BullMQException(
        FinishedErrors.JOB_ALREADY_FINISHED, "Job already finished: " + jobId);
  }

  public static BullMQException parentNotFound(String parentId) {
    return new BullMQException(
        FinishedErrors.PARENT_NOT_FOUND, "Parent job not found: " + parentId);
  }

  public static BullMQException invalidJobState(String jobId, String state) {
    return new BullMQException(
        FinishedErrors.INVALID_JOB_STATE, "Invalid job state for " + jobId + ": " + state);
  }
}
