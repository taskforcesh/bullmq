package io.github.taskforcesh.bullmq.backend;

/** Result for job counts. */
public record JobCounts(
    long waiting, long active, long completed, long failed, long delayed, long paused) {}
