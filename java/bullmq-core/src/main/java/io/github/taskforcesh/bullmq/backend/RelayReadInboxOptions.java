package io.github.taskforcesh.bullmq.backend;

/** Options for relay read inbox. */
public record RelayReadInboxOptions(String namespace, String inbox, int count) {}
