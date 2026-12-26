package io.github.taskforcesh.bullmq.backend;

/** Options for reprocess job. */
public record ReprocessJobOptions(
    String jobId,
    String queueName,
    String newJobId,
    String state,
    boolean resetAttemptsMade,
    boolean resetAttemptsStarted) {

  public ReprocessJobOptions(String jobId, String queueName, String newJobId) {
    this(jobId, queueName, newJobId, "failed", false, false);
  }
}
