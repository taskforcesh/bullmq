package io.github.taskforcesh.bullmq.backend;

/** Options for reprocess job. */
public record ReprocessJobOptions(String jobId, String queueName, String newJobId) {}
