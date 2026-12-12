package io.github.taskforcesh.bullmq.backend;

/** Options for removing child dependency. */
public record RemoveChildDependencyOptions(
    String parentId, String parentQueue, String childId, String childQueue) {}
