package io.github.taskforcesh.bullmq.backend;

/** Options for changing delay. */
public record ChangeDelayOptions(String jobId, long delay) {}
