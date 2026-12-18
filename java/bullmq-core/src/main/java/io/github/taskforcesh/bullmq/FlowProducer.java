package io.github.taskforcesh.bullmq;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.AddParentJobOptions;
import io.github.taskforcesh.bullmq.backend.DependencyCounts;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.RemoveChildDependencyOptions;
import io.github.taskforcesh.bullmq.backend.ReprocessJobOptions;
import io.github.taskforcesh.bullmq.model.FlowJobNode;
import io.github.taskforcesh.bullmq.model.FlowNode;
import io.github.taskforcesh.bullmq.opts.JobsOptions;

/**
 * FlowProducer for managing job dependencies (parent-child relationships). Flows are inserted in a
 * single Redis transaction: parents are created in {@code waiting-children} and children reference
 * their parent before any worker can observe them.
 */
public final class FlowProducer {

  private final IQueueBackend backend;
  private final String prefix;

  public FlowProducer(IQueueBackend backend, String prefix) {
    this.backend = backend;
    this.prefix = prefix;
  }

  /** Creates a FlowProducer with default "bull" prefix. */
  public FlowProducer(IQueueBackend backend) {
    this(backend, "bull");
  }

  public CompletionStage<String> addJob(AddJobOptions options) {
    return backend.addJob(options);
  }

  public CompletionStage<List<String>> addJobs(List<AddJobOptions> optionsList) {
    return backend.addJobs(optionsList);
  }

  public CompletionStage<Boolean> addParentJob(AddParentJobOptions options) {
    return backend.addParentJob(options);
  }

  public CompletionStage<Boolean> removeChildDependency(RemoveChildDependencyOptions options) {
    return backend.removeChildDependency(options);
  }

  public CompletionStage<Boolean> releaseParentIfNoPendingDependencies(
      String parentId, String parentQueue) {
    return backend.releaseParentIfNoPendingDependencies(parentId, parentQueue);
  }

  public CompletionStage<DependencyCounts> getDependencyCounts(String jobId) {
    return backend.getDependencyCounts(jobId);
  }

  public CompletionStage<String> reprocessJob(ReprocessJobOptions options) {
    return backend.reprocessJob(options);
  }

  public CompletionStage<String> reprocessJob(String jobId, String queueName, String newJobId) {
    return backend.reprocessJob(new ReprocessJobOptions(jobId, queueName, newJobId));
  }

  // =========================================================================
  // Atomic flows
  // =========================================================================

  /**
   * Adds a whole flow tree atomically. Each node retains its own queue name and key prefix.
   *
   * @param flow root node; nodes with children become parents in waiting-children
   * @return the created tree with allocated IDs
   */
  public CompletionStage<FlowJobNode> addFlow(FlowNode flow) {
    return backend.addFlow(flow);
  }

  /**
   * Adds a list of jobs as one atomic flow: the first job is the parent and every remaining job is
   * a child that must finish before it runs.
   */
  public CompletionStage<List<String>> addFlow(List<AddJobOptions> jobs) {
    if (jobs == null || jobs.isEmpty()) {
      return CompletableFuture.completedFuture(List.of());
    }
    var children = new ArrayList<FlowNode>();
    for (int i = 1; i < jobs.size(); i++) {
      children.add(toFlowNode(jobs.get(i), List.of()));
    }
    var root = toFlowNode(jobs.get(0), children);
    return backend.addFlow(root).thenApply(FlowProducer::flattenIds);
  }

  /**
   * Attaches children to an already existing parent in one transaction. Children are never
   * published as runnable before their parent link exists.
   */
  public CompletionStage<List<String>> addFanOutFlow(
      String parentJobId, String parentQueue, List<AddJobOptions> childJobs) {
    var nodes = new ArrayList<FlowNode>();
    for (var job : childJobs) {
      nodes.add(toFlowNode(job, List.of()));
    }
    return backend
        .addChildrenFlow(parentJobId, parentQueue, prefix, nodes)
        .thenApply(nodesResult -> nodesResult.stream().map(FlowJobNode::id).toList());
  }

  /**
   * Adds a job that waits for a set of prerequisite jobs. Those jobs are inserted as children of
   * the target job, so the target moves out of waiting-children only after all of them finish.
   */
  public CompletionStage<String> addFanInFlow(
      List<String> prerequisiteJobIds, List<String> prerequisiteQueues, AddJobOptions childJob) {
    var children = new ArrayList<FlowNode>();
    for (int i = 0; i < prerequisiteJobIds.size(); i++) {
      var queue =
          prerequisiteQueues != null && i < prerequisiteQueues.size()
              ? prerequisiteQueues.get(i)
              : backend.getQueueName();
      children.add(
          new FlowNode(
              prerequisiteJobIds.get(i),
              queue,
              "{}",
              JobsOptions.builder().jobId(prerequisiteJobIds.get(i)).build(),
              prefix));
    }
    return backend.addFlow(toFlowNode(childJob, children)).thenApply(FlowJobNode::id);
  }

  private static FlowNode toFlowNode(AddJobOptions options, List<FlowNode> children) {
    var optsBuilder =
        JobsOptions.builder()
            .timestamp(options.timestamp())
            .priority(options.priority())
            .delay(options.delay())
            .attempts(options.attempts())
            .backoff(options.backoff())
            .lifo(options.lifo())
            .removeOnComplete(options.removeOnComplete())
            .removeOnFail(options.removeOnFail())
            .keepLogs(options.keepLogs())
            .stackTraceLimit(options.stackTraceLimit())
            .sizeLimit(options.sizeLimit())
            .deduplication(options.deduplication())
            .repeatJobKey(options.repeatJobKey())
            .prevMillis(options.prevMillis())
            .jobId(
                options.jobId() != null
                    ? options.jobId()
                    : UUID.randomUUID().toString().replace("-", ""));
    if (options.parent() != null) {
      optsBuilder.parent(options.parent());
    }
    return new FlowNode(
        options.name(),
        // Keep null so flattenFlow falls back to the backend's default queue name instead of
        // producing unaddressable "prefix::key" entries.
        options.queueName(),
        options.data(),
        optsBuilder.build(),
        options.prefix() != null ? options.prefix() : null,
        children);
  }

  private static List<String> flattenIds(FlowJobNode node) {
    var ids = new ArrayList<String>();
    ids.add(node.id());
    for (var child : node.children()) {
      ids.addAll(flattenIds(child));
    }
    return ids;
  }
}
