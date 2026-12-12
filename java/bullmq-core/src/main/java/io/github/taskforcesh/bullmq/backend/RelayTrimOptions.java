package io.github.taskforcesh.bullmq.backend;

/** Options for relay trim. */
public record RelayTrimOptions(String namespace, String inbox, int count) {}
