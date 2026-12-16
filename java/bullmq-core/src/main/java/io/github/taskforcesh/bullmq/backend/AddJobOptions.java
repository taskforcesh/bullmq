package io.github.taskforcesh.bullmq.backend;

import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;

/** Options for adding a job. */
public record AddJobOptions(
    String queueName,
    String prefix,
    String name,
    String data,
    String opts,
    String jobId,
    long timestamp,
    int priority,
    long delay,
    int attempts,
    BackoffOptions backoff,
    boolean lifo,
    Object removeOnComplete,
    Object removeOnFail,
    int keepLogs,
    int stackTraceLimit,
    long sizeLimit,
    ParentOptions parent,
    DeduplicationOptions deduplication,
    String repeatJobKey,
    long prevMillis) {

  public AddJobOptions(
      String name,
      String data,
      String opts,
      String jobId,
      long timestamp,
      int priority,
      long delay,
      int attempts,
      io.github.taskforcesh.bullmq.opts.BackoffOptions backoff,
      boolean lifo,
      Object removeOnComplete,
      Object removeOnFail,
      int keepLogs,
      int stackTraceLimit,
      long sizeLimit,
      io.github.taskforcesh.bullmq.opts.ParentOptions parent,
      io.github.taskforcesh.bullmq.opts.DeduplicationOptions deduplication,
      String repeatJobKey,
      long prevMillis) {
    this(null, null, name, data, opts, jobId, timestamp, priority, delay, attempts, backoff, lifo,
        removeOnComplete, removeOnFail, keepLogs, stackTraceLimit, sizeLimit, parent, deduplication,
        repeatJobKey, prevMillis);
  }
}
