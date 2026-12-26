package io.github.taskforcesh.bullmq.backend;

/** Options for moving stalled jobs. */
public record MoveStalledJobsOptions(
    String queueName,
    String queueQualifiedName,
    long maxStalledCount,
    long stalledInterval,
    long timestamp) {}
