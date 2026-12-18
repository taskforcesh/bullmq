package io.github.taskforcesh.bullmq.backend;

/** Options for removing jobs. */
public record RemoveJobsOptions(String queueName, int count, String state, long timestamp) {}
