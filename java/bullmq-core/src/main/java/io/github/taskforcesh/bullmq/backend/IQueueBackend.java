package io.github.taskforcesh.bullmq.backend;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;

import io.github.taskforcesh.bullmq.model.FlowJobNode;
import io.github.taskforcesh.bullmq.model.FlowNode;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.model.MarkerResult;
import io.github.taskforcesh.bullmq.model.MoveToFinishedResult;
import io.github.taskforcesh.bullmq.model.NextJobData;
import io.github.taskforcesh.bullmq.model.QueueKeys;
import io.github.taskforcesh.bullmq.model.SchedulerData;
import io.github.taskforcesh.bullmq.model.SchedulerResult;

/** Interface for queue backend operations. All methods delegate to Lua scripts for atomicity. */
public interface IQueueBackend {

  /** Queue name this backend is bound to. */
  default String getQueueName() {
    return getKeys().getName();
  }

  /** Key prefix this backend is bound to. */
  default String getPrefix() {
    return getKeys().getPrefix();
  }

  /**
   * Returns a backend bound to another queue (and optionally another prefix), sharing the same
   * underlying connection when the implementation allows it.
   *
   * @param queueName target queue name
   * @param prefix key prefix; implementations fall back to the current prefix when null
   */
  IQueueBackend forQueue(String queueName, String prefix);

  /** Splits a child node key ({@code prefix:queue:id}) into its parts. */
  io.github.taskforcesh.bullmq.model.NodeKeyParts parseNodeKey(String key);

  // Connection lifecycle
  void connect();

  void connectBlocking();

  /**
   * Gets the blocking connection for XREAD BLOCK operations.
   *
   * @return Blocking connection or null if not connected
   */
  io.lettuce.core.api.StatefulConnection<byte[], byte[]> getBlockingConnection();

  void waitUntilReady(java.time.Duration timeout, java.time.Duration interval);

  boolean ping();

  void close();

  // Job operations
  CompletionStage<String> addJob(AddJobOptions options);

  /**
   * Adds a whole job tree atomically. Nodes keep their own queue/prefix identity and every ID is
   * allocated before insertion so children can reference their parent.
   */
  CompletionStage<FlowJobNode> addFlow(FlowNode flow);

  /** Attaches children to an existing parent atomically, without recreating the parent. */
  CompletionStage<List<FlowJobNode>> addChildrenFlow(
      String parentId, String parentQueue, String prefix, List<FlowNode> children);

  CompletionStage<List<String>> addJobs(List<AddJobOptions> optionsList);

  CompletionStage<JobData> getJob(String jobId);

  CompletionStage<List<JobData>> getJobs(List<String> jobIds);

  CompletionStage<JobData> getJobFromAnyState(String jobId);

  CompletionStage<JobData> getJobFromAnyStateRaw(String jobId);

  CompletionStage<JobData> getJobFromAnyStateRawWithMetadata(String jobId);

  CompletionStage<Boolean> updateJobData(String jobId, String data);

  CompletionStage<Boolean> updateJobProgress(String jobId, Object progress);

  CompletionStage<Boolean> changeJobPriority(String jobId, int priority);

  CompletionStage<Boolean> promoteJob(String jobId);

  CompletionStage<Boolean> retryJob(String jobId, String queueName, int maxJobs);

  /** Requeues an active job while retaining the lock-aware shared script contract. */
  CompletionStage<Long> moveJobFromActiveToWait(String jobId, String token);

  /**
   * Retries a locked active job by moving it back to wait, incrementing its attempt counter and
   * updating the failure fields atomically.
   */
  CompletionStage<Boolean> retryActiveJob(
      String jobId, boolean lifo, String token, String failedReason, String stackTrace);

  CompletionStage<MoveToFinishedResult> moveToFinished(MoveToFinishedOptions options);

  CompletionStage<Boolean> removeJob(String jobId, boolean removeChildren);

  CompletionStage<Long> removeJobs(RemoveJobsOptions options);

  CompletionStage<Long> cleanJobs(CleanJobsOptions options);

  CompletionStage<Long> drainJobs(DrainJobsOptions options);

  CompletionStage<Boolean> pauseQueue(boolean paused);

  CompletionStage<Boolean> isPaused();

  CompletionStage<JobCounts> getJobCounts();

  CompletionStage<JobCounts> getJobCountsPerPriority(int priority);

  CompletionStage<DependencyCounts> getDependencyCounts(String jobId);

  /** Returns dependency node keys for a parent job (processed, unprocessed, failed and ignored). */
  CompletionStage<List<String>> getDependencyKeys(String jobId, int count);

  /** Returns the processed children values map for a parent job. */
  CompletionStage<Map<String, String>> getProcessedChildrenValues(String jobId);

  /** Returns the ignored children failures map for a parent job. */
  CompletionStage<Map<String, String>> getIgnoredChildrenFailures(String jobId);

  /** Removes all unprocessed children of a job. */
  CompletionStage<Boolean> removeUnprocessedChildren(String jobId);

  /** Moves an active job to wait for its pending children. */
  CompletionStage<Boolean> moveToWaitingChildren(String jobId, String token, String childKey);

  /** Bulk retries jobs in a finished state (failed/completed) or moves delayed jobs to wait. */
  CompletionStage<Long> moveJobsToWait(String state, int count, long timestamp);

  // State operations
  CompletionStage<JobState> getState(String jobId);

  CompletionStage<List<JobData>> getJobsByState(GetJobsOptions options);

  CompletionStage<List<JobData>> getJobsByStatePaginated(GetJobsPaginatedOptions options);

  // Delayed jobs
  /** Moves an active job to delayed using the owning lock token. */
  CompletionStage<MoveToFinishedResult> moveToDelayed(MoveToDelayedOptions options);

  /** Legacy convenience overload; does not own a lock token. */
  default CompletionStage<Boolean> moveToDelayed(String jobId, long timestamp, String targetQueue) {
    return moveToDelayed(
            new MoveToDelayedOptions(
                jobId, timestamp, 0, "0", false, null, false, 30000, "bull", null))
        .thenApply(result -> result != null && result.finished);
  }

  CompletionStage<Boolean> changeDelay(String jobId, long delay);

  CompletionStage<NextJobData> moveToActive(MoveToActiveOptions options);

  // Job logs
  CompletionStage<Void> addLog(String jobId, String log);

  /** Appends a log row and returns the resulting log count, trimming to keepLogs when positive. */
  CompletionStage<Long> addLogWithCount(String jobId, String log, int keepLogs);

  CompletionStage<List<String>> getLogs(String jobId, int start, int end);

  CompletionStage<Long> keepLogs(String jobId, int count);

  // Dependencies
  CompletionStage<Boolean> addParentJob(AddParentJobOptions options);

  CompletionStage<Boolean> removeChildDependency(RemoveChildDependencyOptions options);

  CompletionStage<Boolean> releaseParentIfNoPendingDependencies(
      String parentId, String parentQueue);

  // Scheduler
  CompletionStage<SchedulerResult> upsertJobScheduler(UpsertJobSchedulerOptions options);

  CompletionStage<Boolean> removeJobScheduler(String schedulerId);

  CompletionStage<SchedulerData> getJobScheduler(String schedulerId);

  CompletionStage<List<SchedulerData>> getJobSchedulers(int start, int end);

  CompletionStage<Long> getSchedulersCount();

  /** Returns whether a scheduler id is registered in this queue. */
  CompletionStage<Boolean> isJobScheduler(String schedulerId);

  /** Advances a scheduler to its next iteration without changing its template. */
  CompletionStage<String> updateJobSchedulerNextMillis(
      String schedulerId,
      long nextMillis,
      String templateData,
      java.util.Map<String, Object> delayedJobOpts,
      String producerId);

  // Rate limiting
  CompletionStage<Long> getRateLimitTtl(int maxJobs, long windowMs);

  CompletionStage<Boolean> isRateLimited(String key, int maxJobs, long windowMs);

  /** Manually rate limits the queue for {@code expireMs} milliseconds. */
  CompletionStage<Void> setRateLimit(long expireMs);

  /** Removes the manual rate limit key, returning whether it existed. */
  CompletionStage<Boolean> removeRateLimitKey();

  // Metrics
  CompletionStage<MetricsData> getMetrics();

  // Obliterate
  CompletionStage<Long> obliterate(ObliterateOptions options);

  // Deduplication
  CompletionStage<Boolean> removeDeduplicationKey(String key);

  /** Removes the deduplication key only when it still points to the given job id. */
  CompletionStage<Long> removeDeduplicationKey(String deduplicationId, String jobId);

  // Stack trace
  CompletionStage<Void> saveStacktrace(String jobId, String stackTrace);

  // Reprocess
  CompletionStage<String> reprocessJob(ReprocessJobOptions options);

  // Worker operations
  CompletionStage<List<MarkerResult>> getNextDelayedJobTimestamp();

  /**
   * Blocks up to {@code blockTimeoutSeconds} waiting for a marker on the queue marker key.
   *
   * @param blockTimeoutSeconds server-side block timeout in seconds
   * @return the popped marker result, or {@code null} when the timeout elapses
   */
  CompletionStage<MarkerResult> waitForJob(double blockTimeoutSeconds);

  CompletionStage<Long> moveStalledJobsToWait(MoveStalledJobsOptions options);

  CompletionStage<Boolean> extendLock(String jobId, String token, long lockDuration);

  CompletionStage<List<String>> extendLocks(ExtendLocksOptions options);

  CompletionStage<Boolean> releaseLock(String jobId, String token);

  // Queue operations
  CompletionStage<Boolean> isQueuePaused();

  CompletionStage<Long> getQueueSize(String queueName);

  CompletionStage<Long> getWaitingCount();

  CompletionStage<Long> getActiveCount();

  CompletionStage<Long> getCompletedCount();

  CompletionStage<Long> getFailedCount();

  CompletionStage<Long> getDelayedCount();

  // Events
  CompletionStage<Long> addEvent(String event);

  // Relayer (for multi-queue)
  CompletionStage<RelayRegisterResult> relayRegisterNode(RelayRegisterOptions options);

  CompletionStage<RelayUnregisterResult> relayUnregisterNode(String nodeId);

  CompletionStage<RelayHeartbeatResult> relayHeartbeat(RelayHeartbeatOptions options);

  CompletionStage<RelayGetResult> relayGet(RelayGetOptions options);

  CompletionStage<RelayPublishResult> relayPublish(RelayPublishOptions options);

  CompletionStage<RelaySubscribeResult> relaySubscribe(RelaySubscribeOptions options);

  CompletionStage<RelayReadInboxResult> relayReadInbox(RelayReadInboxOptions options);

  CompletionStage<RelayAckResult> relayAckInbox(RelayAckOptions options);

  CompletionStage<RelayTrimResult> relayTrimInbox(RelayTrimOptions options);

  CompletionStage<RelaySweepResult> relaySweep(RelaySweepOptions options);

  CompletionStage<RelayTouchResult> relayTouchNamespace(RelayTouchOptions options);

  CompletionStage<RelayGetNamespacesResult> relayGetNamespaces();

  CompletionStage<RelayDeleteRetainedResult> relayDeleteRetained(
      RelayDeleteRetainedOptions options);

  CompletionStage<RelayRemoveEndpointResult> relayRemoveEndpoint(
      RelayRemoveEndpointOptions options);

  // Keys
  String getQualifiedName();

  QueueKeys getKeys();
}
