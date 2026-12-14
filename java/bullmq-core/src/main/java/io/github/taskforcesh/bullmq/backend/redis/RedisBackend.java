package io.github.taskforcesh.bullmq.backend.redis;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;

import io.github.taskforcesh.bullmq.backend.*;
import io.github.taskforcesh.bullmq.model.*;
import io.github.taskforcesh.bullmq.opts.*;
import io.github.taskforcesh.bullmq.serialization.*;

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

  // =========================================================================
  // Job Operations
  // =========================================================================

  @Override
  public CompletionStage<String> addJob(AddJobOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var jobId = options.jobId() != null ? options.jobId() : "";
          var timestamp =
              options.timestamp() > 0 ? options.timestamp() : System.currentTimeMillis();

          String scriptName;
          List<String> keyList;
          if (options.delay() > 0) {
            scriptName = "addDelayedJob";
            keyList =
                List.of(
                    keys.getMarkerKey(),
                    keys.getMetaKey(),
                    keys.getIdKey(),
                    keys.getDelayedKey(),
                    keys.getCompletedKey(),
                    keys.getEventsKey());
          } else if (options.priority() > 0) {
            scriptName = "addPrioritizedJob";
            keyList =
                List.of(
                    keys.getMarkerKey(),
                    keys.getMetaKey(),
                    keys.getIdKey(),
                    keys.getPrioritizedKey(),
                    keys.getDelayedKey(),
                    keys.getCompletedKey(),
                    keys.getActiveKey(),
                    keys.getEventsKey(),
                    keys.getPriorityCounterKey());
          } else {
            scriptName = "addStandardJob";
            keyList =
                List.of(
                    keys.getWaitKey(),
                    keys.getPausedKey(),
                    keys.getMetaKey(),
                    keys.getIdKey(),
                    keys.getCompletedKey(),
                    keys.getDelayedKey(),
                    keys.getActiveKey(),
                    keys.getEventsKey(),
                    keys.getMarkerKey());
          }

          // ARGV[1]: msgpacked array with 10 elements:
          // [1] base key, [2] custom id, [3] name, [4] timestamp,
          // [5] parentKey?, [6] parentDependenciesKey, [7] parent {id, queue},
          // [8] repeatJobKey, [9] deduplicationKey, [10] deferParentRelease
          var argsArray = new ArrayList<Object>();
          argsArray.add(keys.getBaseKey()); // [1] queue base key
          argsArray.add(jobId); // [2] custom id (empty = auto-generate)
          argsArray.add(options.name()); // [3] name
          argsArray.add(timestamp); // [4] timestamp

          // [5] parentKey - Redis key for parent job data (nil if no parent)
          // [6] parentDependenciesKey - Redis key for parent's dependencies
          // [7] parent object {id, queue} (nil if no parent)
          String parentKey = null;
          String parentDependenciesKey = null;
          Map<String, String> parentObj = null;
          if (options.parent() != null) {
            var parentQueue =
                options.parent().queue() != null ? options.parent().queue() : queueName;
            var parentKeys = new QueueKeys(prefix, parentQueue);
            parentKey = parentKeys.getJobKey(options.parent().id());
            parentDependenciesKey = parentKeys.getDependenciesKey(options.parent().id());
            parentObj = Map.of("id", options.parent().id(), "queue", parentQueue);
          }
          argsArray.add(parentKey);
          argsArray.add(parentDependenciesKey);
          argsArray.add(parentObj);

          // [8] repeatJobKey
          argsArray.add(options.repeatJobKey());
          // [9] deduplicationKey
          argsArray.add(
              options.deduplication() != null
                  ? keys.getDeduplicationKey(options.deduplication().id())
                  : null);
          // [10] deferParentRelease (flow inserts)
          argsArray.add(null);

          var argsList = new ArrayList<byte[]>();
          // ARGV[1]: msgpacked args array
          argsList.add(msgPackSerializer.serialize(argsArray));
          // ARGV[2]: job data (JSON string)
          argsList.add(options.data().getBytes(java.nio.charset.StandardCharsets.UTF_8));
          // ARGV[3]: msgpacked options (JobOpts)
          argsList.add(serializeOpts(options));

          var keysList = keyList.stream().map(k -> k.getBytes()).toList();
          var result = executor.evalShaRaw(scriptName, keysList, argsList);
          if (result instanceof Number n && n.longValue() < 0) {
            throw new IllegalStateException(
                "addJob failed with code " + n.longValue() + " for job " + jobId);
          }
          return toStringSafe(result);
        });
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
          var result = connection.sync().hgetall(keys.getJobKey(jobId).getBytes());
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
            var job = parseJobDataFromMap(jobId, connection.sync().hgetall(keys.getJobKey(jobId).getBytes()));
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
          var keysList = List.of(keys.getJobDataKey().getBytes());
          var argsList = List.of(jobId.getBytes(), data.getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<Boolean> updateJobProgress(String jobId, Object progress) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("updateProgress");
          var progressStr = progress instanceof String s ? s : jsonSerializer.serialize(progress);
          var keysList = List.of(keys.getJobProgressKey().getBytes());
          var argsList = List.of(jobId.getBytes(), progressStr.getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<Boolean> changeJobPriority(String jobId, int priority) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("changePriority");
          var keysList =
              List.of(keys.getWaitKey().getBytes(), keys.getPriorityCounterKey().getBytes());
          var argsList = List.of(jobId.getBytes(), String.valueOf(priority).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<Boolean> promoteJob(String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("promote");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getPriorityCounterKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList = List.of(jobId.getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<Boolean> retryJob(String jobId, String queueName, int maxJobs) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("retryJob");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getFailedKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getJobLogsKey().getBytes(),
                  keys.getJobProgressKey().getBytes(),
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList =
              List.of(jobId.getBytes(), queueName.getBytes(), String.valueOf(maxJobs).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<MoveToFinishedResult> moveToFinished(MoveToFinishedOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveToFinished");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getCompletedKey().getBytes(),
                  keys.getFailedKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getJobLogsKey().getBytes(),
                  keys.getJobProgressKey().getBytes(),
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getEventsKey().getBytes(),
                  keys.getRepeatKey().getBytes());

          var argsList = new ArrayList<byte[]>();
          argsList.add(options.jobId().getBytes());
          argsList.add(options.completed() ? "1".getBytes() : "0".getBytes());
          argsList.add(
              options.returnValue() != null ? options.returnValue().getBytes() : "".getBytes());
          argsList.add(
              options.failedReason() != null ? options.failedReason().getBytes() : "".getBytes());
          argsList.add(
              options.stackTrace() != null ? options.stackTrace().getBytes() : "".getBytes());
          argsList.add(options.removeOnComplete() ? "1".getBytes() : "0".getBytes());
          argsList.add(options.removeOnFail() ? "1".getBytes() : "0".getBytes());
          argsList.add(options.keepLogs() ? "1".getBytes() : "0".getBytes());
          argsList.add(options.parentId() != null ? options.parentId().getBytes() : "".getBytes());
          argsList.add(
              options.parentQueue() != null ? options.parentQueue().getBytes() : "".getBytes());
          argsList.add(options.ignoreDependencyOnFailure() ? "1".getBytes() : "0".getBytes());
          argsList.add(options.removeDependencyOnFailure() ? "1".getBytes() : "0".getBytes());
          argsList.add(options.failParentOnFailure() ? "1".getBytes() : "0".getBytes());
          argsList.add(options.continueParentOnFailure() ? "1".getBytes() : "0".getBytes());

          var result =
              executor.evalShaStringList(
                  script.name,
                  keysList.stream().map(String::valueOf).toList(),
                  argsList.stream().map(bytes -> new String(bytes)).toList());
          return parseMoveToFinishedResult(result);
        });
  }

  @Override
  public CompletionStage<Boolean> removeJob(String jobId, boolean removeChildren) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeJob");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getCompletedKey().getBytes(),
                  keys.getFailedKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getJobLogsKey().getBytes(),
                  keys.getJobProgressKey().getBytes(),
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList =
              List.of(jobId.getBytes(), removeChildren ? "1".getBytes() : "0".getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<Long> removeJobs(RemoveJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("cleanJobsInSet");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getCompletedKey().getBytes(),
                  keys.getFailedKey().getBytes());
          var argsList =
              List.of(
                  options.queueName().getBytes(),
                  String.valueOf(options.count()).getBytes(),
                  options.state().getBytes(),
                  String.valueOf(options.timestamp()).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result);
        });
  }

  @Override
  public CompletionStage<Long> cleanJobs(CleanJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("cleanJobsInSet");
          var keysList = List.of(keys.getCompletedKey().getBytes(), keys.getFailedKey().getBytes());
          var argsList =
              List.of(
                  options.queueName().getBytes(),
                  String.valueOf(options.graceTime()).getBytes(),
                  String.valueOf(options.limit()).getBytes(),
                  options.state().getBytes(),
                  String.valueOf(options.timestamp()).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result);
        });
  }

  @Override
  public CompletionStage<Long> drainJobs(DrainJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("drain");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getCompletedKey().getBytes(),
                  keys.getFailedKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getJobLogsKey().getBytes(),
                  keys.getJobProgressKey().getBytes(),
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList =
              List.of(options.queueName().getBytes(), String.valueOf(options.count()).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result);
        });
  }

  @Override
  public CompletionStage<Boolean> pauseQueue(boolean paused) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("pause");
          var keysList = List.of(keys.getPausedKey().getBytes(), keys.getEventsKey().getBytes());
          var argsList = List.of(paused ? "1".getBytes() : "0".getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<Boolean> isPaused() {
    return CompletableFuture.supplyAsync(
        () -> {
          var result = connection.sync().exists(keys.getPausedKey().getBytes());
          return result > 0;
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
          var keysList = List.of(keys.getWaitKey().getBytes());
          var argsList = List.of(String.valueOf(priority).getBytes());
          var result =
              executor.evalShaLongList(
                  script.name, List.of(keys.getWaitKey()), List.of(String.valueOf(priority)));
          return new JobCounts(result.size() > 0 ? result.get(0) : 0, 0, 0, 0, 0, 0);
        });
  }

  @Override
  public CompletionStage<DependencyCounts> getDependencyCounts(String jobId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getDependencyCounts");
          var keysList =
              List.of(keys.getDependenciesKey().getBytes(), keys.getDependentsKey().getBytes());
          var argsList = List.of(jobId.getBytes());
          var result =
              executor.evalShaLongList(
                  script.name,
                  List.of(keys.getDependenciesKey(), keys.getDependentsKey()),
                  List.of(jobId));
          return new DependencyCounts(
              result.size() > 0 ? result.get(0) : 0, result.size() > 1 ? result.get(1) : 0);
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
          var script = registry.require("paginate");
          var states = options.states();
          var keysList =
              states.length == 0
                  ? List.of(
                      keys.getWaitKey().getBytes(),
                      keys.getActiveKey().getBytes(),
                      keys.getCompletedKey().getBytes(),
                      keys.getFailedKey().getBytes(),
                      keys.getDelayedKey().getBytes(),
                      keys.getJobDataKey().getBytes())
                  : Arrays.stream(states)
                      .map(this::getStateKey)
                      .map(String::getBytes)
                      .collect(Collectors.toList());

          keysList = new ArrayList<>(keysList);
          keysList.add(keys.getJobDataKey().getBytes());

          var argsList =
              List.of(
                  String.valueOf(options.start()).getBytes(),
                  String.valueOf(options.count()).getBytes(),
                  options.asc() ? "1".getBytes() : "0".getBytes());

          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return parseJobDataList(result);
        });
  }

  private String getStateKey(String state) {
    return switch (state.toLowerCase()) {
      case "wait", "waiting" -> keys.getWaitKey();
      case "active" -> keys.getActiveKey();
      case "completed" -> keys.getCompletedKey();
      case "failed" -> keys.getFailedKey();
      case "delayed" -> keys.getDelayedKey();
      default -> keys.getWaitKey();
    };
  }

  // =========================================================================
  // Delayed Jobs
  // =========================================================================

  @Override
  public CompletionStage<Boolean> moveToDelayed(String jobId, long timestamp, String targetQueue) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveToDelayed");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList =
              List.of(
                  jobId.getBytes(),
                  String.valueOf(timestamp).getBytes(),
                  targetQueue != null ? targetQueue.getBytes() : "".getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<Boolean> changeDelay(String jobId, long delay) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("changeDelay");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getJobDataKey().getBytes());
          var argsList = List.of(jobId.getBytes(), String.valueOf(delay).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<NextJobData> moveToActive(MoveToActiveOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveToActive");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getJobLogsKey().getBytes(),
                  keys.getJobProgressKey().getBytes(),
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getEventsKey().getBytes(),
                  keys.getRateLimiterKey().getBytes(),
                  keys.getRateLimiterMaxKey().getBytes());

          var argsList =
              List.of(
                  options.queueName().getBytes(),
                  options.queueQualifiedName().getBytes(),
                  String.valueOf(options.timestamp()).getBytes(),
                  String.valueOf(options.maxJobs()).getBytes(),
                  String.valueOf(options.lockDuration()).getBytes(),
                  options.token().getBytes(),
                  options.limiterKey() != null ? options.limiterKey().getBytes() : "".getBytes(),
                  String.valueOf(options.rateLimitMaxJobs()).getBytes(),
                  String.valueOf(options.rateLimitWindow()).getBytes());

          var result =
              executor.evalShaStringList(
                  script.name,
                  keysList.stream().map(String::valueOf).toList(),
                  argsList.stream().map(bytes -> new String(bytes)).toList());
          return parseNextJobData(result);
        });
  }

  // =========================================================================
  // Job Logs
  // =========================================================================

  @Override
  public CompletionStage<Void> addLog(String jobId, String log) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("addLog");
          var keysList = List.of(keys.getJobLogsKey().getBytes());
          var argsList = List.of(jobId.getBytes(), log.getBytes());
          executor.evalShaRaw(script.name, keysList, argsList);
          return null;
        });
  }

  @Override
  public CompletionStage<List<String>> getLogs(String jobId, int start, int end) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getRanges");
          var keysList = List.of(keys.getJobLogsKey().getBytes());
          var argsList =
              List.of(
                  jobId.getBytes(),
                  String.valueOf(start).getBytes(),
                  String.valueOf(end).getBytes());
          var result =
              executor.evalShaStringList(
                  script.name,
                  List.of(keys.getJobLogsKey()),
                  List.of(jobId, String.valueOf(start), String.valueOf(end)));
          return result;
        });
  }

  @Override
  public CompletionStage<Long> keepLogs(String jobId, int count) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getRanges");
          var keysList = List.of(keys.getJobLogsKey().getBytes());
          var argsList =
              List.of(jobId.getBytes(), "0".getBytes(), String.valueOf(-count - 1).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result);
        });
  }

  // =========================================================================
  // Dependencies
  // =========================================================================

  @Override
  public CompletionStage<Boolean> addParentJob(AddParentJobOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("addParentJob");
          var keysList =
              List.of(
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getJobDataKey().getBytes());
          var argsList =
              List.of(
                  options.parentId().getBytes(),
                  options.parentQueue().getBytes(),
                  options.childId().getBytes(),
                  options.childQueue().getBytes(),
                  options.childName().getBytes(),
                  options.childData().getBytes(),
                  options.childOpts().getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<Boolean> removeChildDependency(RemoveChildDependencyOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeChildDependency");
          var keysList =
              List.of(keys.getDependenciesKey().getBytes(), keys.getDependentsKey().getBytes());
          var argsList =
              List.of(
                  options.parentId().getBytes(),
                  options.parentQueue().getBytes(),
                  options.childId().getBytes(),
                  options.childQueue().getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<Boolean> releaseParentIfNoPendingDependencies(
      String parentId, String parentQueue) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("releaseParentIfNoPendingDependencies");
          var keysList =
              List.of(
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getWaitKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList = List.of(parentId.getBytes(), parentQueue.getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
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
          var keysList =
              List.of(
                  keys.getRepeatKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList =
              List.of(
                  options.schedulerId().getBytes(),
                  options.name().getBytes(),
                  options.data().getBytes(),
                  options.opts().getBytes(),
                  options.repeat().getBytes(),
                  String.valueOf(options.nextMillis()).getBytes(),
                  String.valueOf(options.prevMillis()).getBytes(),
                  String.valueOf(options.tzOffset()).getBytes());
          var result =
              executor.evalShaStringList(
                  script.name,
                  List.of(keys.getRepeatKey(), keys.getJobDataKey(), keys.getEventsKey()),
                  argsList.stream().map(bytes -> new String(bytes)).toList());
          return parseSchedulerResult(result);
        });
  }

  @Override
  public CompletionStage<Boolean> removeJobScheduler(String schedulerId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeJobScheduler");
          var keysList =
              List.of(
                  keys.getRepeatKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList = List.of(schedulerId.getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<SchedulerData> getJobScheduler(String schedulerId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getJobScheduler");
          var keysList = List.of(keys.getRepeatKey().getBytes());
          var argsList = List.of(schedulerId.getBytes());
          var result =
              executor.evalShaStringList(
                  script.name, List.of(keys.getRepeatKey()), List.of(schedulerId));
          return parseSchedulerData(result);
        });
  }

  @Override
  public CompletionStage<List<SchedulerData>> getJobSchedulers(int start, int end) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getRanges");
          var keysList = List.of(keys.getRepeatKey().getBytes());
          var argsList = List.of(String.valueOf(start).getBytes(), String.valueOf(end).getBytes());
          var result =
              executor.evalShaStringList(
                  script.name,
                  List.of(keys.getRepeatKey()),
                  List.of(String.valueOf(start), String.valueOf(end)));
          if (result == null || result.isEmpty()) return List.of();
          return List.of(parseSchedulerData(result));
        });
  }

  @Override
  public CompletionStage<Long> getSchedulersCount() {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getCounts");
          var keysList = List.of(keys.getRepeatKey().getBytes());
          var result =
              executor.evalShaLongList(script.name, List.of(keys.getRepeatKey()), List.of());
          return result.isEmpty() ? 0L : result.get(0);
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
          var keysList =
              List.of(keys.getRateLimiterKey().getBytes(), keys.getRateLimiterMaxKey().getBytes());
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
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getCompletedKey().getBytes(),
                  keys.getFailedKey().getBytes(),
                  keys.getDelayedKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getJobLogsKey().getBytes(),
                  keys.getJobProgressKey().getBytes(),
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getEventsKey().getBytes(),
                  keys.getRepeatKey().getBytes(),
                  keys.getRateLimiterKey().getBytes(),
                  keys.getRateLimiterMaxKey().getBytes(),
                  keys.getMetricsKey().getBytes(),
                  keys.getDeduplicationKey().getBytes(),
                  keys.getLockKey().getBytes(),
                  keys.getPriorityCounterKey().getBytes());
          var argsList =
              List.of(options.queueName().getBytes(), String.valueOf(options.count()).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result);
        });
  }

  // =========================================================================
  // Deduplication
  // =========================================================================

  @Override
  public CompletionStage<Boolean> removeDeduplicationKey(String key) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeDeduplicationKey");
          var keysList = List.of(keys.getDeduplicationKey().getBytes());
          var argsList = List.of(key.getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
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
          var keysList = List.of(keys.getJobDataKey().getBytes());
          var argsList = List.of(jobId.getBytes(), stackTrace.getBytes());
          executor.evalShaRaw(script.name, keysList, argsList);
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
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getFailedKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getJobLogsKey().getBytes(),
                  keys.getJobProgressKey().getBytes(),
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList =
              List.of(
                  options.jobId().getBytes(),
                  options.queueName().getBytes(),
                  options.newJobId() != null ? options.newJobId().getBytes() : "".getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toStringSafe(result);
        });
  }

  // =========================================================================
  // Worker Operations
  // =========================================================================

  @Override
  public CompletionStage<List<MarkerResult>> getNextDelayedJobTimestamp() {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("getRanges");
          var keysList = List.of(keys.getDelayedKey().getBytes());
          var argsList = List.of("0".getBytes(), "0".getBytes());
          var result =
              executor.evalShaStringList(
                  script.name, List.of(keys.getDelayedKey()), List.of("0", "0"));
          return result.stream()
              .map(
                  s -> {
                    var parts = s.split(":");
                    return new MarkerResult(parts[0], Double.parseDouble(parts[1]));
                  })
              .toList();
        });
  }

  @Override
  public CompletionStage<Long> moveStalledJobsToWait(MoveStalledJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveStalledJobsToWait");
          var keysList =
              List.of(
                  keys.getWaitKey().getBytes(),
                  keys.getActiveKey().getBytes(),
                  keys.getJobDataKey().getBytes(),
                  keys.getJobLogsKey().getBytes(),
                  keys.getJobProgressKey().getBytes(),
                  keys.getDependenciesKey().getBytes(),
                  keys.getDependentsKey().getBytes(),
                  keys.getEventsKey().getBytes());
          var argsList =
              List.of(
                  options.queueName().getBytes(),
                  options.queueQualifiedName().getBytes(),
                  String.valueOf(options.maxStalledCount()).getBytes(),
                  String.valueOf(options.stalledInterval()).getBytes(),
                  String.valueOf(options.timestamp()).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result);
        });
  }

  @Override
  public CompletionStage<Boolean> extendLock(String jobId, long token, long lockDuration) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("extendLock");
          var keysList = List.of(keys.getActiveKey().getBytes());
          var argsList =
              List.of(
                  jobId.getBytes(),
                  String.valueOf(token).getBytes(),
                  String.valueOf(lockDuration).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
        });
  }

  @Override
  public CompletionStage<List<String>> extendLocks(ExtendLocksOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("extendLocks");
          var keysList = List.of(keys.getActiveKey().getBytes());
          var argsList = new ArrayList<byte[]>();
          argsList.add(String.valueOf(options.token()).getBytes());
          argsList.add(String.valueOf(options.lockDuration()).getBytes());
          argsList.addAll(options.jobIds().stream().map(String::getBytes).toList());
          var result =
              executor.evalShaStringList(
                  script.name,
                  List.of(keys.getActiveKey()),
                  argsList.stream().map(bytes -> new String(bytes)).toList());
          return result;
        });
  }

  @Override
  public CompletionStage<Boolean> releaseLock(String jobId, long token) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("releaseLock");
          var keysList = List.of(keys.getActiveKey().getBytes());
          var argsList = List.of(jobId.getBytes(), String.valueOf(token).getBytes());
          var result = executor.evalShaRaw(script.name, keysList, argsList);
          return toLongSafe(result) == 1L;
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
        () -> connection.sync().zcard(keys.getWaitKey().getBytes()));
  }

  @Override
  public CompletionStage<Long> getActiveCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.sync().zcard(keys.getActiveKey().getBytes()));
  }

  @Override
  public CompletionStage<Long> getCompletedCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.sync().zcard(keys.getCompletedKey().getBytes()));
  }

  @Override
  public CompletionStage<Long> getFailedCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.sync().zcard(keys.getFailedKey().getBytes()));
  }

  @Override
  public CompletionStage<Long> getDelayedCount() {
    return CompletableFuture.supplyAsync(
        () -> connection.sync().zcard(keys.getDelayedKey().getBytes()));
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
                  .sync()
                  .xadd(
                      keys.getEventsKey().getBytes(),
                      "*".getBytes(),
                      "event".getBytes(),
                      event.getBytes());
          // Stream entry ID format is "timestamp-sequence", return timestamp part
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
        map.get("attemptsMade") != null ? Integer.parseInt(map.get("attemptsMade")) : 0,
        map.get("attempts") != null ? Integer.parseInt(map.get("attempts")) : 1,
        map.get("progress"),
        map.get("returnValue"),
        map.get("failedReason"),
        map.get("stackTrace"),
        map.get("processedOn") != null ? Long.parseLong(map.get("processedOn")) : 0,
        map.get("finishedOn") != null ? Long.parseLong(map.get("finishedOn")) : 0);
  }

  @SuppressWarnings("unchecked")
  private List<JobData> parseJobDataList(Object result) {
    if (result == null) return List.of();
    if (result instanceof List<?> list) {
      return list.stream()
          .filter(m -> m instanceof Map)
          .map(m -> parseJobData(null, (Map<String, String>) m))
          .filter(Objects::nonNull)
          .toList();
    }
    return List.of();
  }

  /**
   * Parses the nested reply of {@code getJobs-1.lua}: a list with one entry per requested state,
   * each holding {@code [jobId, flatHashFields]} tuples. The hash fields arrive as a flat
   * {@code [field, value, ...]} array because the script returns the raw {@code HGETALL} reply.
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

  private JobData parseJobDataFromState(Object result) {
    // Parse the complex state result
    return null; // TODO: implement
  }

  private MoveToFinishedResult parseMoveToFinishedResult(List<String> result) {
    if (result == null || result.isEmpty()) {
      return new MoveToFinishedResult(false, 0, 0, false, false);
    }
    return new MoveToFinishedResult(
        "1".equals(result.get(0)),
        result.size() > 1 ? Long.parseLong(result.get(1)) : 0,
        result.size() > 2 ? Long.parseLong(result.get(2)) : 0,
        result.size() > 3 && "1".equals(result.get(3)),
        result.size() > 4 && "1".equals(result.get(4)));
  }

  private NextJobData parseNextJobData(List<String> result) {
    if (result == null || result.isEmpty()) {
      return new NextJobData(null, null, 0, 0, null, null, null, null, 0, 0);
    }
    return new NextJobData(
        result.get(0), // jobId
        result.get(1), // name
        result.size() > 2 ? Long.parseLong(result.get(2)) : 0, // delay
        result.size() > 3 ? Long.parseLong(result.get(3)) : 0, // timestamp
        result.size() > 4 ? result.get(4) : null, // data
        result.size() > 5 ? result.get(5) : null, // opts
        result.size() > 6 ? result.get(6) : null, // returnValue
        result.size() > 7 ? result.get(7) : null, // failedReason
        result.size() > 8 ? Long.parseLong(result.get(8)) : 0, // processedOn
        result.size() > 9 ? Long.parseLong(result.get(9)) : 0 // finishedOn
        );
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
