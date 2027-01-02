package io.github.taskforcesh.bullmq.backend;

/** Options for draining jobs. */
public record DrainJobsOptions(String queueName, int count) {}
