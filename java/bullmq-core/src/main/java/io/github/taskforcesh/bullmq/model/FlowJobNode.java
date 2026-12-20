package io.github.taskforcesh.bullmq.model;

import java.util.List;

import io.github.taskforcesh.bullmq.Job;

/**
 * A node of a job tree returned by {@link io.github.taskforcesh.bullmq.FlowProducer}. Mirrors the
 * C# {@code FlowJobNode} structure while retaining the queue identity fields used by the existing
 * flow insertion API.
 */
public record FlowJobNode(
    String id, String queueName, String prefix, Job job, List<FlowJobNode> children) {

  public FlowJobNode {
    children = children != null ? List.copyOf(children) : List.of();
  }

  /** Legacy constructor preserving the original id/queue/prefix-only node shape. */
  public FlowJobNode(String id, String queueName, String prefix, List<FlowJobNode> children) {
    this(id, queueName, prefix, null, children);
  }

  /** Legacy constructor preserving the original id-only node shape. */
  public FlowJobNode(String id, String queueName, String prefix) {
    this(id, queueName, prefix, null, List.of());
  }

  /** Creates a node backed by a hydrated job. */
  public FlowJobNode(Job job, List<FlowJobNode> children) {
    this(
        job != null ? job.getId() : null,
        job != null ? job.getQueueName() : null,
        null,
        job,
        children);
  }

  /** Creates a leaf node backed by a hydrated job. */
  public FlowJobNode(Job job) {
    this(job, List.of());
  }
}
