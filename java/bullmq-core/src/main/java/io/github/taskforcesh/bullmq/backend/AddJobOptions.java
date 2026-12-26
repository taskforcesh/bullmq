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
    this(
        null,
        null,
        name,
        data,
        opts,
        jobId,
        timestamp,
        priority,
        delay,
        attempts,
        backoff,
        lifo,
        removeOnComplete,
        removeOnFail,
        keepLogs,
        stackTraceLimit,
        sizeLimit,
        parent,
        deduplication,
        repeatJobKey,
        prevMillis);
  }

  /** Fluent builder used by the documented quick-start examples. */
  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private String queueName;
    private String prefix;
    private String name;
    private String data = "{}";
    private String opts;
    private String jobId;
    private long timestamp;
    private int priority;
    private long delay;
    private int attempts = 1;
    private BackoffOptions backoff;
    private boolean lifo;
    private Object removeOnComplete;
    private Object removeOnFail;
    private int keepLogs;
    private int stackTraceLimit;
    private long sizeLimit;
    private ParentOptions parent;
    private DeduplicationOptions deduplication;
    private String repeatJobKey;
    private long prevMillis;

    public Builder queueName(String value) {
      this.queueName = value;
      return this;
    }

    public Builder prefix(String value) {
      this.prefix = value;
      return this;
    }

    public Builder name(String value) {
      this.name = value;
      return this;
    }

    public Builder data(String value) {
      this.data = value;
      return this;
    }

    public Builder opts(String value) {
      this.opts = value;
      return this;
    }

    public Builder jobId(String value) {
      this.jobId = value;
      return this;
    }

    public Builder timestamp(long value) {
      this.timestamp = value;
      return this;
    }

    public Builder priority(int value) {
      this.priority = value;
      return this;
    }

    public Builder delay(long value) {
      this.delay = value;
      return this;
    }

    public Builder attempts(int value) {
      this.attempts = value;
      return this;
    }

    public Builder backoff(BackoffOptions value) {
      this.backoff = value;
      return this;
    }

    public Builder lifo(boolean value) {
      this.lifo = value;
      return this;
    }

    public Builder removeOnComplete(Object value) {
      this.removeOnComplete = value;
      return this;
    }

    public Builder removeOnFail(Object value) {
      this.removeOnFail = value;
      return this;
    }

    public Builder keepLogs(int value) {
      this.keepLogs = value;
      return this;
    }

    public Builder stackTraceLimit(int value) {
      this.stackTraceLimit = value;
      return this;
    }

    public Builder sizeLimit(long value) {
      this.sizeLimit = value;
      return this;
    }

    public Builder parent(ParentOptions value) {
      this.parent = value;
      return this;
    }

    public Builder deduplication(DeduplicationOptions value) {
      this.deduplication = value;
      return this;
    }

    public Builder repeatJobKey(String value) {
      this.repeatJobKey = value;
      return this;
    }

    public Builder prevMillis(long value) {
      this.prevMillis = value;
      return this;
    }

    public AddJobOptions build() {
      return new AddJobOptions(
          queueName,
          prefix,
          name,
          data,
          opts,
          jobId,
          timestamp,
          priority,
          delay,
          attempts,
          backoff,
          lifo,
          removeOnComplete,
          removeOnFail,
          keepLogs,
          stackTraceLimit,
          sizeLimit,
          parent,
          deduplication,
          repeatJobKey,
          prevMillis);
    }
  }
}
