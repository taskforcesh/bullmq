package io.github.taskforcesh.bullmq.backend.redis;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;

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


          var keysList = keyList.stream().map(key -> key.getBytes()).toList();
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
            var job = parseJobDataFromMap(jobId, connection.hashes().hgetall(keys.getJobKey(jobId).getBytes()));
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
          var result = executor.evalShaInteger(script.name,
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
          var result = executor.evalShaInteger(script.name,
              List.of(keys.getJobKey(jobId).getBytes(), keys.getEventsKey().getBytes(), keys.getMetaKey().getBytes()),
              List.of(jobId.getBytes(), progressStr.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
          return result == 0L;
        });
  }

  @Override
  public CompletionStage<Boolean> changeJobPriority(String jobId, int priority) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("changePriority");
          // KEYS: wait, paused, meta, prioritized, active, pc, marker
          var keysList = List.of(
              keys.getWaitKey().getBytes(),
              keys.getPausedKey().getBytes(),
              keys.getMetaKey().getBytes(),
              keys.getPrioritizedKey().getBytes(),
              keys.getActiveKey().getBytes(),
              keys.getPriorityCounterKey().getBytes(),
              keys.getMarkerKey().getBytes());
          // ARGV: priority, prefix(base), jobId, lifo
          var argsList = List.of(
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
          var keysList = List.of(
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
          var script = registry.require("retryJob");
          // KEYS: active, wait, paused, job, meta, events, delayed, prioritized, pc, marker, stalled
          var keysList = List.of(
              keys.getActiveKey().getBytes(),
              keys.getWaitKey().getBytes(),
              keys.getPausedKey().getBytes(),
              keys.getJobKey(jobId).getBytes(),
              keys.getMetaKey().getBytes(),
              keys.getEventsKey().getBytes(),
              keys.getDelayedKey().getBytes(),
              keys.getPrioritizedKey().getBytes(),
              keys.getPriorityCounterKey().getBytes(),
              keys.getMarkerKey().getBytes(),
              keys.getStalledKey().getBytes());
          // ARGV: key prefix, timestamp, pushCmd, jobId, token, optional fields
          var argsList = List.of(
              keys.getBaseKey().getBytes(),
              String.valueOf(System.currentTimeMillis()).getBytes(),
              "RPUSH".getBytes(),
              jobId.getBytes(),
              "0".getBytes());
          var result = executor.evalShaInteger(script.name, keysList, argsList);
          return result == 0L;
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
                  bytes(jobId),
                  bytes(token != null ? token : "0"),
                  bytes(keys.getJobKey(jobId)));
          return executor.evalShaInteger(
              script.name, keyList.stream().map(key -> bytes(key)).toList(), args);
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
            args.add(msgPackSerializer.serialize(fields));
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
          var argsList = List.of(jobId.getBytes(), removeChildren ? "1".getBytes() : "0".getBytes(), keys.getBaseKey().getBytes());
          var result = executor.evalShaInteger(script.name, keysList, argsList);
          return result == 1L;
        });
  }

  @Override
  public CompletionStage<Long> removeJobs(RemoveJobsOptions options) {
    long grace = options.timestamp() > 0 ? options.timestamp() : 0L;
    return cleanJobs(new CleanJobsOptions(options.queueName(), (int) Math.min(Integer.MAX_VALUE, grace), options.count(), options.state(), 0L));
  }

  @Override
  public CompletionStage<Long> cleanJobs(CleanJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("cleanJobsInSet");
          String state = options.state() == null ? "completed" : options.state();
          String setKey = keys.getStateKey(state);
          var keysList = List.of(setKey.getBytes(), keys.getEventsKey().getBytes(), keys.getRepeatKey().getBytes());
          long timestamp = System.currentTimeMillis() - Math.max(0, options.graceTime());
          var argsList = List.of(keys.getBaseKey().getBytes(), String.valueOf(timestamp).getBytes(), String.valueOf(options.limit()).getBytes(), state.getBytes());
          var result = executor.evalShaRawFull(script.name, keysList, argsList);
          if (result instanceof List<?> l && !l.isEmpty()) return toLongSafe(l.get(0));
          return toLongSafe(result);
        });
  }

  @Override
  public CompletionStage<Long> drainJobs(DrainJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("drain");
          // KEYS: wait, paused, delayed, prioritized, jobschedulers
          var keysList = List.of(keys.getWaitKey().getBytes(), keys.getPausedKey().getBytes(), keys.getDelayedKey().getBytes(), keys.getPrioritizedKey().getBytes(), keys.getRepeatKey().getBytes());
          var argsList = List.of(keys.getBaseKey().getBytes(), "1".getBytes());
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
          var argsList = List.of(paused ? "paused" : "resumed");
          var result = executor.evalShaRawFullString(script.name, keysList, argsList);
          return toLongSafe(result) == 0L;
        });
  }

  @Override
  public CompletionStage<Boolean> isPaused() {
    return CompletableFuture.supplyAsync(
        () -> {
          var result = connection.hashes().hexists(keys.getMetaKey().getBytes(), "paused".getBytes());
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
          var result = executor.evalShaRawFull(script.name,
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
          // KEYS: dependencies, processed; ARGV: jobId
          var result = executor.evalShaRawFull(script.name,
              List.of(keys.getDependenciesKey(jobId).getBytes(), (keys.getJobKey(jobId) + ":processed").getBytes()),
              List.of(jobId.getBytes()));
          var values = toLongList(result);
          return new DependencyCounts(valueAt(values, 0), valueAt(values, 1));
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
  public CompletionStage<MoveToFinishedResult> moveToDelayed(MoveToDelayedOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveToDelayed");
          long timestamp = System.currentTimeMillis();

          // KEYS: marker, active, prioritized, delayed, job, events, meta, stalled, wait, limiter, pc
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
          args.add(msgPackSerializer.serialize(fields));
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
              executor.evalShaRawFull(script.name, keyList.stream().map(key -> bytes(key)).toList(), args);
          return parseMoveToFinishedResult(result, timestamp);
        });
  }

  @Override
  public CompletionStage<Boolean> changeDelay(String jobId, long delay) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("changeDelay");
          // KEYS: delayed, meta, marker, events
          var keysList = List.of(
              keys.getDelayedKey().getBytes(),
              keys.getMetaKey().getBytes(),
              keys.getMarkerKey().getBytes(),
              keys.getEventsKey().getBytes());
          // ARGV: delay, timestamp, jobId, jobKey
          var argsList = List.of(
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
          // KEYS: wait, active, prioritized, events, stalled, limiter, delayed, paused, meta, pc, marker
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
                  String.valueOf(options.timestamp()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                  msgPackSerializer.serialize(packed));

          var result = executor.evalShaRawFull(script.name, keyList.stream().map(k -> k.getBytes()).toList(), argsList);
          return parseMoveToActiveResult(result);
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
          // KEYS: jobKey, logsKey; ARGV: id, log, keepLogs
          var keysList = List.of(keys.getJobKey(jobId).getBytes(), keys.getJobLogsKey(jobId).getBytes());
          var argsList = List.of(jobId.getBytes(), log.getBytes(), "".getBytes());
          executor.evalShaRaw(script.name, keysList, argsList);
          return null;
        });
  }

  @Override
  public CompletionStage<List<String>> getLogs(String jobId, int start, int end) {
    return CompletableFuture.supplyAsync(
        () -> {
          // Use LRANGE directly on logs list for simplicity/correctness
          var list = connection.lists().lrange(keys.getJobLogsKey(jobId).getBytes(), start, end);
          if (list == null) return List.<String>of();
          return list.stream().map(b -> new String(b, java.nio.charset.StandardCharsets.UTF_8)).toList();
        });
  }

  @Override
  public CompletionStage<Long> keepLogs(String jobId, int count) {
    return CompletableFuture.supplyAsync(
        () -> {
          connection.lists().ltrim(keys.getJobLogsKey(jobId).getBytes(), -count, -1);
          return (long) count;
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
          // KEYS: repeat, delayed, wait, paused, meta, prioritized, marker, id, events, pc, active
          var keyList = List.of(keys.getRepeatKey(), keys.getDelayedKey(), keys.getWaitKey(), keys.getPausedKey(), keys.getMetaKey(), keys.getPrioritizedKey(), keys.getMarkerKey(), keys.getIdKey(), keys.getEventsKey(), keys.getPriorityCounterKey(), keys.getActiveKey());
          // ARGV: nextMillis, msgpacked scheduler opts, schedulerId, templateDataJson, msgpacked template opts, msgpacked delayed opts, timestamp, prefix, producerKey
          Map<String,Object> schedulerOpts = new java.util.HashMap<>();
          // options.repeat() is JSON string; pass basic fields
          schedulerOpts.put("pattern", null);
          schedulerOpts.put("every", null);
          // try to parse simple repeat json for 'every'/'pattern'
          String repeat = options.repeat();
          if (repeat != null) {
            try {
              var mEvery = java.util.regex.Pattern.compile("\"every\"\\s*:\\s*(\\d+)").matcher(repeat);
              if (mEvery.find()) schedulerOpts.put("every", Long.parseLong(mEvery.group(1)));
            } catch (Exception ignored) {}
            try {
              var mPattern = java.util.regex.Pattern.compile("\"pattern\"\\s*:\\s*\"([^\"]+)\"").matcher(repeat);
              if (mPattern.find()) schedulerOpts.put("pattern", mPattern.group(1));
            } catch (Exception ignored) {}
          }
          Map<String,Object> templateOpts = new java.util.HashMap<>();
          Map<String,Object> delayedOpts = new java.util.HashMap<>();
          var args = new ArrayList<byte[]>();
          args.add(String.valueOf(options.nextMillis()).getBytes());
          args.add(msgPackSerializer.serialize(schedulerOpts));
          args.add((options.schedulerId() == null ? "" : options.schedulerId()).getBytes());
          args.add((options.data() == null ? "{}" : options.data()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
          args.add(msgPackSerializer.serialize(templateOpts));
          args.add(msgPackSerializer.serialize(delayedOpts));
          args.add(String.valueOf(System.currentTimeMillis()).getBytes());
          args.add(keys.getBaseKey().getBytes());
          args.add("".getBytes());
          var result = executor.evalShaRawFull(script.name, keyList.stream().map(String::getBytes).toList(), args);
          String jobId = toStringSafe(result);
          return new SchedulerResult(jobId, options.nextMillis());
        });
  }

  @Override
  public CompletionStage<Boolean> removeJobScheduler(String schedulerId) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("removeJobScheduler");
          // KEYS: repeat, delayed, events
          var keysList = List.of(keys.getRepeatKey().getBytes(), keys.getDelayedKey().getBytes(), keys.getEventsKey().getBytes());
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
          var result = executor.evalShaRawFullString(script.name, List.of(keys.getRepeatKey()), List.of(schedulerId));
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
            out.add(new SchedulerData(List.of("name", id), (long) tv.getScore()));
          }
          return out;
        });
  }

  @Override
  public CompletionStage<Long> getSchedulersCount() {
    return CompletableFuture.supplyAsync(() -> connection.zsets().zcard(keys.getRepeatKey().getBytes()));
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
          var argsList = List.of(String.valueOf(maxJobs).getBytes(), String.valueOf(windowMs).getBytes());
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
          var keysList = List.of(keys.getMetaKey().getBytes(), keys.getBaseKey().getBytes());
          var argsList = List.of(String.valueOf(options.count()).getBytes(), "".getBytes());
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
          // KEYS: dedup key (actual key value passed)
          var result = executor.evalShaInteger(script.name,
              List.of(keys.getDeduplicationKey(key).getBytes()),
              List.of());
          return result == 1L;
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
          executor.evalShaInteger(script.name,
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
  public CompletionStage<Long> moveStalledJobsToWait(MoveStalledJobsOptions options) {
    return CompletableFuture.supplyAsync(
        () -> {
          var script = registry.require("moveStalledJobsToWait");
          // KEYS: stalled, wait, active, stalled-check, meta, paused, marker, events, repeat
          var keysList = List.of(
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
          var argsList = List.of(
              String.valueOf(options.maxStalledCount()).getBytes(),
              keys.getBaseKey().getBytes(),
              String.valueOf(options.timestamp() > 0 ? options.timestamp() : System.currentTimeMillis()).getBytes(),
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
          var keysList = List.of(keys.getLockKey(jobId).getBytes(), keys.getStalledKey().getBytes());
          var argsList = List.of(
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
          var result = executor.evalShaRawFull(script.name, List.of(keys.getStalledKey().getBytes()), args);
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
                      java.util.Collections.singletonMap("event".getBytes(), event == null ? "".getBytes() : event.getBytes()));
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

  private int parseAttemptsMade(Map<String, String> map) {
    String value = map.get("attemptsMade");
    if (value == null) value = map.get("atm");
    return (int) parseLongField(value, 0L);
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
        map.get("returnValue"),
        map.get("failedReason"),
        map.get("stackTrace"),
        map.get("processedOn") != null ? Long.parseLong(map.get("processedOn")) : 0,
        map.get("finishedOn") != null ? Long.parseLong(map.get("finishedOn")) : 0,
        map.get("rjk"),
        map.get("defa"),
        parseLongField(map.get("ats"), 0L) > 0 ? (int) parseLongField(map.get("ats"), 0L) : 0);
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
      return NextJobData.builder()
          .rateLimitDelay(rateLimitDelay)
          .delayUntil(delayUntil)
          .build();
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
    try { return Long.parseLong(v); } catch (Exception e) { return def; }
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
