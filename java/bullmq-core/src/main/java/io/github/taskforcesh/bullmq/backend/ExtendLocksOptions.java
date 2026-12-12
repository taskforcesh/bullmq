package io.github.taskforcesh.bullmq.backend;

import java.util.List;

/** Options for extending locks. */
public record ExtendLocksOptions(List<String> jobIds, long token, long lockDuration) {}
