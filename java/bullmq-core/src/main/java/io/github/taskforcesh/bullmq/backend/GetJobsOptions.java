package io.github.taskforcesh.bullmq.backend;

/** Options for getting jobs. */
public record GetJobsOptions(String[] states, int start, int end, boolean asc) {}
