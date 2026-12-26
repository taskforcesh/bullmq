package io.github.taskforcesh.bullmq.backend;

/** Counts of a parent job's children per state, matching the reference runtimes. */
public record DependencyCounts(long processed, long unprocessed, long ignored, long failed) {}
