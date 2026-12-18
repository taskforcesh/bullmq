package io.github.taskforcesh.bullmq.backend;

import java.util.List;

/** Options for relay ack. */
public record RelayAckOptions(String namespace, String inbox, List<String> ids) {}
