package io.github.taskforcesh.bullmq.backend;

/** Options for upserting job scheduler. */
public record UpsertJobSchedulerOptions(
    String schedulerId,
    String name,
    String data,
    String opts,
    String repeat,
    long nextMillis,
    long prevMillis,
    int tzOffset) {}
