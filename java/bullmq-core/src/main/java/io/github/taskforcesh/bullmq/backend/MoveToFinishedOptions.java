package io.github.taskforcesh.bullmq.backend;

/** Options for moving job to finished. */
public record MoveToFinishedOptions(
    String jobId,
    boolean completed,
    String returnValue,
    String failedReason,
    String stackTrace,
    boolean removeOnComplete,
    boolean removeOnFail,
    boolean keepLogs,
    String parentId,
    String parentQueue,
    boolean ignoreDependencyOnFailure,
    boolean removeDependencyOnFailure,
    boolean failParentOnFailure,
    boolean continueParentOnFailure) {}
