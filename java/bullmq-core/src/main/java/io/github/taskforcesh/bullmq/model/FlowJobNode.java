package io.github.taskforcesh.bullmq.model;

import java.util.List;

/** A node of an atomically inserted flow, including the queue identity used for its Redis keys. */
public record FlowJobNode(String id, String queueName, String prefix, List<FlowJobNode> children) {

  public FlowJobNode(String id, String queueName, String prefix) {
    this(id, queueName, prefix, List.of());
  }
}
