package io.github.taskforcesh.bullmq;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.AddParentJobOptions;
import io.github.taskforcesh.bullmq.backend.DependencyCounts;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.RemoveChildDependencyOptions;
import io.github.taskforcesh.bullmq.backend.ReprocessJobOptions;
import io.github.taskforcesh.bullmq.model.FlowJob;
import io.github.taskforcesh.bullmq.model.FlowJobNode;
import io.github.taskforcesh.bullmq.model.FlowNode;
import io.github.taskforcesh.bullmq.model.GetFlowOptions;
import io.github.taskforcesh.bullmq.model.NodeKeyParts;
import io.github.taskforcesh.bullmq.model.QueueKeys;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;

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
  // Atomic flows (M3 high-level API)
  // =========================================================================

  /**
   * Adds a flow tree using the high-level {@link FlowJob} model, validating deduplication rules
   * before any write and returning the created tree with hydrated jobs.
   *
   * @param flow root flow node
   * @return the created tree whose nodes expose {@link FlowJobNode#job()}
   */
  public CompletionStage<FlowJobNode> addFlow(FlowJob flow) {
    if (flow == null) {
      return CompletableFuture.failedFuture(new IllegalArgumentException("flow must not be null"));
    }
    try {
      boolean rootHasParent = flow.opts() != null && flow.opts().parent != null;
      validateDeduplication(flow, rootHasParent);
    } catch (RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
    BuiltFlow built = buildFlow(flow, null, null);
    return backend.addFlow(built.node()).thenApply(ignored -> built.hydrated());
  }

  /** Alias for {@link #addFlow(FlowJob)}. */
  public CompletionStage<FlowJobNode> add(FlowJob flow) {
    return addFlow(flow);
  }

  /**
   * Fetches a job tree rooted at the requested job id, recursively following dependency keys.
   *
   * @param opts root identity, depth and children cap
   * @return the tree, or {@code null} when the root job does not exist
   */
  public CompletionStage<FlowJobNode> getFlow(GetFlowOptions opts) {
    if (opts == null) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("options must not be null"));
    }
    if (opts.getMaxChildren() <= 0) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("maxChildren must be positive"));
    }
    String prefix = opts.getPrefix() != null ? opts.getPrefix() : this.prefix;
    int depth = opts.getDepth() > 0 ? opts.getDepth() : 10;
    return getFlowNode(opts.getQueueName(), prefix, opts.getId(), depth, opts.getMaxChildren());
  }

  /** Alias for {@link #getFlow(GetFlowOptions)}. */
  public CompletionStage<FlowJobNode> getFlowAsync(GetFlowOptions opts) {
    return getFlow(opts);
  }

  private CompletionStage<FlowJobNode> getFlowNode(
      String queueName, String prefix, String id, int depth, int maxChildren) {
    IQueueBackend queueBackend = backend.forQueue(queueName, prefix);
    return Job.fromId(queueBackend, queueName, id)
        .thenCompose(
            job -> {
              if (job == null) {
                return CompletableFuture.completedFuture((FlowJobNode) null);
              }
              FlowJobNode leaf = new FlowJobNode(id, queueName, prefix, job, List.of());
              int newDepth = depth - 1;
              if (newDepth <= 0) {
                return CompletableFuture.completedFuture(leaf);
              }
              return queueBackend
                  .getDependencyKeys(id, maxChildren)
                  .thenCompose(
                      keys -> {
                        if (keys == null || keys.isEmpty()) {
                          return CompletableFuture.completedFuture(leaf);
                        }
                        List<CompletableFuture<FlowJobNode>> futures = new ArrayList<>();
                        for (String key : keys) {
                          NodeKeyParts parts = queueBackend.parseNodeKey(key);
                          futures.add(
                              getFlowNode(parts.name, parts.prefix, parts.id, newDepth, maxChildren)
                                  .toCompletableFuture());
                        }
                        return CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]))
                            .thenApply(
                                ignored -> {
                                  List<FlowJobNode> children = new ArrayList<>();
                                  for (var future : futures) {
                                    FlowJobNode child = future.join();
                                    if (child != null) {
                                      children.add(child);
                                    }
                                  }
                                  return new FlowJobNode(
                                      id,
                                      queueName,
                                      prefix,
                                      job,
                                      children.isEmpty() ? List.of() : List.copyOf(children));
                                });
                      });
            });
  }

  private static void validateDeduplication(FlowJob node, boolean hasParent) {
    if (node.opts() != null) {
      Job.validateOptions(node.opts(), false);
    }
    if (node.opts() != null && node.opts().deduplication != null) {
      if (node.children() != null && !node.children().isEmpty()) {
        throw new IllegalArgumentException(
            "Deduplication cannot be used on flow nodes with children");
      }
      if (node.opts().deduplication.replace != null) {
        throw new IllegalArgumentException("Replace deduplication cannot be used in flows");
      }
      if (hasParent) {
        throw new IllegalArgumentException(
            "Deduplication cannot be used on flow nodes with a parent");
      }
    }
    if (node.children() != null) {
      for (FlowJob child : node.children()) {
        validateDeduplication(child, true);
      }
    }
  }

  private record BuiltFlow(FlowNode node, FlowJobNode hydrated) {}

  private BuiltFlow buildFlow(FlowJob flow, String parentId, String parentQueueKey) {
    String nodePrefix = flow.prefix() != null ? flow.prefix() : this.prefix;
    String nodeQueue = flow.queueName();
    JobsOptions source = flow.opts() != null ? flow.opts() : JobsOptions.builder().build();
    String id = source.jobId != null ? source.jobId : UUID.randomUUID().toString().replace("-", "");
    JobsOptions nodeOpts = withJobId(source, id);

    String ownQueueKey = new QueueKeys(nodePrefix, nodeQueue).getQualifiedName();
    Map<String, Object> parentMap = null;
    String parentKey = null;
    if (parentId != null) {
      parentMap = new LinkedHashMap<>();
      parentMap.put("id", parentId);
      parentMap.put("queueKey", parentQueueKey);
      putFlag(parentMap, "fpof", nodeOpts.failParentOnFailure);
      putFlag(parentMap, "cpof", nodeOpts.continueParentOnFailure);
      putFlag(parentMap, "idof", nodeOpts.ignoreDependencyOnFailure);
      putFlag(parentMap, "rdof", nodeOpts.removeDependencyOnFailure);
      parentKey = parentQueueKey + ":" + parentId;
    } else if (nodeOpts.parent != null) {
      ParentOptions p = nodeOpts.parent;
      String keepQueue = p.queue();
      parentMap = new LinkedHashMap<>();
      parentMap.put("id", p.id());
      parentMap.put("queueKey", keepQueue);
      putFlag(parentMap, "fpof", firstTrue(nodeOpts.failParentOnFailure, p.failParentOnFailure()));
      putFlag(
          parentMap,
          "cpof",
          firstTrue(nodeOpts.continueParentOnFailure, p.continueParentOnFailure()));
      putFlag(
          parentMap,
          "idof",
          firstTrue(nodeOpts.ignoreDependencyOnFailure, p.ignoreDependencyOnFailure()));
      putFlag(
          parentMap,
          "rdof",
          firstTrue(nodeOpts.removeDependencyOnFailure, p.removeDependencyOnFailure()));
      parentKey = keepQueue + ":" + p.id();
    }

    List<FlowNode> childNodes = new ArrayList<>();
    List<FlowJobNode> childHydrated = new ArrayList<>();
    if (flow.children() != null) {
      for (FlowJob child : flow.children()) {
        BuiltFlow built = buildFlow(child, id, ownQueueKey);
        childNodes.add(built.node());
        childHydrated.add(built.hydrated());
      }
    }

    FlowNode node =
        new FlowNode(
            flow.name(),
            nodeQueue,
            flow.data() != null ? flow.data() : "{}",
            nodeOpts,
            flow.prefix(),
            childNodes);
    Job job =
        Job.fromFlowOptions(
            backend.forQueue(nodeQueue, nodePrefix),
            nodeQueue,
            id,
            flow.name(),
            flow.data() != null ? flow.data() : "{}",
            nodeOpts,
            parentMap,
            parentKey);
    FlowJobNode hydrated =
        new FlowJobNode(
            id,
            nodeQueue,
            nodePrefix,
            job,
            childHydrated.isEmpty() ? List.of() : List.copyOf(childHydrated));
    return new BuiltFlow(node, hydrated);
  }

  private static Boolean firstTrue(Boolean a, Boolean b) {
    return Boolean.TRUE.equals(a) || Boolean.TRUE.equals(b) ? Boolean.TRUE : Boolean.FALSE;
  }

  private static void putFlag(Map<String, Object> map, String key, Boolean value) {
    if (Boolean.TRUE.equals(value)) {
      map.put(key, Boolean.TRUE);
    }
  }

  private static JobsOptions withJobId(JobsOptions o, String jobId) {
    BackoffOptions backoff = null;
    if (o.backoff instanceof BackoffOptions b) {
      backoff = b;
    }
    JobsOptions.Builder builder =
        JobsOptions.builder()
            .timestamp(o.timestamp)
            .priority(o.priority)
            .delay(o.delay)
            .attempts(o.attempts)
            .backoff(backoff != null ? backoff : o.backoff)
            .lifo(o.lifo)
            .removeOnComplete(o.removeOnComplete)
            .removeOnFail(o.removeOnFail)
            .keepLogs(o.keepLogs)
            .stackTraceLimit(o.stackTraceLimit)
            .sizeLimit(o.sizeLimit)
            .deduplication(o.deduplication)
            .failParentOnFailure(o.failParentOnFailure)
            .continueParentOnFailure(o.continueParentOnFailure)
            .ignoreDependencyOnFailure(o.ignoreDependencyOnFailure)
            .removeDependencyOnFailure(o.removeDependencyOnFailure)
            .parent(o.parent)
            .repeatJobKey(o.repeatJobKey)
            .prevMillis(o.prevMillis)
            .jobId(jobId);
    return builder.build();
  }

  // =========================================================================
  // Legacy atomic flows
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
