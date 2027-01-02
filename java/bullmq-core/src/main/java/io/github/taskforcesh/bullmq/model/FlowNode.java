package io.github.taskforcesh.bullmq.model;

import java.util.List;

import io.github.taskforcesh.bullmq.opts.JobsOptions;

/**
 * A node of a flow tree. Each node owns its queue identity so a flow can span queues and key
 * prefixes. A node with children is inserted as a parent in {@code waiting-children}.
 */
public record FlowNode(
    String name,
    String queueName,
    String data,
    JobsOptions opts,
    String prefix,
    List<FlowNode> children) {

  public FlowNode(String name, String queueName, String data, JobsOptions opts) {
    this(name, queueName, data, opts, null, List.of());
  }

  public FlowNode(String name, String queueName, String data) {
    this(name, queueName, data, JobsOptions.defaultOptions());
  }

  public FlowNode(String name, String queueName, String data, JobsOptions opts, String prefix) {
    this(name, queueName, data, opts, prefix, List.of());
  }

  public FlowNode withChildren(List<FlowNode> children) {
    return new FlowNode(name, queueName, data, opts, prefix, children);
  }
}
