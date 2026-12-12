package io.github.taskforcesh.bullmq.backend;

/** Options for relay publish. */
public record RelayPublishOptions(String namespace, String channel, String message) {}
