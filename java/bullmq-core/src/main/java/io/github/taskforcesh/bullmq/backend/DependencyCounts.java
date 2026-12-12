package io.github.taskforcesh.bullmq.backend;

/** Result for dependency counts. */
public record DependencyCounts(long dependencies, long dependents) {}
