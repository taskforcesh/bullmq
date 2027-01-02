package io.github.taskforcesh.bullmq.backend;

import java.util.Map;

/** Options for moving an active job to a finished state. */
public record MoveToFinishedOptions(
    String jobId,
    boolean completed,
    String returnValue,
    String failedReason,
    String stackTrace,
    Object removeOnComplete,
    Object removeOnFail,
    boolean keepLogs,
    String parentId,
    String parentQueue,
    boolean ignoreDependencyOnFailure,
    boolean removeDependencyOnFailure,
    boolean failParentOnFailure,
    boolean continueParentOnFailure,
    String token,
    boolean fetchNext,
    int attempts,
    int attemptsMade,
    long lockDuration,
    String name,
    Map<String, Object> fieldsToUpdate,
    Object limiter) {}
