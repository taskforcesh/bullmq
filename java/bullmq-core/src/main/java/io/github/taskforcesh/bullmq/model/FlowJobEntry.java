package io.github.taskforcesh.bullmq.model;

import io.github.taskforcesh.bullmq.Job;

/**
 * A single, self-describing entry in a flattened flow. Entries are ordered roots-first and a parent
 * appears before its children. Mirrors the C# {@code FlowJobEntry} structure.
 */
public record FlowJobEntry(Job job, String queueName, String prefix, boolean isParent) {}
