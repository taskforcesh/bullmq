package io.github.taskforcesh.bullmq.backend;

/** Options for relay register node. */
public record RelayRegisterOptions(String nodeId, String namespace, long ttl) {}
