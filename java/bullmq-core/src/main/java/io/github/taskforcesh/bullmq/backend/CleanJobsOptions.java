package io.github.taskforcesh.bullmq.backend;

/** Options for cleaning jobs. */
public record CleanJobsOptions(
    String queueName, int graceTime, int limit, String state, long timestamp) {}
