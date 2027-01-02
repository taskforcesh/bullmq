package io.github.taskforcesh.bullmq.backend;

import java.util.Map;

/**
 * Options for {@code moveToDelayed-11.lua}. The owning token is mandatory: the script releases the
 * lock before moving the job to the delayed set.
 */
public record MoveToDelayedOptions(
    String jobId,
    long timestamp,
    long delay,
    String token,
    boolean skipAttempt,
    Map<String, Object> fieldsToUpdate,
    boolean fetchNext,
    long lockDuration,
    String name,
    Object limiter) {}
