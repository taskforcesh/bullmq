package io.github.taskforcesh.bullmq.backend;

/** Options for adding parent job. */
public record AddParentJobOptions(
    String parentId,
    String parentQueue,
    String childId,
    String childQueue,
    String childName,
    String childData,
    String childOpts) {}
