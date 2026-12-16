package io.github.taskforcesh.bullmq.backend;

import java.util.List;

/** Options for extending the locks of several active jobs. */
public record ExtendLocksOptions(List<String> jobIds, List<String> tokens, long lockDuration) {}
