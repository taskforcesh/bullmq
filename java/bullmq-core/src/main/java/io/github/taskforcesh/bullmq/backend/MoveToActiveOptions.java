package io.github.taskforcesh.bullmq.backend;

/** Options for moving to active. */
public record MoveToActiveOptions(
    String queueName,
    String queueQualifiedName,
    long timestamp,
    int maxJobs,
    long lockDuration,
    String token,
    String limiterKey,
    long rateLimitMaxJobs,
    long rateLimitWindow) {}
