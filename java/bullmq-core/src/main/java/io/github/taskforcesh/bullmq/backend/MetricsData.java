package io.github.taskforcesh.bullmq.backend;

/** Result for metrics. */
public record MetricsData(
    long jobsAdded,
    long jobsCompleted,
    long jobsFailed,
    long jobsDelayed,
    long jobsWaiting,
    long jobsActive) {}
