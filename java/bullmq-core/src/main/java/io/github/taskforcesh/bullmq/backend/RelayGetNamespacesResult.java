package io.github.taskforcesh.bullmq.backend;

import java.util.List;

/** Result for relay get namespaces. */
public record RelayGetNamespacesResult(List<String> namespaces) {}
