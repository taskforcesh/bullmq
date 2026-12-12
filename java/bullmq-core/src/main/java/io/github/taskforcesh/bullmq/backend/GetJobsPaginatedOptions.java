package io.github.taskforcesh.bullmq.backend;

/** Options for getting jobs paginated. */
public record GetJobsPaginatedOptions(String[] states, int start, int count, boolean asc) {}
