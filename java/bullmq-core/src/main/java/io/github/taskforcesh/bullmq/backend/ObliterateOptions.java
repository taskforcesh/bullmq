package io.github.taskforcesh.bullmq.backend;

/** Options for obliterate. */
public record ObliterateOptions(String queueName, int count, boolean force) {

  public ObliterateOptions(String queueName, int count) {
    this(queueName, count, false);
  }
}
