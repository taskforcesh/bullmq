package io.github.taskforcesh.bullmq.model;

import java.util.List;

import io.github.taskforcesh.bullmq.opts.JobsOptions;

/**
 * A node in a flow (job tree) to be added atomically via {@link
 * io.github.taskforcesh.bullmq.FlowProducer}. Mirrors the C# {@code FlowJob} structure.
 */
public record FlowJob(
    String name,
    String queueName,
    String data,
    JobsOptions opts,
    String prefix,
    List<FlowJob> children) {

  public FlowJob {
    children = children != null ? List.copyOf(children) : List.of();
  }

  public FlowJob(String name, String queueName) {
    this(name, queueName, "{}", null, null, List.of());
  }

  public FlowJob(String name, String queueName, String data) {
    this(name, queueName, data, null, null, List.of());
  }

  public FlowJob(String name, String queueName, String data, JobsOptions opts) {
    this(name, queueName, data, opts, null, List.of());
  }

  public FlowJob(String name, String queueName, String data, JobsOptions opts, String prefix) {
    this(name, queueName, data, opts, prefix, List.of());
  }

  public FlowJob withChildren(List<FlowJob> children) {
    return new FlowJob(name, queueName, data, opts, prefix, children);
  }

  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private String name;
    private String queueName;
    private String data = "{}";
    private JobsOptions opts;
    private String prefix;
    private List<FlowJob> children = List.of();

    public Builder name(String name) {
      this.name = name;
      return this;
    }

    public Builder queueName(String queueName) {
      this.queueName = queueName;
      return this;
    }

    public Builder data(String data) {
      this.data = data;
      return this;
    }

    public Builder opts(JobsOptions opts) {
      this.opts = opts;
      return this;
    }

    public Builder prefix(String prefix) {
      this.prefix = prefix;
      return this;
    }

    public Builder children(List<FlowJob> children) {
      this.children = children;
      return this;
    }

    public FlowJob build() {
      return new FlowJob(name, queueName, data, opts, prefix, children);
    }
  }
}
