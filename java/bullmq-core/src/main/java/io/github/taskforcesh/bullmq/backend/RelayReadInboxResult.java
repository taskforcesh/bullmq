package io.github.taskforcesh.bullmq.backend;

import java.util.List;

/** Result for relay read inbox. */
public record RelayReadInboxResult(List<String> messages) {}
