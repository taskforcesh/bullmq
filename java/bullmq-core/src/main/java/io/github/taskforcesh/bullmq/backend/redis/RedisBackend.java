package io.github.taskforcesh.bullmq.backend.redis;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.taskforcesh.bullmq.backend.AddJobOptions;
import io.github.taskforcesh.bullmq.backend.AddParentJobOptions;
import io.github.taskforcesh.bullmq.backend.CleanJobsOptions;
import io.github.taskforcesh.bullmq.backend.DependencyCounts;
import io.github.taskforcesh.bullmq.backend.DrainJobsOptions;
import io.github.taskforcesh.bullmq.backend.ExtendLocksOptions;
import io.github.taskforcesh.bullmq.backend.GetJobsOptions;
import io.github.taskforcesh.bullmq.backend.GetJobsPaginatedOptions;
import io.github.taskforcesh.bullmq.backend.IQueueBackend;
import io.github.taskforcesh.bullmq.backend.JobCounts;
import io.github.taskforcesh.bullmq.backend.MetricsData;
import io.github.taskforcesh.bullmq.backend.MoveStalledJobsOptions;
import io.github.taskforcesh.bullmq.backend.MoveToActiveOptions;
import io.github.taskforcesh.bullmq.backend.MoveToDelayedOptions;
import io.github.taskforcesh.bullmq.backend.MoveToFinishedOptions;
import io.github.taskforcesh.bullmq.backend.ObliterateOptions;
import io.github.taskforcesh.bullmq.backend.RelayAckOptions;
import io.github.taskforcesh.bullmq.backend.RelayAckResult;
import io.github.taskforcesh.bullmq.backend.RelayDeleteRetainedOptions;
import io.github.taskforcesh.bullmq.backend.RelayDeleteRetainedResult;
import io.github.taskforcesh.bullmq.backend.RelayGetNamespacesResult;
import io.github.taskforcesh.bullmq.backend.RelayGetOptions;
import io.github.taskforcesh.bullmq.backend.RelayGetResult;
import io.github.taskforcesh.bullmq.backend.RelayHeartbeatOptions;
import io.github.taskforcesh.bullmq.backend.RelayHeartbeatResult;
import io.github.taskforcesh.bullmq.backend.RelayPublishOptions;
import io.github.taskforcesh.bullmq.backend.RelayPublishResult;
import io.github.taskforcesh.bullmq.backend.RelayReadInboxOptions;
import io.github.taskforcesh.bullmq.backend.RelayReadInboxResult;
import io.github.taskforcesh.bullmq.backend.RelayRegisterOptions;
import io.github.taskforcesh.bullmq.backend.RelayRegisterResult;
import io.github.taskforcesh.bullmq.backend.RelayRemoveEndpointOptions;
import io.github.taskforcesh.bullmq.backend.RelayRemoveEndpointResult;
import io.github.taskforcesh.bullmq.backend.RelaySubscribeOptions;
import io.github.taskforcesh.bullmq.backend.RelaySubscribeResult;
import io.github.taskforcesh.bullmq.backend.RelaySweepOptions;
import io.github.taskforcesh.bullmq.backend.RelaySweepResult;
import io.github.taskforcesh.bullmq.backend.RelayTouchOptions;
import io.github.taskforcesh.bullmq.backend.RelayTouchResult;
import io.github.taskforcesh.bullmq.backend.RelayTrimOptions;
import io.github.taskforcesh.bullmq.backend.RelayTrimResult;
import io.github.taskforcesh.bullmq.backend.RelayUnregisterResult;
import io.github.taskforcesh.bullmq.backend.RemoveChildDependencyOptions;
import io.github.taskforcesh.bullmq.backend.RemoveJobsOptions;
import io.github.taskforcesh.bullmq.backend.ReprocessJobOptions;
import io.github.taskforcesh.bullmq.backend.UpsertJobSchedulerOptions;
import io.github.taskforcesh.bullmq.model.FlowJobNode;
import io.github.taskforcesh.bullmq.model.FlowNode;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.model.MarkerResult;
import io.github.taskforcesh.bullmq.model.MoveToFinishedResult;
import io.github.taskforcesh.bullmq.model.NextJobData;
import io.github.taskforcesh.bullmq.model.NodeKeyParts;
import io.github.taskforcesh.bullmq.model.QueueKeys;
import io.github.taskforcesh.bullmq.model.SchedulerData;
import io.github.taskforcesh.bullmq.model.SchedulerResult;
import io.github.taskforcesh.bullmq.opts.BackoffOptions;
import io.github.taskforcesh.bullmq.opts.DeduplicationOptions;
import io.github.taskforcesh.bullmq.opts.JobsOptions;
import io.github.taskforcesh.bullmq.opts.ParentOptions;
import io.github.taskforcesh.bullmq.serialization.JsonSerializer;
import io.github.taskforcesh.bullmq.serialization.MessagePackSerializer;
import io.github.taskforcesh.bullmq.serialization.OptsCodec;

/**
 * Redis backend implementation using Lettuce and Lua scripts. All operations delegate to Lua
 * scripts for atomicity.
 */
public final class RedisBackend implements IQueueBackend {

  private final RedisConnection connection;
  private final LuaScriptRegistry registry;
  private final LettuceScriptExecutor executor;
  private final String queueName;
  private final String prefix;
  private final QueueKeys keys;
  private final OptsCodec optsCodec;
  private final JsonSerializer jsonSerializer;
  private final MessagePackSerializer msgPackSerializer;

  public RedisBackend(
      RedisConnection connection,
      LuaScriptRegistry registry,
      LettuceScriptExecutor executor,
      String queueName,
      String prefix) {
    this.connection = connection;
    this.registry = registry;
    this.executor = executor;
    this.queueName = queueName;
    this.prefix = prefix;
    this.keys = new QueueKeys(prefix, queueName);
    this.optsCodec = new OptsCodec();
    this.jsonSerializer = new JsonSerializer();
    this.msgPackSerializer = new MessagePackSerializer();
  }

  @Override
  public void connect() {
    connection.connect();
  }

  @Override
  public void connectBlocking() {
    connection.connectBlocking();
  }

  @Override
  public io.lettuce.core.api.StatefulConnection<byte[], byte[]> getBlockingConnection() {
    return connection.blockingConnection();
  }

  /**
   * Gets the underlying RedisConnection for advanced operations.
   *
   * @return RedisConnection instance
   */
  public RedisConnection getConnection() {
    return connection;
  }

  @Override
  public void waitUntilReady(Duration timeout, Duration interval) {
    connection.waitUntilReady(timeout, interval);
  }

  @Override
  public boolean ping() {
    return connection.ping();
  }

  @Override
  public void close() {
    connection.close();
  }

  @Override
  public String getQualifiedName() {
    return keys.getQualifiedName();
  }

  @Override
  public QueueKeys getKeys() {
    return keys;
  }

  @Override
  public IQueueBackend forQueue(String queueName, String queuePrefix) {
    return new RedisBackend(
        connection, registry, executor, queueName, queuePrefix != null ? queuePrefix : prefix);
  }

  @Override
  public NodeKeyParts parseNodeKey(String key) {
    if (key == null) {
      return new NodeKeyParts("", "", "");
    }
    int lastColon = key.lastIndexOf(':');
    int prevColon = lastColon > 0 ? key.lastIndexOf(':', lastColon - 1) : -1;
    if (lastColon == -1 || prevColon == -1) {
      String[] parts = key.split(":", -1);
      return new NodeKeyParts(
          parts.length > 0 ? parts[0] : "",
          parts.length > 1 ? parts[1] : "",
          parts.length > 2 ? parts[2] : "");
    }
    return new NodeKeyParts(
        key.substring(0, prevColon),
        key.substring(prevColon + 1, lastColon),
        key.substring(lastColon + 1));
  }

  // =========================================================================
  // Job Operations
  // =========================================================================

  @Override
  public CompletionStage<String> addJob(AddJobOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var prepared = prepareAddJob(options, false, false);
          var result = executor.evalShaRaw(prepared.scriptName, prepared.keys, prepared.args);
          if (result instanceof Number n && n.longValue() < 0) {
            throw new IllegalStateException(
                "addJob failed with code " + n.longValue() + " for job " + options.jobId());
          }
          return toStringSafe(result);
        });
  }

  /**
   * Adds a complete flow in one MULTI/EXEC. Each node keeps its own queue identity, IDs are
   * allocated before insertion and children reference an existing parent through parent options.
   */
  @Override
  public CompletionStage<FlowJobNode> addFlow(FlowNode flow) {
    return CompletableFuture.supplyAsync(
        () -> {
          var entries = new ArrayList<FlowEntry>();
          var tree = flattenFlow(flow, null, entries);
          if (!entries.isEmpty()) {
            executeFlowEntries(entries);
          }
          return tree;
        });
  }

  @Override
  public CompletionStage<List<FlowJobNode>> addChildrenFlow(
      String parentId, String parentQueue, String prefix, List<FlowNode> children) {
    return CompletableFuture.supplyAsync(
        () -> {
          var nodePrefix = prefix != null ? prefix : this.prefix;
          var parentKeys = new QueueKeys(nodePrefix, parentQueue);
          var parent =
              new FlowParent(
                  parentId, parentKeys.getQualifiedName(), parentKeys.getJobKey(parentId));
          var entries = new ArrayList<FlowEntry>();
          var nodes = new ArrayList<FlowJobNode>();
          for (var child : children) {
            nodes.add(flattenFlow(child, parent, entries));
          }
          if (!entries.isEmpty()) {
            executeFlowEntries(entries);
          }
          return nodes;
        });
  }

  private void executeFlowEntries(List<FlowEntry> entries) {
    var standalone = connection.standaloneCommandConnection();
    if (standalone == null) {
      // Clusters cannot transaction across queues; execute root-first sequentially so parents
      // still exist when their children are inserted.
      for (var entry : entries) {
        executeFlowEntry(entry);
      }
      return;
    }

    try {
      var async = standalone.async();
      async.multi();
      var futures = new ArrayList<io.lettuce.core.RedisFuture<Object>>();
      for (var entry : entries) {
        var script = registry.require(entry.prepared.scriptName);
        futures.add(
            async.eval(
                script.content,
                io.lettuce.core.ScriptOutputType.VALUE,
                entry.prepared.keys.toArray(new byte[0][]),
                entry.prepared.args.toArray(new byte[0][])));
      }
      for (var parent : uniqueParents(entries)) {
        var release = registry.require("releaseParentIfNoPendingDependencies");
        var parentKey = parent.parentKey().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        futures.add(
            async.eval(
                release.content,
                io.lettuce.core.ScriptOutputType.VALUE,
                new byte[][] {parentKey, (parent.parentKey() + ":dependencies").getBytes()},
                new byte[][] {
                  parent.parentQueueKey().getBytes(),
                  parent.parentId().getBytes(),
                  String.valueOf(parent.timestamp()).getBytes()
                }));
      }
      var txResult = async.exec().get();
      if (txResult == null || txResult.wasDiscarded() || txResult.wasRolledBack()) {
        throw new IllegalStateException("addFlow transaction was not committed");
      }
      for (var future : futures) {
        validateAddResult(future.get());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("addFlow interrupted", e);
    } catch (java.util.concurrent.ExecutionException e) {
      throw new IllegalStateException("addFlow transaction failed", e);
    }
  }

  private void executeFlowEntry(FlowEntry entry) {
    var result =
        executor.evalShaRaw(entry.prepared.scriptName, entry.prepared.keys, entry.prepared.args);
    validateAddResult(result);
  }

  private void validateAddResult(Object result) {
    if (result instanceof Number n && n.longValue() < 0) {
      throw new IllegalStateException("addFlow failed with code " + n.longValue());
    }
  }

  private List<FlowEntry> uniqueParents(List<FlowEntry> entries) {
    var seen = new java.util.LinkedHashSet<String>();
    var result = new ArrayList<FlowEntry>();
    for (var entry : entries) {
      if (entry.parentKey() != null && seen.add(entry.parentKey())) {
        result.add(entry);
      }
    }
    return result;
  }

  private record PreparedAddJob(String scriptName, List<byte[]> keys, List<byte[]> args) {}

  private record FlowEntry(
      PreparedAddJob prepared,
      String parentKey,
      String parentQueueKey,
      String parentId,
      long timestamp) {}

  private record FlowParent(String id, String queueKey, String key) {}

  private FlowJobNode flattenFlow(FlowNode node, FlowParent parent, List<FlowEntry> entries) {
    var nodePrefix = node.prefix() != null ? node.prefix() : prefix;
    var nodeQueue = node.queueName() != null ? node.queueName() : queueName;
    var opts = node.opts() != null ? node.opts() : JobsOptions.defaultOptions();
    var id = opts.jobId != null ? opts.jobId : UUID.randomUUID().toString().replace("-", "");
    var timestamp = opts.timestamp != null ? opts.timestamp : System.currentTimeMillis();

    ParentOptions parentOpts = null;
    if (parent != null) {
      parentOpts =
          ParentOptions.builder()
              .id(parent.id())
              .queue(parent.queueKey())
              .failParentOnFailure(opts.failParentOnFailure)
              .continueParentOnFailure(opts.continueParentOnFailure)
              .ignoreDependencyOnFailure(opts.ignoreDependencyOnFailure)
              .removeDependencyOnFailure(opts.removeDependencyOnFailure)
              .build();
    } else if (opts.parent != null) {
      parentOpts = opts.parent;
    }

    var addOptions =
        new AddJobOptions(
            nodeQueue,
            nodePrefix,
            node.name(),
            node.data(),
            null,
            id,
            timestamp,
            opts.priority != null ? opts.priority : 0,
            opts.delay != null ? opts.delay : 0,
            opts.attempts != null ? opts.attempts : 1,
            toBackoff(opts.backoff),
            opts.lifo != null ? opts.lifo : false,
            opts.removeOnComplete != null ? opts.removeOnComplete : false,
            opts.removeOnFail != null ? opts.removeOnFail : false,
            opts.keepLogs != null ? opts.keepLogs : 0,
            opts.stackTraceLimit != null ? opts.stackTraceLimit : 0,
            opts.sizeLimit != null ? opts.sizeLimit : 0,
            parentOpts,
            opts.deduplication,
            opts.repeatJobKey,
            opts.prevMillis != null ? opts.prevMillis : 0);

    boolean hasChildren = node.children() != null && !node.children().isEmpty();
    entries.add(
        new FlowEntry(
            prepareAddJob(addOptions, true, hasChildren),
            parent != null ? parent.key() : null,
            parent != null ? parent.queueKey() : null,
            parent != null ? parent.id() : null,
            timestamp));

    var ownKeys = new QueueKeys(nodePrefix, nodeQueue);
    var currentParent = new FlowParent(id, ownKeys.getQualifiedName(), ownKeys.getJobKey(id));
    var children = new ArrayList<FlowJobNode>();
    if (hasChildren) {
      for (var child : node.children()) {
        children.add(flattenFlow(child, currentParent, entries));
      }
    }
    return new FlowJobNode(id, nodeQueue, nodePrefix, children);
  }

  private static BackoffOptions toBackoff(Object backoff) {
    if (backoff instanceof BackoffOptions b) {
      return b;
    }
    if (backoff instanceof Number n) {
      return BackoffOptions.fixed(n.longValue());
    }
    return null;
  }

  private PreparedAddJob prepareAddJob(
      AddJobOptions options, boolean deferParentRelease, boolean isParent) {
    var nodePrefix = options.prefix() != null ? options.prefix() : prefix;
    var nodeQueue = options.queueName() != null ? options.queueName() : queueName;
    var nodeKeys = new QueueKeys(nodePrefix, nodeQueue);
    var jobId = options.jobId() != null ? options.jobId() : "";
    var timestamp = options.timestamp() > 0 ? options.timestamp() : System.currentTimeMillis();

    String scriptName;
    List<String> keyList;
    if (isParent) {
      scriptName = "addParentJob";
      keyList =
          List.of(
              nodeKeys.getMetaKey(),
              nodeKeys.getIdKey(),
              nodeKeys.getDelayedKey(),
              nodeKeys.getWaitingChildrenKey(),
              nodeKeys.getCompletedKey(),
              nodeKeys.getEventsKey());
    } else if (options.delay() > 0) {
      scriptName = "addDelayedJob";
      keyList =
          List.of(
              nodeKeys.getMarkerKey(),
              nodeKeys.getMetaKey(),
              nodeKeys.getIdKey(),
              nodeKeys.getDelayedKey(),
              nodeKeys.getCompletedKey(),
              nodeKeys.getEventsKey());
    } else if (options.priority() > 0) {
      scriptName = "addPrioritizedJob";
      keyList =
          List.of(
              nodeKeys.getMarkerKey(),
              nodeKeys.getMetaKey(),
              nodeKeys.getIdKey(),
              nodeKeys.getPrioritizedKey(),
              nodeKeys.getDelayedKey(),
              nodeKeys.getCompletedKey(),
              nodeKeys.getActiveKey(),
              nodeKeys.getEventsKey(),
              nodeKeys.getPriorityCounterKey());
    } else {
      scriptName = "addStandardJob";
      keyList =
          List.of(
              nodeKeys.getWaitKey(),
              nodeKeys.getPausedKey(),
              nodeKeys.getMetaKey(),
              nodeKeys.getIdKey(),
              nodeKeys.getCompletedKey(),
              nodeKeys.getDelayedKey(),
              nodeKeys.getActiveKey(),
              nodeKeys.getEventsKey(),
              nodeKeys.getMarkerKey());
    }

    var argsArray = new ArrayList<Object>();
    argsArray.add(nodeKeys.getBaseKey());
    argsArray.add(jobId);
    argsArray.add(options.name());
    argsArray.add(timestamp);

    String parentKey = null;
    String parentDependenciesKey = null;
    Map<String, Object> parentObj = null;
    if (options.parent() != null) {
      String parentQualified;
      if (options.parent().queue().contains(":")) {
        // Flow nodes store the parent's fully qualified queue name (prefix:queue).
        parentQualified = options.parent().queue();
      } else {
        parentQualified = new QueueKeys(nodePrefix, options.parent().queue()).getQualifiedName();
      }
      parentKey = parentQualified + ":" + options.parent().id();
      parentDependenciesKey = parentKey + ":dependencies";
      parentObj = new LinkedHashMap<>();
      parentObj.put("id", options.parent().id());
      parentObj.put("queueKey", parentQualified);
      putIfTrue(parentObj, "fpof", options.parent().failParentOnFailure());
      putIfTrue(parentObj, "cpof", options.parent().continueParentOnFailure());
      putIfTrue(parentObj, "idof", options.parent().ignoreDependencyOnFailure());
      putIfTrue(parentObj, "rdof", options.parent().removeDependencyOnFailure());
    }
    argsArray.add(parentKey);
    argsArray.add(parentDependenciesKey);
    argsArray.add(parentObj);
    argsArray.add(options.repeatJobKey());
    argsArray.add(
        options.deduplication() != null
            ? nodeKeys.getDeduplicationKey(options.deduplication().id())
            : null);
    argsArray.add(deferParentRelease ? 1 : null);

    var argsList = new ArrayList<byte[]>();
    argsList.add(msgPackSerializer.serialize(argsArray));
    argsList.add(options.data().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    argsList.add(serializeOpts(options));
    return new PreparedAddJob(
        scriptName, keyList.stream().map(s -> s.getBytes()).toList(), argsList);
  }

  private static void putIfTrue(Map<String, Object> map, String key, Boolean value) {
    if (Boolean.TRUE.equals(value)) {
      map.put(key, true);
    }
  }

  @Override
  public CompletionStage<List<String>> addJobs(List<AddJobOptions> optionsList) {
    return CompletableFuture.supplyAsync(
        () -> {
          return optionsList.stream().map(this::addJobSync).collect(Collectors.toList());
        });
  }

  private String addJobSync(AddJobOptions options) {
    var future = addJob(options);
    return future.toCompletableFuture().join();
  }

  @Override
  public CompletionStage<JobData> getJob(String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var result = connection.hashes().hgetall(keys.getJobKey(jobId).getBytes());
          return parseJobDataFromMap(jobId, result);
        });
  }

  private JobData parseJobDataFromMap(String jobId, Map<byte[], byte[]> map) {
    if (map == null || map.isEmpty()) {
      return null;
    }
    var stringMap = new java.util.HashMap<String, String>();
    for (var entry : map.entrySet()) {
      stringMap.put(new String(entry.getKey()), new String(entry.getValue()));
    }
    return parseJobData(jobId, stringMap);
  }

  @Override
  public CompletionStage<List<JobData>> getJobs(List<String> jobIds) {
    return CompletableFuture.supplyAsync(
        () -> {
          var result = new ArrayList<JobData>(jobIds.size());
          for (var jobId : jobIds) {
            var job =
                parseJobDataFromMap(
                    jobId, connection.hashes().hgetall(keys.getJobKey(jobId).getBytes()));
            if (job != null) {
              result.add(job);
            }
          }
          return result;
        });
  }

  @Override
  public CompletionStage<JobData> getJobFromAnyState(String jobId) {
    return getJobFromAnyStateRaw(jobId);
  }

  @Override
  public CompletionStage<JobData> getJobFromAnyStateRaw(String jobId) {
    // Job hashes live under a single, deterministic key, so looking the job up by id
    // is equivalent to searching every state.
    return getJob(jobId);
  }

  @Override
  public CompletionStage<JobData> getJobFromAnyStateRawWithMetadata(String jobId) {
    return getJobFromAnyStateRaw(jobId); // Same for now
  }

  @Override
  public CompletionStage<Boolean> updateJobData(String jobId, String data) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("updateData");
          var result =
              executor.evalShaInteger(
                  script.name,
                  List.of(keys.getJobKey(jobId).getBytes()),
                  List.of(data.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
          return result == 0L;
        });
  }

  @Override
  public CompletionStage<Boolean> updateJobProgress(String jobId, Object progress) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("updateProgress");
          var progressStr = progress instanceof String s ? s : jsonSerializer.serialize(progress);
          var result =
              executor.evalShaInteger(
                  script.name,
                  List.of(
                      keys.getJobKey(jobId).getBytes(),
                      keys.getEventsKey().getBytes(),
                      keys.getMetaKey().getBytes()),
                  List.of(
                      jobId.getBytes(),
                      progressStr.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
          return result == 0L;
        });
  }

  @Override
  public CompletionStage<Boolean> changeJobPriority(String jobId, int priority) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("changePriority");
          // KEYS: wait, paused, meta, prioritized, active, pc, marker
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getPausedKey().getBytes(),
                  keys.getMetaKey().getBytes(),
                  keys.getPrioritizedKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getPriorityCounterKey().getBytes(),
                  keys.getMarkerKey().getBytes());
          // ARGV: priority, prefix(base), jobId, lifo
          var argsList =
              List.of(
                  String.valueOf(priority).getBytes(),
                  keys.getBaseKey().getBytes(),
                  jobId.getBytes(),
                  "0".getBytes());
          var result = executor.evalShaInteger(script.name, keysList, argsList);
          return result == 0L;
        });
  }

  @Override
  public CompletionStage<Boolean> promoteJob(String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("promote");
          // KEYS: delayed, wait, paused, meta, prioritized, active, pc, event stream, marker
          var keysList =
              List.of(
                  keys.getDelayedKey().getBytes(),
                  keys.getWaitKey().getBytes(),
                  keys.getPausedKey().getBytes(),
                  keys.getMetaKey().getBytes(),
                  keys.getPrioritizedKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getPriorityCounterKey().getBytes(),
                  keys.getEventsKey().getBytes(),
                  keys.getMarkerKey().getBytes());
          // ARGV: prefix(base), jobId
          var argsList = List.of(keys.getBaseKey().getBytes(), jobId.getBytes());
          var result = executor.evalShaInteger(script.name, keysList, argsList);
          return result == 0L;
        });
  }

  @Override
  public CompletionStage<Boolean> retryJob(String jobId, String queueName, int maxJobs) {
    return CompletableFuture.supplyAsync(
        () -> {
          // retryJob-11.lua retries a locked active job and requires its acquisition token;
          // finished-job retries use reprocessJob-9.lua instead.
          var script = registry.require("reprocessJob");
          var keysList =
              List.of(
                  keys.getJobKey(jobId).getBytes(),
                  keys.getEventsKey().getBytes(),
                  keys.getFailedKey().getBytes(),
                  keys.getWaitKey().getBytes(),
                  keys.getMetaKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getMarkerKey().getBytes(),
                  keys.getPrioritizedKey().getBytes(),
                  keys.getPriorityCounterKey().getBytes());
          var argsList =
              List.of(
                  jobId.getBytes(),
                  "LPUSH".getBytes(),
                  "failedReason".getBytes(),
                  "failed".getBytes(),
                  "1".getBytes(),
                  "1".getBytes());
          var result = executor.evalShaInteger(script.name, keysList, argsList);
          return result == 1L;
        });
  }

  @Override
  public CompletionStage<Long> moveJobFromActiveToWait(String jobId, String token) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveJobFromActiveToWait");
          var keyList =
              List.of(
                  keys.getActiveKey(),
                  keys.getWaitKey(),
                  keys.getStalledKey(),
                  keys.getPausedKey(),
                  keys.getMetaKey(),
                  keys.getLimiterKey(),
                  keys.getPrioritizedKey(),
                  keys.getMarkerKey(),
                  keys.getEventsKey());
          var args =
              List.of(
                  bytes(jobId), bytes(token != null ? token : "0"), bytes(keys.getJobKey(jobId)));
          return executor.evalShaInteger(
              script.name, keyList.stream().map(key -> bytes(key)).toList(), args);
        });
  }

  @Override
  public CompletionStage<Boolean> retryActiveJob(
      String jobId, boolean lifo, String token, String failedReason, String stackTrace) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("retryJob");
          var keyList =
              List.of(
                  keys.getActiveKey(),
                  keys.getWaitKey(),
                  keys.getPausedKey(),
                  keys.getJobKey(jobId),
                  keys.getMetaKey(),
                  keys.getEventsKey(),
                  keys.getDelayedKey(),
                  keys.getPrioritizedKey(),
                  keys.getPriorityCounterKey(),
                  keys.getMarkerKey(),
                  keys.getStalledKey());
          Map<String, Object> fields = new LinkedHashMap<>();
          if (failedReason != null) fields.put("failedReason", failedReason);
          if (stackTrace != null) fields.put("stacktrace", stackTrace);
          var args =
              List.of(
                  bytes(keys.getBaseKey()),
                  bytes(String.valueOf(System.currentTimeMillis())),
                  bytes(lifo ? "RPUSH" : "LPUSH"),
                  bytes(jobId),
                  bytes(token != null ? token : "0"),
                  serializeFieldsToUpdate(fields));
          long result =
              executor.evalShaInteger(
                  script.name, keyList.stream().map(key -> bytes(key)).toList(), args);
          if (result < 0) {
            throw finishedError((int) result, jobId, "retryJob", "active");
          }
          return true;
        });
  }

  @Override
  public CompletionStage<MoveToFinishedResult> moveToFinished(MoveToFinishedOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveToFinished");
          String target = options.completed() ? "completed" : "failed";
          long timestamp = System.currentTimeMillis();

          // KEYS: wait, active, prioritized, events, stalled, limiter, delayed, paused, meta, pc,
          // target, job, metrics, marker
          var keyList =
              List.of(
                  keys.getWaitKey(),
                  keys.getActiveKey(),
                  keys.getPrioritizedKey(),
                  keys.getEventsKey(),
                  keys.getStalledKey(),
                  keys.getLimiterKey(),
                  keys.getDelayedKey(),
                  keys.getPausedKey(),
                  keys.getMetaKey(),
                  keys.getPriorityCounterKey(),
                  keys.getStateKey(target),
                  keys.getJobKey(options.jobId()),
                  keys.getMetricsKey(target),
                  keys.getMarkerKey());

          Map<String, Object> packed = new LinkedHashMap<>();
          packed.put("token", options.token() != null ? options.token() : "0");
          packed.put("name", options.name() != null ? options.name() : "bull");
          packed.put(
              "keepJobs",
              keepJobs(options.completed() ? options.removeOnComplete() : options.removeOnFail()));
          putIfNotNull(packed, "limiter", options.limiter());
          packed.put("lockDuration", options.lockDuration() > 0 ? options.lockDuration() : 30000L);
          packed.put("attempts", options.attempts());
          packed.put("attemptsMade", options.attemptsMade());
          packed.put("maxMetricsSize", "");
          packed.put("fpof", options.failParentOnFailure());
          packed.put("cpof", options.continueParentOnFailure());
          packed.put("idof", options.ignoreDependencyOnFailure());
          packed.put("rdof", options.removeDependencyOnFailure());

          String propVal = options.completed() ? "returnvalue" : "failedReason";
          String value =
              options.completed()
                  ? nullToEmpty(options.returnValue())
                  : nullToEmpty(options.failedReason());

          // ARGV: jobId, timestamp, msgProperty, value, target, fetchNext, prefix, opts, fields?
          var args = new ArrayList<byte[]>();
          args.add(bytes(options.jobId()));
          args.add(bytes(String.valueOf(timestamp)));
          args.add(bytes(propVal));
          args.add(bytes(value));
          args.add(bytes(target));
          args.add(bytes(options.fetchNext() ? "1" : ""));
          args.add(bytes(keys.getBaseKey()));
          args.add(msgPackSerializer.serialize(packed));

          Map<String, Object> fields = new LinkedHashMap<>();
          if (!options.completed()) {
            fields.put("failedReason", nullToEmpty(options.failedReason()));
          }
          if (options.fieldsToUpdate() != null) {
            fields.putAll(options.fieldsToUpdate());
          }
          if (!fields.isEmpty()) {
            args.add(serializeFieldsToUpdate(fields));
          }

          var result =
              executor.evalShaRawFull(
                  script.name, keyList.stream().map(key -> bytes(key)).toList(), args);
          return parseMoveToFinishedResult(result, timestamp);
        });
  }

  @Override
  public CompletionStage<Boolean> removeJob(String jobId, boolean removeChildren) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeJob");
          // KEYS: jobKey, repeat
          var keysList = List.of(keys.getJobKey(jobId).getBytes(), keys.getRepeatKey().getBytes());
          // ARGV: jobId, removeChildren, prefix(base)
          var argsList =
              List.of(
                  jobId.getBytes(),
                  removeChildren ? "1".getBytes() : "0".getBytes(),
                  keys.getBaseKey().getBytes());
          var result = executor.evalShaInteger(script.name, keysList, argsList);
          return result == 1L;
        });
  }

  @Override
  public CompletionStage<Long> removeJobs(RemoveJobsOptions options) {
    long grace = options.timestamp() > 0 ? options.timestamp() : 0L;
    return cleanJobs(
        new CleanJobsOptions(
            options.queueName(),
            (int) Math.min(Integer.MAX_VALUE, grace),
            options.count(),
            options.state(),
            0L));
  }

  @Override
  public CompletionStage<Long> cleanJobs(CleanJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("cleanJobsInSet");
          String state = options.state() == null ? "completed" : options.state();
          String setKey = keys.getStateKey(state);
          var keysList =
              List.of(
                  setKey.getBytes(),
                  keys.getEventsKey().getBytes(),
                  keys.getRepeatKey().getBytes());
          long timestamp = System.currentTimeMillis() - Math.max(0, options.graceTime());
          var argsList =
              List.of(
                  keys.getBaseKey().getBytes(),
                  String.valueOf(timestamp).getBytes(),
                  String.valueOf(options.limit()).getBytes(),
                  state.getBytes());
          var result = executor.evalShaRawFull(script.name, keysList, argsList);
          // The script returns the array of removed job IDs (wrapped by MULTI decoding), so the
          // number of cleaned jobs is the size of that array, not its first element.
          if (result instanceof List<?> outer) {
            if (outer.size() == 1 && outer.get(0) instanceof List<?> removed) {
              return (long) removed.size();
            }
            return (long) outer.size();
          }
          return 0L;
        });
  }

  @Override
  public CompletionStage<Long> drainJobs(DrainJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("drain");
          // KEYS: wait, paused, delayed, prioritized, jobschedulers
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getPausedKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getPrioritizedKey().getBytes(),
                  keys.getRepeatKey().getBytes());
          var argsList =
              List.of(keys.getBaseKey().getBytes(), (options.count() != 0 ? "1" : "0").getBytes());
          executor.evalShaRaw(script.name, keysList, argsList);
          return 0L;
        });
  }

  @Override
  public CompletionStage<Boolean> pauseQueue(boolean paused) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("pause");
          var src = paused ? keys.getWaitKey() : keys.getPausedKey();
          var dst = paused ? keys.getPausedKey() : keys.getWaitKey();
          var keysList =
              List.of(
                  src,
                  dst,
                  keys.getMetaKey(),
                  keys.getPrioritizedKey(),
                  keys.getEventsKey(),
                  keys.getDelayedKey(),
                  keys.getMarkerKey());
          if (paused) {
            executor.evalShaRawFullString(script.name, keysList, List.of("paused", "1"));
            return true;
          }
          // Resuming may move at most 7000 legacy paused jobs per call; repeat until the script
          // reports no remaining paused jobs, emitting the event only on the first call.
          boolean emitEvent = true;
          long legacyPausedRemaining;
          do {
            var result =
                executor.evalShaRawFullString(
                    script.name, keysList, List.of("resumed", emitEvent ? "1" : "0"));
            legacyPausedRemaining = firstLongSafe(result);
            emitEvent = false;
          } while (legacyPausedRemaining > 0);
          return true;
        });
  }

  @Override
  public CompletionStage<Boolean> isPaused() {
    return CompletableFuture.supplyAsync(
        () -> {
          var result =
              connection.hashes().hexists(keys.getMetaKey().getBytes(), "paused".getBytes());
          return Boolean.TRUE.equals(result);
        });
  }

  @Override
  public CompletionStage<JobCounts> getJobCounts() {
    return CompletableFuture.supplyAsync(
        () -> {
          // getCounts-1.lua takes a single key (the queue base key) and the state
          // types as ARGV. "waiting" is stored under "wait".
          var types = List.of("wait", "active", "completed", "failed", "delayed", "paused");
          var keyList = List.of(keys.getBaseKey());
          var result = executor.evalShaRawFullString("getCounts", keyList, types);
          var values = toLongList(result);
          return new JobCounts(
              valueAt(values, 0),
              valueAt(values, 1),
              valueAt(values, 2),
              valueAt(values, 3),
              valueAt(values, 4),
              valueAt(values, 5));
        });
  }

  @Override
  public CompletionStage<JobCounts> getJobCountsPerPriority(int priority) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getCountsPerPriority");
          // KEYS: wait, prioritized
          var result =
              executor.evalShaRawFull(
                  script.name,
                  List.of(keys.getWaitKey().getBytes(), keys.getPrioritizedKey().getBytes()),
                  List.of(String.valueOf(priority).getBytes()));
          var values = toLongList(result);
          return new JobCounts(valueAt(values, 0), 0, 0, 0, 0, 0);
        });
  }

  @Override
  public CompletionStage<DependencyCounts> getDependencyCounts(String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getDependencyCounts");
          // KEYS: processed, dependencies (unprocessed), failed, unsuccessful; ARGV: child states.
          // Mirrors the reference backend (RedisQueueBackend.getDependencyCountsArgs).
          var result =
              executor.evalShaRawFull(
                  script.name,
                  List.of(
                      (keys.getJobKey(jobId) + ":processed").getBytes(),
                      keys.getDependenciesKey(jobId).getBytes(),
                      (keys.getJobKey(jobId) + ":failed").getBytes(),
                      (keys.getJobKey(jobId) + ":unsuccessful").getBytes()),
                  List.of(
                      "processed".getBytes(),
                      "unprocessed".getBytes(),
                      "ignored".getBytes(),
                      "failed".getBytes()));
          var values = toLongList(result);
          return new DependencyCounts(
              valueAt(values, 0), valueAt(values, 1), valueAt(values, 2), valueAt(values, 3));
        });
  }

  @Override
  public CompletionStage<List<String>> getDependencyKeys(String jobId, int count) {
    return CompletableFuture.supplyAsync(
        () -> {
          if (count <= 0) {
            return List.<String>of();
          }
          String jobKey = keys.getJobKey(jobId);
          var result = new ArrayList<String>();
          var scanArgs = io.lettuce.core.ScanArgs.Builder.limit(count);

          var processed = connection.hashes().hscan(bytes(jobKey + ":processed"), scanArgs);
          if (processed != null && processed.getMap() != null) {
            processed.getMap().keySet().stream()
                .map(RedisBackend::toStringUtf8)
                .limit(count)
                .forEach(result::add);
          }

          var unprocessed = connection.sets().sscan(bytes(jobKey + ":dependencies"), scanArgs);
          if (unprocessed != null && unprocessed.getValues() != null) {
            unprocessed.getValues().stream()
                .map(RedisBackend::toStringUtf8)
                .limit(count)
                .forEach(result::add);
          }

          var failed = connection.zsets().zrange(bytes(jobKey + ":unsuccessful"), 0, count - 1);
          if (failed != null) {
            failed.stream().map(RedisBackend::toStringUtf8).limit(count).forEach(result::add);
          }

          var ignored = connection.hashes().hscan(bytes(jobKey + ":failed"), scanArgs);
          if (ignored != null && ignored.getMap() != null) {
            ignored.getMap().keySet().stream()
                .map(RedisBackend::toStringUtf8)
                .limit(count)
                .forEach(result::add);
          }

          return result;
        });
  }

  @Override
  public CompletionStage<Map<String, String>> getProcessedChildrenValues(String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var entries = connection.hashes().hgetall(bytes(keys.getJobKey(jobId) + ":processed"));
          var map = new LinkedHashMap<String, String>();
          if (entries != null) {
            entries.forEach((k, v) -> map.put(toStringUtf8(k), toStringUtf8(v)));
          }
          return map;
        });
  }

  @Override
  public CompletionStage<Map<String, String>> getIgnoredChildrenFailures(String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var entries = connection.hashes().hgetall(bytes(keys.getJobKey(jobId) + ":failed"));
          var map = new LinkedHashMap<String, String>();
          if (entries != null) {
            entries.forEach((k, v) -> map.put(toStringUtf8(k), toStringUtf8(v)));
          }
          return map;
        });
  }

  @Override
  public CompletionStage<Boolean> removeUnprocessedChildren(String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeUnprocessedChildren");
          executor.evalShaRaw(
              script.name,
              List.of(bytes(keys.getJobKey(jobId)), bytes(keys.getMetaKey())),
              List.of(bytes(keys.getBaseKey()), bytes(jobId)));
          return true;
        });
  }

  @Override
  public CompletionStage<Boolean> moveToWaitingChildren(
      String jobId, String token, String childKey) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveToWaitingChildren");
          String jobKey = keys.getJobKey(jobId);
          var keysList =
              List.<byte[]>of(
                  bytes(keys.getActiveKey()),
                  bytes(keys.getWaitingChildrenKey()),
                  bytes(jobKey),
                  bytes(keys.getDependenciesKey(jobId)),
                  bytes(jobKey + ":unsuccessful"),
                  bytes(keys.getStalledKey()),
                  bytes(keys.getEventsKey()));
          var argsList =
              List.of(
                  bytes(token != null ? token : "0"),
                  bytes(childKey != null ? childKey : ""),
                  bytes(String.valueOf(System.currentTimeMillis())),
                  bytes(jobId),
                  bytes(keys.getBaseKey()));
          long code = executor.evalShaInteger(script.name, keysList, argsList);
          if (code == 0) {
            return true;
          }
          if (code == 1) {
            return false;
          }
          throw finishedError((int) code, jobId, "moveToWaitingChildren", "active");
        });
  }

  @Override
  public CompletionStage<Long> moveJobsToWait(String state, int count, long timestamp) {
    return CompletableFuture.supplyAsync(
        () -> {
          String effectiveState = state == null || state.isEmpty() ? "failed" : state;
          var script = registry.require("moveJobsToWait");
          var keysList =
              List.of(
                  bytes(keys.getBaseKey()),
                  bytes(keys.getEventsKey()),
                  bytes(keys.getStateKey(effectiveState)),
                  bytes(keys.getWaitKey()),
                  bytes(keys.getPausedKey()),
                  bytes(keys.getMetaKey()),
                  bytes(keys.getActiveKey()),
                  bytes(keys.getMarkerKey()));
          var argsList =
              List.of(
                  bytes(String.valueOf(count > 0 ? count : 1000)),
                  bytes(String.valueOf(timestamp)),
                  bytes(effectiveState));
          Object result = executor.evalShaRaw(script.name, keysList, argsList);
          return result instanceof Number n ? n.longValue() : 0L;
        });
  }

  // =========================================================================
  // State Operations
  // =========================================================================

  @Override
  public CompletionStage<JobState> getState(String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          // getStateV2-8.lua expects 8 keys in this order:
          // [completed, failed, delayed, active, wait, paused, waiting-children, prioritized]
          var keysList =
              List.of(
                  keys.getCompletedKey().getBytes(),
                  keys.getFailedKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getWaitKey().getBytes(),
                  keys.getPausedKey().getBytes(),
                  keys.getWaitingChildrenKey().getBytes(),
                  keys.getPrioritizedKey().getBytes());
          var argsList = List.of(jobId.getBytes());
          var result = executor.evalShaRaw("getStateV2", keysList, argsList);
          var stateStr = toStringSafe(result);
          return JobState.fromString(stateStr);
        });
  }

  @Override
  public CompletionStage<List<JobData>> getJobsByState(GetJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          // getJobs-1.lua expects a single key (the queue base key) and:
          // ARGV[1] start, ARGV[2] end, ARGV[3] asc, ARGV[4] max iterations,
          // ARGV[5...] state types ("waiting" is stored as "wait").
          var states = options.states();
          if (states == null || states.length == 0) {
            states = new String[] {"wait", "active", "completed", "failed", "delayed"};
          }
          var transformed = new ArrayList<String>();
          for (var state : states) {
            var mapped = "waiting".equalsIgnoreCase(state) ? "wait" : state;
            if (!transformed.contains(mapped)) {
              transformed.add(mapped);
            }
          }

          var argList = new ArrayList<String>();
          argList.add(String.valueOf(options.start()));
          argList.add(String.valueOf(options.end()));
          argList.add(options.asc() ? "1" : "0");
          argList.add("5");
          argList.addAll(transformed);

          var result =
              executor.evalShaRawFullString("getJobs", List.of(keys.getBaseKey()), argList);
          return parseGetJobsResult(result);
        });
  }

  @Override
  public CompletionStage<List<JobData>> getJobsByStatePaginated(GetJobsPaginatedOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          // paginate-1.lua only supports sets/hashes whereas wait/active/completed/delayed are
          // lists/sorted sets. Use the shared getJobs range contract with an explicit end.
          var states = options.states();
          if (states == null || states.length == 0) {
            states = new String[] {"wait", "active", "completed", "failed", "delayed"};
          }
          var transformed = new ArrayList<String>();
          for (var state : states) {
            var mapped = "waiting".equalsIgnoreCase(state) ? "wait" : state;
            if (!transformed.contains(mapped)) transformed.add(mapped);
          }
          int start = Math.max(0, options.start());
          int count = Math.max(0, options.count());
          int end = count == 0 ? start : start + count - 1;
          var argList = new ArrayList<String>();
          argList.add(String.valueOf(start));
          argList.add(String.valueOf(end));
          argList.add(options.asc() ? "1" : "0");
          argList.add("5");
          argList.addAll(transformed);
          var result =
              executor.evalShaRawFullString("getJobs", List.of(keys.getBaseKey()), argList);
          return parseGetJobsResult(result);
        });
  }

  private String getStateKey(String state) {
    return switch (state.toLowerCase()) {
      case "wait", "waiting" -> keys.getWaitKey();
      case "active" -> keys.getActiveKey();
      case "completed" -> keys.getCompletedKey();
      case "failed" -> keys.getFailedKey();
      case "delayed" -> keys.getDelayedKey();
      case "paused" -> keys.getPausedKey();
      case "prioritized" -> keys.getPrioritizedKey();
      case "waiting-children", "waitingchildren" -> keys.getWaitingChildrenKey();
      default -> keys.getWaitKey();
    };
  }

  // =========================================================================
  // Delayed Jobs
  // =========================================================================

  @Override
  public CompletionStage<MoveToFinishedResult> moveToDelayed(MoveToDelayedOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveToDelayed");
          long timestamp = System.currentTimeMillis();

          // KEYS: marker, active, prioritized, delayed, job, events, meta, stalled, wait, limiter,
          // pc
          var keyList =
              List.of(
                  keys.getMarkerKey(),
                  keys.getActiveKey(),
                  keys.getPrioritizedKey(),
                  keys.getDelayedKey(),
                  keys.getJobKey(options.jobId()),
                  keys.getEventsKey(),
                  keys.getMetaKey(),
                  keys.getStalledKey(),
                  keys.getWaitKey(),
                  keys.getLimiterKey(),
                  keys.getPriorityCounterKey());

          // ARGV: prefix, timestamp, jobId, token, delay, skipAttempt, fields, fetchNext, opts?
          var args = new ArrayList<byte[]>();
          args.add(bytes(keys.getBaseKey()));
          args.add(bytes(String.valueOf(timestamp)));
          args.add(bytes(options.jobId()));
          args.add(bytes(options.token() != null ? options.token() : "0"));
          args.add(bytes(String.valueOf(Math.max(0, options.delay()))));
          args.add(bytes(options.skipAttempt() ? "1" : "0"));
          Map<String, Object> fields = new LinkedHashMap<>();
          if (options.fieldsToUpdate() != null) {
            fields.putAll(options.fieldsToUpdate());
          }
          args.add(serializeFieldsToUpdate(fields));
          args.add(bytes(options.fetchNext() ? "1" : "0"));
          if (options.fetchNext()) {
            Map<String, Object> nextOpts = new LinkedHashMap<>();
            nextOpts.put("token", options.token() != null ? options.token() : "0");
            nextOpts.put(
                "lockDuration", options.lockDuration() > 0 ? options.lockDuration() : 30000L);
            putIfNotNull(nextOpts, "limiter", options.limiter());
            nextOpts.put("name", options.name() != null ? options.name() : "bull");
            args.add(msgPackSerializer.serialize(nextOpts));
          }

          var result =
              executor.evalShaRawFull(
                  script.name, keyList.stream().map(key -> bytes(key)).toList(), args);
          return parseMoveToFinishedResult(result, timestamp);
        });
  }

  @Override
  public CompletionStage<Boolean> changeDelay(String jobId, long delay) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("changeDelay");
          // KEYS: delayed, meta, marker, events
          var keysList =
              List.of(
                  keys.getDelayedKey().getBytes(),
                  keys.getMetaKey().getBytes(),
                  keys.getMarkerKey().getBytes(),
                  keys.getEventsKey().getBytes());
          // ARGV: delay, timestamp, jobId, jobKey
          var argsList =
              List.of(
                  String.valueOf(delay).getBytes(),
                  String.valueOf(System.currentTimeMillis()).getBytes(),
                  jobId.getBytes(),
                  keys.getJobKey(jobId).getBytes());
          var result = executor.evalShaInteger(script.name, keysList, argsList);
          return result == 0L;
        });
  }

  @Override
  public CompletionStage<NextJobData> moveToActive(MoveToActiveOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveToActive");
          // KEYS: wait, active, prioritized, events, stalled, limiter, delayed, paused, meta, pc,
          // marker
          var keyList =
              List.of(
                  keys.getWaitKey(),
                  keys.getActiveKey(),
                  keys.getPrioritizedKey(),
                  keys.getEventsKey(),
                  keys.getStalledKey(),
                  keys.getLimiterKey(),
                  keys.getDelayedKey(),
                  keys.getPausedKey(),
                  keys.getMetaKey(),
                  keys.getPriorityCounterKey(),
                  keys.getMarkerKey());

          Map<String, Object> packed = new java.util.HashMap<>();
          packed.put("token", options.token() != null ? options.token() : "0");
          packed.put("lockDuration", options.lockDuration());
          if (options.rateLimitMaxJobs() > 0 || options.rateLimitWindow() > 0) {
            Map<String, Object> limiter = new java.util.HashMap<>();
            limiter.put("max", options.rateLimitMaxJobs());
            limiter.put("duration", options.rateLimitWindow());
            packed.put("limiter", limiter);
          }
          packed.put("name", options.queueQualifiedName());

          var argsList =
              List.of(
                  keys.getBaseKey().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                  String.valueOf(options.timestamp())
                      .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                  msgPackSerializer.serialize(packed));

          var result =
              executor.evalShaRawFull(
                  script.name, keyList.stream().map(k -> k.getBytes()).toList(), argsList);
          return parseMoveToActiveResult(result);
        });
  }

  // =========================================================================
  // Job Logs
  // =========================================================================

  @Override
  public CompletionStage<Void> addLog(String jobId, String log) {
    return addLogWithCount(jobId, log, 0).thenApply(ignored -> null);
  }

  @Override
  public CompletionStage<Long> addLogWithCount(String jobId, String log, int keepLogs) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("addLog");
          // KEYS: jobKey, logsKey; ARGV: id, log, keepLogs
          var keysList =
              List.of(keys.getJobKey(jobId).getBytes(), keys.getJobLogsKey(jobId).getBytes());
          var argsList =
              List.of(
                  jobId.getBytes(),
                  log.getBytes(),
                  (keepLogs > 0 ? String.valueOf(keepLogs) : "").getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result);
        });
  }

  private static io.github.taskforcesh.bullmq.exception.BullMQException finishedError(
      int code, String jobId, String command, String state) {
    return switch (code) {
      case -1 ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "Missing key for job " + jobId + ". " + command);
      case -2 ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "Missing lock for job " + jobId + ". " + command);
      case -3 ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "Job " + jobId + " is not in the " + state + " state. " + command);
      case -4 ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "Job " + jobId + " has pending dependencies. " + command);
      case -5 ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "Missing key for parent job " + jobId + ". " + command);
      case -6 ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "Lock mismatch for job " + jobId + ". Cmd " + command + " from " + state);
      case -7 ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "The parent job " + jobId + " cannot be replaced. " + command);
      case -9 ->
          new io.github.taskforcesh.bullmq.exception.UnrecoverableException(
              "Cannot complete job "
                  + jobId
                  + " because it has at least one failed child. "
                  + command);
      case -10 ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "Cannot create job scheduler iteration - job ID already exists. " + command);
      case -11 ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "Cannot create job scheduler iteration - current and next time slots "
                  + "already have jobs. "
                  + command);
      default ->
          new io.github.taskforcesh.bullmq.exception.BullMQException(
              "Unknown code " + code + " error for " + jobId + ". " + command);
    };
  }

  @Override
  public CompletionStage<List<String>> getLogs(String jobId, int start, int end) {
    return CompletableFuture.supplyAsync(
        () -> {
          // Use LRANGE directly on logs list for simplicity/correctness
          var list = connection.lists().lrange(keys.getJobLogsKey(jobId).getBytes(), start, end);
          if (list == null) return List.<String>of();
          return list.stream()
              .map(b -> new String(b, java.nio.charset.StandardCharsets.UTF_8))
              .toList();
        });
  }

  @Override
  public CompletionStage<Long> keepLogs(String jobId, int count) {
    return CompletableFuture.supplyAsync(
        () -> {
          var logsKey = keys.getJobLogsKey(jobId).getBytes();
          connection.lists().ltrim(logsKey, -count, -1);
          Long length = connection.lists().llen(logsKey);
          return length == null ? 0L : length;
        });
  }

  // =========================================================================
  // Dependencies
  // =========================================================================

  @Override
  public CompletionStage<Boolean> addParentJob(AddParentJobOptions options) {
    // addParentJob-6.lua inserts the job in waiting-children and can only attach a job that does
    // not yet exist. Insert the child atomically through addChildrenFlow so the parent link is
    // written before the child can be observed by a worker.
    var opts =
        JobsOptions.builder()
            .jobId(
                options.childId() != null && !options.childId().isEmpty()
                    ? options.childId()
                    : null)
            .build();
    var child =
        new FlowNode(
            options.childName(),
            options.childQueue(),
            options.childData() != null ? options.childData() : "{}",
            opts,
            prefix,
            List.of());
    return addChildrenFlow(options.parentId(), options.parentQueue(), prefix, List.of(child))
        .thenApply(result -> !result.isEmpty());
  }

  @Override
  public CompletionStage<Boolean> removeChildDependency(RemoveChildDependencyOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeChildDependency");
          String parentPrefix =
              options.parentQueue() != null && options.parentQueue().contains(":")
                  ? options.parentQueue().substring(0, options.parentQueue().indexOf(':'))
                  : prefix;
          String parentName =
              options.parentQueue() != null && options.parentQueue().contains(":")
                  ? options.parentQueue().substring(options.parentQueue().indexOf(':') + 1)
                  : options.parentQueue();
          String childPrefix =
              options.childQueue() != null && options.childQueue().contains(":")
                  ? options.childQueue().substring(0, options.childQueue().indexOf(':'))
                  : prefix;
          String childName =
              options.childQueue() != null && options.childQueue().contains(":")
                  ? options.childQueue().substring(options.childQueue().indexOf(':') + 1)
                  : options.childQueue();
          var parentKeys = new QueueKeys(parentPrefix, parentName);
          var childKeys = new QueueKeys(childPrefix, childName);
          var keysList = List.of(childKeys.getBaseKey().getBytes());
          var argsList =
              List.of(
                  childKeys.getJobKey(options.childId()).getBytes(),
                  parentKeys.getJobKey(options.parentId()).getBytes());
          var result = executor.evalShaInteger(script.name, keysList, argsList);
          return result == 0L;
        });
  }

  @Override
  public CompletionStage<Boolean> releaseParentIfNoPendingDependencies(
      String parentId, String parentQueue) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("releaseParentIfNoPendingDependencies");
          var parentKeys =
              new QueueKeys(
                  parentQueue != null && parentQueue.contains(":")
                      ? parentQueue.substring(0, parentQueue.indexOf(':'))
                      : prefix,
                  parentQueue != null && parentQueue.contains(":")
                      ? parentQueue.substring(parentQueue.indexOf(':') + 1)
                      : parentQueue);
          var keysList =
              List.of(
                  parentKeys.getJobKey(parentId).getBytes(),
                  parentKeys.getDependenciesKey(parentId).getBytes());
          var argsList =
              List.of(
                  parentKeys.getQualifiedName().getBytes(),
                  parentId.getBytes(),
                  String.valueOf(System.currentTimeMillis()).getBytes());
          executor.evalShaRaw(script.name, keysList, argsList);
          return true;
        });
  }

  // =========================================================================
  // Scheduler
  // =========================================================================

  @Override
  public CompletionStage<SchedulerResult> upsertJobScheduler(UpsertJobSchedulerOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("addJobScheduler");
          var keyList =
              List.of(
                  keys.getRepeatKey(),
                  keys.getDelayedKey(),
                  keys.getWaitKey(),
                  keys.getPausedKey(),
                  keys.getMetaKey(),
                  keys.getPrioritizedKey(),
                  keys.getMarkerKey(),
                  keys.getIdKey(),
                  keys.getEventsKey(),
                  keys.getPriorityCounterKey(),
                  keys.getActiveKey());

          var schedulerOpts = parseJsonMap(options.repeat());
          if (options.name() != null) schedulerOpts.put("name", options.name());
          Object cron = schedulerOpts.remove("cron");
          if (cron != null && !schedulerOpts.containsKey("pattern")) {
            schedulerOpts.put("pattern", cron);
          }
          if (schedulerOpts.containsKey("endDate") && !schedulerOpts.containsKey("many")) {
            // stored as-is; values came from RepeatOptions JSON
          }
          // remove internal fields that are not scheduler metadata
          schedulerOpts.remove("count");
          schedulerOpts.remove("prevMillis");

          var templateOpts = parseJsonMap(options.opts());
          var delayedOpts = new LinkedHashMap<String, Object>(templateOpts);
          long now = System.currentTimeMillis();
          long nextMillis = options.nextMillis() > 0 ? options.nextMillis() : now;
          String schedulerId = options.schedulerId() != null ? options.schedulerId() : "";
          delayedOpts.put("jobId", "repeat:" + schedulerId + ":" + nextMillis);
          delayedOpts.put("delay", Math.max(0L, nextMillis - now));
          delayedOpts.put("timestamp", now);
          delayedOpts.put("prevMillis", nextMillis);
          delayedOpts.put("repeatJobKey", schedulerId);
          var repeat = new LinkedHashMap<String, Object>();
          for (var key :
              List.of("pattern", "every", "limit", "tz", "offset", "startDate", "endDate")) {
            if (schedulerOpts.containsKey(key) && schedulerOpts.get(key) != null) {
              repeat.put(key, schedulerOpts.get(key));
            }
          }
          repeat.put("count", 1);
          delayedOpts.put("repeat", repeat);

          var args = new ArrayList<byte[]>();
          args.add(String.valueOf(nextMillis).getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(msgPackSerializer.serialize(schedulerOpts));
          args.add(schedulerId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(
              (options.data() == null ? "{}" : options.data())
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(msgPackSerializer.serialize(templateOpts));
          args.add(msgPackSerializer.serialize(delayedOpts));
          args.add(String.valueOf(now).getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(keys.getBaseKey().getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add("".getBytes(java.nio.charset.StandardCharsets.UTF_8));
          var result =
              executor.evalShaRawFull(
                  script.name, keyList.stream().map(String::getBytes).toList(), args);
          String jobId = "";
          long delay = Math.max(0L, nextMillis - now);
          if (result instanceof List<?> l && !l.isEmpty()) {
            jobId = toStringSafe(l.get(0));
            if (l.size() > 1) delay = toLongSafe(l.get(1));
          } else {
            jobId = toStringSafe(result);
          }
          return new SchedulerResult(jobId, delay);
        });
  }

  @Override
  public CompletionStage<Boolean> removeJobScheduler(String schedulerId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeJobScheduler");
          // KEYS: repeat, delayed, events
          var keysList =
              List.of(
                  keys.getRepeatKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList = List.of(schedulerId.getBytes(), keys.getBaseKey().getBytes());
          var result = executor.evalShaInteger(script.name, keysList, argsList);
          return result == 0L;
        });
  }

  @Override
  public CompletionStage<SchedulerData> getJobScheduler(String schedulerId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getJobScheduler");
          var result =
              executor.evalShaRawFullString(
                  script.name, List.of(keys.getRepeatKey()), List.of(schedulerId));
          if (!(result instanceof List<?> l) || l.size() < 2) return null;
          Object fieldsObj = l.get(0);
          long next = toLongSafe(l.get(1));
          if (fieldsObj == null) return null;
          List<String> fields = new ArrayList<>();
          if (fieldsObj instanceof List<?> fl) {
            for (Object o : fl) fields.add(toStringSafe(o));
          }
          return new SchedulerData(fields, next);
        });
  }

  @Override
  public CompletionStage<List<SchedulerData>> getJobSchedulers(int start, int end) {
    return CompletableFuture.supplyAsync(
        () -> {
          // repeat set holds scheduler ids scored by next millis
          var raw = connection.zsets().zrangeWithScores(keys.getRepeatKey().getBytes(), start, end);
          if (raw == null || raw.isEmpty()) return List.<SchedulerData>of();
          var out = new ArrayList<SchedulerData>();
          for (var tv : raw) {
            String id = new String(tv.getValue(), java.nio.charset.StandardCharsets.UTF_8);
            var fields = connection.hashes().hgetall(bytes(keys.getRepeatKey() + ":" + id));
            if (fields == null || fields.isEmpty()) {
              continue;
            }
            List<String> flat = new ArrayList<>();
            for (var entry : fields.entrySet()) {
              flat.add(toStringUtf8(entry.getKey()));
              flat.add(toStringUtf8(entry.getValue()));
            }
            out.add(new SchedulerData(flat, (long) tv.getScore()));
          }
          return out;
        });
  }

  @Override
  public CompletionStage<Long> getSchedulersCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.zsets().zcard(keys.getRepeatKey().getBytes()));
  }

  @Override
  public CompletionStage<Boolean> isJobScheduler(String schedulerId) {
    return CompletableFuture.supplyAsync(
        () ->
            connection.zsets().zscore(keys.getRepeatKey().getBytes(), schedulerId.getBytes())
                != null);
  }

  @Override
  public CompletionStage<String> updateJobSchedulerNextMillis(
      String schedulerId,
      long nextMillis,
      String templateData,
      Map<String, Object> delayedJobOpts,
      String producerId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("updateJobScheduler");
          var keyList =
              List.of(
                  keys.getRepeatKey(),
                  keys.getDelayedKey(),
                  keys.getWaitKey(),
                  keys.getPausedKey(),
                  keys.getMetaKey(),
                  keys.getPrioritizedKey(),
                  keys.getMarkerKey(),
                  keys.getIdKey(),
                  keys.getEventsKey(),
                  keys.getPriorityCounterKey(),
                  producerId != null ? keys.getJobKey(producerId) : keys.getBaseKey(),
                  keys.getActiveKey());
          var opts =
              delayedJobOpts != null
                  ? new LinkedHashMap<>(delayedJobOpts)
                  : new LinkedHashMap<String, Object>();
          var args = new ArrayList<byte[]>();
          args.add(String.valueOf(nextMillis).getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(schedulerId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(
              (templateData == null || templateData.isBlank() ? "{}" : templateData)
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(msgPackSerializer.serialize(opts));
          args.add(
              String.valueOf(System.currentTimeMillis())
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(keys.getBaseKey().getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(
              (producerId == null ? "" : producerId)
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8));
          var result =
              executor.evalShaRaw(
                  script.name, keyList.stream().map(String::getBytes).toList(), args);
          return result == null ? "" : toStringSafe(result);
        });
  }

  // =========================================================================
  // Rate Limiting
  // =========================================================================

  @Override
  public CompletionStage<Long> getRateLimitTtl(int maxJobs, long windowMs) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getRateLimitTtl");
          // KEYS: limiter, limiter max? depends; use limiter key only + limiter
          var keysList = List.of(keys.getLimiterKey().getBytes(), keys.getLimiterKey().getBytes());
          var argsList =
              List.of(String.valueOf(maxJobs).getBytes(), String.valueOf(windowMs).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result);
        });
  }

  @Override
  public CompletionStage<Boolean> isRateLimited(String key, int maxJobs, long windowMs) {
    return getRateLimitTtl(maxJobs, windowMs).thenApply(ttl -> ttl > 0);
  }

  @Override
  public CompletionStage<Void> setRateLimit(long expireMs) {
    return CompletableFuture.runAsync(
        () ->
            connection
                .strings()
                .set(
                    keys.getLimiterKey().getBytes(),
                    String.valueOf(9007199254740991L).getBytes(),
                    io.lettuce.core.SetArgs.Builder.px(Math.max(1, expireMs))));
  }

  @Override
  public CompletionStage<Boolean> removeRateLimitKey() {
    return CompletableFuture.supplyAsync(
        () -> connection.keys().del(keys.getLimiterKey().getBytes()) > 0);
  }

  // =========================================================================
  // Metrics
  // =========================================================================

  @Override
  public CompletionStage<MetricsData> getMetrics() {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getMetrics");
          var keysList =
              List.of(
                  keys.getMetricsKey().getBytes(),
                  keys.getCompletedKey().getBytes(),
                  keys.getFailedKey().getBytes());
          var result =
              executor.evalShaLongList(
                  script.name,
                  List.of(keys.getMetricsKey(), keys.getCompletedKey(), keys.getFailedKey()),
                  List.of());
          return new MetricsData(
              result.size() > 0 ? result.get(0) : 0,
              result.size() > 1 ? result.get(1) : 0,
              result.size() > 2 ? result.get(2) : 0,
              0,
              0,
              0);
        });
  }

  // =========================================================================
  // Obliterate
  // =========================================================================

  @Override
  public CompletionStage<Long> obliterate(ObliterateOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("obliterate");
          var keysList = List.of(keys.getMetaKey().getBytes(), keys.getBaseKey().getBytes());
          var argsList =
              List.of(
                  String.valueOf(options.count()).getBytes(),
                  (options.force() ? "force" : "").getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          long cursor = toLongSafe(result);
          if (cursor < 0) {
            throw new io.github.taskforcesh.bullmq.exception.BullMQException(
                cursor == -1
                    ? "Cannot obliterate non-paused queue"
                    : "Cannot obliterate queue with active jobs");
          }
          return cursor;
        });
  }

  // =========================================================================
  // Deduplication
  // =========================================================================

  @Override
  public CompletionStage<Boolean> removeDeduplicationKey(String key) {
    return CompletableFuture.supplyAsync(
        () -> {
          Long removed = connection.keys().del(bytes(keys.getDeduplicationKey(key)));
          return removed != null && removed > 0;
        });
  }

  @Override
  public CompletionStage<Long> removeDeduplicationKey(String deduplicationId, String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeDeduplicationKey");
          return executor.evalShaInteger(
              script.name,
              List.of(bytes(keys.getDeduplicationKey(deduplicationId))),
              List.of(bytes(jobId != null ? jobId : "")));
        });
  }

  // =========================================================================
  // Stack Trace
  // =========================================================================

  @Override
  public CompletionStage<Void> saveStacktrace(String jobId, String stackTrace) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("saveStacktrace");
          executor.evalShaInteger(
              script.name,
              List.of(keys.getJobKey(jobId).getBytes()),
              List.of(stackTrace.getBytes(java.nio.charset.StandardCharsets.UTF_8), "".getBytes()));
          return null;
        });
  }

  // =========================================================================
  // Reprocess
  // =========================================================================

  @Override
  public CompletionStage<String> reprocessJob(ReprocessJobOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("reprocessJob");
          String state =
              options.state() == null || options.state().isEmpty() ? "failed" : options.state();
          if (!"failed".equals(state) && !"completed".equals(state)) {
            throw new IllegalArgumentException("state must be failed or completed");
          }
          var keysList = new ArrayList<byte[]>();
          keysList.add(keys.getJobKey(options.jobId()).getBytes());
          keysList.add(keys.getEventsKey().getBytes());
          keysList.add(keys.getStateKey(state).getBytes());
          keysList.add(keys.getWaitKey().getBytes());
          keysList.add(keys.getMetaKey().getBytes());
          keysList.add(keys.getActiveKey().getBytes());
          keysList.add(keys.getMarkerKey().getBytes());
          keysList.add(keys.getPrioritizedKey().getBytes());
          keysList.add(keys.getPriorityCounterKey().getBytes());
          boolean lifo = false;
          var hash =
              connection.hashes().hget(bytes(keys.getJobKey(options.jobId())), bytes("opts"));
          if (hash != null && hash.length > 0) {
            lifo = parseJsonMap(toStringUtf8(hash)).get("lifo") instanceof Boolean b && b;
          }
          var argsList =
              List.of(
                  options.jobId().getBytes(),
                  (lifo ? "RPUSH" : "LPUSH").getBytes(),
                  ("failed".equals(state) ? "failedReason" : "returnvalue").getBytes(),
                  (state).getBytes(),
                  (options.resetAttemptsMade() ? "1" : "0").getBytes(),
                  (options.resetAttemptsStarted() ? "1" : "0").getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L
              ? options.newJobId() != null ? options.newJobId() : options.jobId()
              : "";
        });
  }

  // =========================================================================
  // Worker Operations
  // =========================================================================

  @Override
  public CompletionStage<List<MarkerResult>> getNextDelayedJobTimestamp() {
    return CompletableFuture.supplyAsync(
        () -> {
          // Return delayed entries as (jobId, score=timestamp)
          var raw = connection.zsets().zrangeWithScores(keys.getDelayedKey().getBytes(), 0, 0);
          if (raw == null || raw.isEmpty()) return List.of();
          var out = new ArrayList<MarkerResult>();
          for (var tv : raw) {
            String member = new String(tv.getValue(), java.nio.charset.StandardCharsets.UTF_8);
            out.add(new MarkerResult(member, tv.getScore()));
          }
          return out;
        });
  }

  @Override
  public CompletionStage<MarkerResult> waitForJob(double blockTimeoutSeconds) {
    return CompletableFuture.supplyAsync(
        () -> {
          connection.connectBlocking();
          var popped =
              connection
                  .blockingZsets()
                  .bzpopmin(Math.max(0.001, blockTimeoutSeconds), keys.getMarkerKey().getBytes());
          if (popped == null) {
            return null;
          }
          var scored = popped.getValue();
          return new MarkerResult(
              new String(scored.getValue(), java.nio.charset.StandardCharsets.UTF_8),
              scored.getScore());
        });
  }

  @Override
  public CompletionStage<Long> moveStalledJobsToWait(MoveStalledJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveStalledJobsToWait");
          // KEYS: stalled, wait, active, stalled-check, meta, paused, marker, events, repeat
          var keysList =
              List.of(
                  keys.getStalledKey().getBytes(),
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getStalledCheckKey().getBytes(),
                  keys.getMetaKey().getBytes(),
                  keys.getPausedKey().getBytes(),
                  keys.getMarkerKey().getBytes(),
                  keys.getEventsKey().getBytes(),
                  keys.getRepeatKey().getBytes());
          // ARGV: maxStalledJobCount, queueKeyPrefix, timestamp, maxCheckTime
          var argsList =
              List.of(
                  String.valueOf(options.maxStalledCount()).getBytes(),
                  keys.getBaseKey().getBytes(),
                  String.valueOf(
                          options.timestamp() > 0
                              ? options.timestamp()
                              : System.currentTimeMillis())
                      .getBytes(),
                  String.valueOf(options.stalledInterval()).getBytes());
          var result = executor.evalShaRawFull(script.name, keysList, argsList);
          if (result instanceof List<?> l) return (long) l.size();
          return toLongSafe(result);
        });
  }

  @Override
  public CompletionStage<Boolean> extendLock(String jobId, String token, long lockDuration) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("extendLock");
          var keysList =
              List.of(keys.getLockKey(jobId).getBytes(), keys.getStalledKey().getBytes());
          var argsList =
              List.of(
                  (token != null ? token : "0").getBytes(),
                  String.valueOf(lockDuration).getBytes(),
                  jobId.getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<List<String>> extendLocks(ExtendLocksOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("extendLocks");
          // KEYS: stalled
          // ARGV: prefix, msgpack(tokens), msgpack(jobIds), duration
          List<Object> tokens =
              options.tokens() != null
                  ? new ArrayList<>(options.tokens())
                  : options.jobIds().stream().map(id -> (Object) "0").collect(Collectors.toList());
          List<Object> ids = new ArrayList<>(options.jobIds());
          var args = new ArrayList<byte[]>();
          args.add(keys.getBaseKey().getBytes());
          args.add(msgPackSerializer.serialize(tokens));
          args.add(msgPackSerializer.serialize(ids));
          args.add(String.valueOf(options.lockDuration()).getBytes());
          var result =
              executor.evalShaRawFull(script.name, List.of(keys.getStalledKey().getBytes()), args);
          if (result instanceof List<?> l) {
            return l.stream().map(this::toStringSafe).toList();
          }
          return List.<String>of();
        });
  }

  @Override
  public CompletionStage<Boolean> releaseLock(String jobId, String token) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("releaseLock");
          var keysList = List.of(keys.getLockKey(jobId).getBytes());
          var argsList = List.of((token != null ? token : "0").getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) >= 1L;
        });
  }

  // =========================================================================
  // Queue Operations
  // =========================================================================

  @Override
  public CompletionStage<Boolean> isQueuePaused() {
    return isPaused();
  }

  @Override
  public CompletionStage<Long> getQueueSize(String queueName) {
    return getJobCounts()
        .thenApply(
            counts ->
                counts.waiting()
                    + counts.active()
                    + counts.completed()
                    + counts.failed()
                    + counts.delayed());
  }

  @Override
  public CompletionStage<Long> getWaitingCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.lists().llen(keys.getWaitKey().getBytes()));
  }

  @Override
  public CompletionStage<Long> getActiveCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.lists().llen(keys.getActiveKey().getBytes()));
  }

  @Override
  public CompletionStage<Long> getCompletedCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.zsets().zcard(keys.getCompletedKey().getBytes()));
  }

  @Override
  public CompletionStage<Long> getFailedCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.zsets().zcard(keys.getFailedKey().getBytes()));
  }

  @Override
  public CompletionStage<Long> getDelayedCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.zsets().zcard(keys.getDelayedKey().getBytes()));
  }

  // =========================================================================
  // Events
  // =========================================================================

  @Override
  public CompletionStage<Long> addEvent(String event) {
    return CompletableFuture.supplyAsync(
        () -> {
          var id =
              connection
                  .streams()
                  .xadd(
                      keys.getEventsKey().getBytes(),
                      java.util.Collections.singletonMap(
                          "event".getBytes(), event == null ? "".getBytes() : event.getBytes()));
          if (id != null && id.contains("-")) {
            return Long.parseLong(id.split("-")[0]);
          }
          return System.currentTimeMillis();
        });
  }

  // =========================================================================
  // Relayer (stubs - not fully implemented)
  // =========================================================================

  @Override
  public CompletionStage<RelayRegisterResult> relayRegisterNode(RelayRegisterOptions options) {
    return CompletableFuture.completedFuture(
        new RelayRegisterResult("", System.currentTimeMillis()));
  }

  @Override
  public CompletionStage<RelayUnregisterResult> relayUnregisterNode(String nodeId) {
    return CompletableFuture.completedFuture(new RelayUnregisterResult(true));
  }

  @Override
  public CompletionStage<RelayHeartbeatResult> relayHeartbeat(RelayHeartbeatOptions options) {
    return CompletableFuture.completedFuture(new RelayHeartbeatResult(System.currentTimeMillis()));
  }

  @Override
  public CompletionStage<RelayGetResult> relayGet(RelayGetOptions options) {
    return CompletableFuture.completedFuture(new RelayGetResult(""));
  }

  @Override
  public CompletionStage<RelayPublishResult> relayPublish(RelayPublishOptions options) {
    return CompletableFuture.completedFuture(new RelayPublishResult(""));
  }

  @Override
  public CompletionStage<RelaySubscribeResult> relaySubscribe(RelaySubscribeOptions options) {
    return CompletableFuture.completedFuture(new RelaySubscribeResult(""));
  }

  @Override
  public CompletionStage<RelayReadInboxResult> relayReadInbox(RelayReadInboxOptions options) {
    return CompletableFuture.completedFuture(new RelayReadInboxResult(List.of()));
  }

  @Override
  public CompletionStage<RelayAckResult> relayAckInbox(RelayAckOptions options) {
    return CompletableFuture.completedFuture(new RelayAckResult(0));
  }

  @Override
  public CompletionStage<RelayTrimResult> relayTrimInbox(RelayTrimOptions options) {
    return CompletableFuture.completedFuture(new RelayTrimResult(0));
  }

  @Override
  public CompletionStage<RelaySweepResult> relaySweep(RelaySweepOptions options) {
    return CompletableFuture.completedFuture(new RelaySweepResult(0));
  }

  @Override
  public CompletionStage<RelayTouchResult> relayTouchNamespace(RelayTouchOptions options) {
    return CompletableFuture.completedFuture(new RelayTouchResult(System.currentTimeMillis()));
  }

  @Override
  public CompletionStage<RelayGetNamespacesResult> relayGetNamespaces() {
    return CompletableFuture.completedFuture(new RelayGetNamespacesResult(List.of()));
  }

  @Override
  public CompletionStage<RelayDeleteRetainedResult> relayDeleteRetained(
      RelayDeleteRetainedOptions options) {
    return CompletableFuture.completedFuture(new RelayDeleteRetainedResult(0));
  }

  @Override
  public CompletionStage<RelayRemoveEndpointResult> relayRemoveEndpoint(
      RelayRemoveEndpointOptions options) {
    return CompletableFuture.completedFuture(new RelayRemoveEndpointResult(true));
  }

  // =========================================================================
  // Helper methods
  // =========================================================================

  private String generateJobId() {
    return String.valueOf(System.nanoTime());
  }

  private static byte[] bytes(String value) {
    return value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  private static String toStringUtf8(byte[] value) {
    return value == null ? "" : new String(value, java.nio.charset.StandardCharsets.UTF_8);
  }

  private static String nullToEmpty(String value) {
    return value != null ? value : "";
  }

  private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
    if (value != null) {
      map.put(key, value);
    }
  }

  /** Matches the reference GetKeepJobs helper. */
  private static Map<String, Object> keepJobs(Object shouldRemove) {
    Map<String, Object> result = new LinkedHashMap<>();
    if (shouldRemove instanceof Boolean b) {
      result.put("count", b ? 0 : -1);
    } else if (shouldRemove instanceof Number n) {
      result.put("count", n.longValue());
    } else if (shouldRemove instanceof Map<?, ?> map) {
      Object count = map.get("count");
      result.put("count", count instanceof Number n ? n.longValue() : -1L);
      Object age = map.get("age");
      if (age instanceof Number n) result.put("age", n.longValue());
      Object limit = map.get("limit");
      if (limit instanceof Number n) result.put("limit", n.longValue());
    } else {
      result.put("count", -1);
    }
    return result;
  }

  private static Map<String, Object> parseJsonMap(String json) {
    if (json == null || json.isBlank()) return new LinkedHashMap<>();
    try {
      Map<?, ?> tree = new ObjectMapper().readValue(json, Map.class);
      var result = new LinkedHashMap<String, Object>();
      for (var entry : tree.entrySet()) {
        result.put(String.valueOf(entry.getKey()), entry.getValue());
      }
      return result;
    } catch (Exception e) {
      return new LinkedHashMap<>();
    }
  }

  private int parseAttemptsMade(Map<String, String> map) {
    String value = map.get("attemptsMade");
    if (value == null) value = map.get("atm");
    return (int) parseLongField(value, 0L);
  }

  /**
   * Serializes job fields for the Lua {@code updateJobFields} helper, which unpacks a msgpack flat
   * array of alternating field/value entries. Returns an empty byte array when there are no fields.
   */
  private byte[] serializeFieldsToUpdate(Map<String, Object> fields) {
    if (fields == null || fields.isEmpty()) {
      return new byte[0];
    }
    var flat = new ArrayList<Object>(fields.size() * 2);
    for (var entry : fields.entrySet()) {
      flat.add(entry.getKey());
      flat.add(entry.getValue());
    }
    return msgPackSerializer.serialize(flat);
  }

  private byte[] serializeOpts(AddJobOptions options) {
    var jobsOpts =
        JobsOptions.builder()
            .timestamp(options.timestamp() > 0 ? options.timestamp() : System.currentTimeMillis())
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
            .failParentOnFailure(
                options.parent() != null ? options.parent().failParentOnFailure() : null)
            .continueParentOnFailure(
                options.parent() != null ? options.parent().continueParentOnFailure() : null)
            .ignoreDependencyOnFailure(
                options.parent() != null ? options.parent().ignoreDependencyOnFailure() : null)
            .removeDependencyOnFailure(
                options.parent() != null ? options.parent().removeDependencyOnFailure() : null)
            .parent(options.parent())
            .repeatJobKey(options.repeatJobKey())
            .prevMillis(options.prevMillis())
            .jobId(options.jobId())
            .build();
    return optsCodec.encodeJobOpts(jobsOpts);
  }

  private byte[] serializeBackoff(BackoffOptions backoff) {
    if (backoff == null) return "".getBytes();
    return msgPackSerializer.serialize(backoff);
  }

  private byte[] serializeRemoveOnComplete(Object roc) {
    if (roc == null) return "false".getBytes();
    if (roc instanceof Boolean b) return (b ? "true" : "false").getBytes();
    if (roc instanceof Number n) return String.valueOf(n.longValue()).getBytes();
    return msgPackSerializer.serialize(roc);
  }

  private byte[] serializeRemoveOnFail(Object rof) {
    if (rof == null) return "false".getBytes();
    if (rof instanceof Boolean b) return (b ? "true" : "false").getBytes();
    if (rof instanceof Number n) return String.valueOf(n.longValue()).getBytes();
    return msgPackSerializer.serialize(rof);
  }

  private byte[] serializeParent(ParentOptions parent) {
    if (parent == null) return "".getBytes();
    return msgPackSerializer.serialize(parent);
  }

  private byte[] serializeDeduplication(DeduplicationOptions dedup) {
    if (dedup == null) return "".getBytes();
    return msgPackSerializer.serialize(dedup);
  }

  private JobData parseJobData(String jobId, Map<String, String> map) {
    if (map == null || map.isEmpty()) return null;
    return new JobData(
        jobId,
        map.get("name"),
        map.get("data"),
        map.get("opts"),
        map.get("timestamp") != null ? Long.parseLong(map.get("timestamp")) : 0,
        map.get("priority") != null ? Integer.parseInt(map.get("priority")) : 0,
        map.get("delay") != null ? Long.parseLong(map.get("delay")) : 0,
        parseAttemptsMade(map),
        (int) parseLongField(attemptsFromOpts(map.get("opts")), 1L),
        map.get("progress"),
        map.get("returnvalue") != null ? map.get("returnvalue") : map.get("returnValue"),
        map.get("failedReason"),
        map.get("stacktrace") != null ? map.get("stacktrace") : map.get("stackTrace"),
        map.get("processedOn") != null ? Long.parseLong(map.get("processedOn")) : 0,
        map.get("finishedOn") != null ? Long.parseLong(map.get("finishedOn")) : 0,
        map.get("rjk"),
        map.get("defa"),
        parseLongField(map.get("ats"), 0L) > 0 ? (int) parseLongField(map.get("ats"), 0L) : 0,
        map.get("parent"),
        map.get("parentKey"),
        map.get("deid"));
  }

  /**
   * Parses the nested reply of {@code getJobs-1.lua}: a list with one entry per requested state,
   * each holding {@code [jobId, flatHashFields]} tuples. The hash fields arrive as a flat {@code
   * [field, value, ...]} array because the script returns the raw {@code HGETALL} reply.
   */
  private List<JobData> parseGetJobsResult(Object result) {
    if (!(result instanceof List<?> typeGroups)) {
      return List.of();
    }
    var jobs = new ArrayList<JobData>();
    for (var group : typeGroups) {
      if (!(group instanceof List<?> entries)) {
        continue;
      }
      for (var entry : entries) {
        if (!(entry instanceof List<?> tuple) || tuple.size() < 2) {
          continue;
        }
        var jobId = toStringSafe(tuple.get(0));
        var fields = new HashMap<String, String>();
        var rawFields = tuple.get(1);
        if (rawFields instanceof List<?> flat) {
          for (var i = 0; i + 1 < flat.size(); i += 2) {
            fields.put(toStringSafe(flat.get(i)), toStringSafe(flat.get(i + 1)));
          }
        } else if (rawFields instanceof Map<?, ?> map) {
          for (var field : map.entrySet()) {
            fields.put(toStringSafe(field.getKey()), toStringSafe(field.getValue()));
          }
        }
        var job = parseJobData(jobId, fields);
        if (job != null) {
          jobs.add(job);
        }
      }
    }
    return jobs;
  }

  private List<Long> toLongList(Object result) {
    var values = new ArrayList<Long>();
    if (result instanceof List<?> list) {
      for (var item : list) {
        values.add(toLongSafe(item));
      }
    } else if (result != null) {
      values.add(toLongSafe(result));
    }
    return values;
  }

  private long valueAt(List<Long> values, int index) {
    return index < values.size() && values.get(index) != null ? values.get(index) : 0L;
  }

  private MoveToFinishedResult parseMoveToFinishedResult(Object result, long timestamp) {
    // Lua returns integer codes (<0 errors, 0 ok/no-next) or a next-job tuple
    if (result instanceof Number n) {
      long code = n.longValue();
      if (code < 0) {
        throw new IllegalStateException("moveToFinished/moveToDelayed failed with code " + code);
      }
      return new MoveToFinishedResult(code == 0, code, 0, false, false, null, timestamp);
    }
    if (result instanceof List<?> list && !list.isEmpty()) {
      var next = parseMoveToActiveResult(result);
      boolean hasNext = next != null && next.id != null && !next.id.isEmpty();
      return new MoveToFinishedResult(true, 0, 0, false, false, hasNext ? next : null, timestamp);
    }
    return new MoveToFinishedResult(false, 0, 0, false, false, null, timestamp);
  }

  private NextJobData parseMoveToActiveResult(Object result) {
    if (!(result instanceof List<?> list) || list.isEmpty()) return null;
    // format: [flatJobDataArray, jobId, rateLimitDelay, delayUntil] or [0,0,expire,delay]
    Object first = list.get(0);
    long rateLimitDelay = list.size() > 2 ? toLongSafe(list.get(2)) : 0L;
    long delayUntil = list.size() > 3 ? toLongSafe(list.get(3)) : 0L;
    if (first instanceof Number n && n.longValue() == 0) {
      return NextJobData.builder().rateLimitDelay(rateLimitDelay).delayUntil(delayUntil).build();
    }
    Map<String, String> fields = new HashMap<>();
    if (first instanceof List<?> flat) {
      for (int i = 0; i + 1 < flat.size(); i += 2) {
        fields.put(toStringSafe(flat.get(i)), toStringSafe(flat.get(i + 1)));
      }
    } else if (first instanceof Map<?, ?> map) {
      for (var e : map.entrySet()) fields.put(toStringSafe(e.getKey()), toStringSafe(e.getValue()));
    }
    String jobId = list.size() > 1 ? toStringSafe(list.get(1)) : fields.get("id");
    String opts = fields.get("opts");
    long timestamp = parseLongField(fields.get("timestamp"), 0L);
    long processedOn = parseLongField(fields.get("processedOn"), System.currentTimeMillis());
    int attemptsMade =
        (int) parseLongField(fields.get("atm"), parseLongField(fields.get("attemptsMade"), 0L));
    int attempts = (int) parseLongField(attemptsFromOpts(opts), 1L);
    return NextJobData.builder()
        .id(jobId)
        .name(fields.get("name"))
        .delay(parseLongField(fields.get("delay"), 0L))
        .timestamp(timestamp)
        .data(fields.get("data") != null ? fields.get("data") : "{}")
        .opts(opts != null ? opts : "{}")
        .returnValue(fields.get("returnvalue"))
        .failedReason(fields.get("failedReason"))
        .processedOn(processedOn)
        .finishedOn(parseLongField(fields.get("finishedOn"), 0L))
        .attemptsMade(attemptsMade)
        .attempts(attempts)
        .repeatJobKey(fields.get("rjk"))
        .prevMillis(fields.get("prevMillis"))
        .rateLimitDelay(rateLimitDelay)
        .delayUntil(delayUntil)
        .deferredFailure(fields.get("defa"))
        .build();
  }

  private String attemptsFromOpts(String opts) {
    if (opts == null || opts.isEmpty()) return "1";
    try {
      var tree = new ObjectMapper().readTree(opts);
      var attempts = tree.get("attempts");
      if (attempts != null && !attempts.isNull()) return attempts.asText();
      var compressed = tree.get("ats");
      if (compressed != null && !compressed.isNull()) return compressed.asText();
    } catch (Exception ignored) {
      // fall through to the default
    }
    return "1";
  }

  private long parseLongField(String v, long def) {
    if (v == null || v.isEmpty()) return def;
    try {
      return Long.parseLong(v);
    } catch (Exception e) {
      return def;
    }
  }

  private SchedulerResult parseSchedulerResult(List<String> result) {
    if (result == null || result.isEmpty()) {
      return new SchedulerResult("", 0);
    }
    return new SchedulerResult(
        result.get(0), result.size() > 1 ? Long.parseLong(result.get(1)) : 0);
  }

  private SchedulerData parseSchedulerData(List<String> result) {
    if (result == null || result.isEmpty()) {
      return new SchedulerData(List.of(), 0L);
    }
    return new SchedulerData(result, Long.parseLong(result.get(0)));
  }

  private String toStringSafe(Object obj) {
    if (obj == null) return "";
    if (obj instanceof byte[] bytes) {
      return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }
    return obj.toString();
  }

  private long firstLongSafe(Object result) {
    if (result instanceof List<?> list && !list.isEmpty()) {
      return toLongSafe(list.get(0));
    }
    return toLongSafe(result);
  }

  private Long toLongSafe(Object obj) {
    if (obj == null) return 0L;
    if (obj instanceof Number num) {
      return num.longValue();
    }
    if (obj instanceof byte[] bytes) {
      return Long.parseLong(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
    }
    return Long.parseLong(obj.toString());
  }
}
