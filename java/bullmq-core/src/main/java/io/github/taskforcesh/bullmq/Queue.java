package io.github.taskforcesh.bullmq;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;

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
import io.github.taskforcesh.bullmq.backend.MoveToFinishedOptions;
import io.github.taskforcesh.bullmq.backend.ObliterateOptions;
import io.github.taskforcesh.bullmq.backend.RemoveChildDependencyOptions;
import io.github.taskforcesh.bullmq.backend.RemoveJobsOptions;
import io.github.taskforcesh.bullmq.backend.UpsertJobSchedulerOptions;
import io.github.taskforcesh.bullmq.model.JobData;
import io.github.taskforcesh.bullmq.model.JobState;
import io.github.taskforcesh.bullmq.model.MarkerResult;
import io.github.taskforcesh.bullmq.model.MoveToFinishedResult;
import io.github.taskforcesh.bullmq.model.NextJobData;
import io.github.taskforcesh.bullmq.model.QueueKeys;
import io.github.taskforcesh.bullmq.model.SchedulerData;
import io.github.taskforcesh.bullmq.model.SchedulerResult;
import io.github.taskforcesh.bullmq.opts.QueueEventsOptions;
import io.github.taskforcesh.bullmq.opts.WorkerOptions;

/** High-level queue API. Provides job management, queue operations, and worker creation. */
public final class Queue {

  private final IQueueBackend backend;
  private final String name;
  private final String prefix;
  private final QueueKeys keys;

  /**
   * Creates a new Queue instance.
   *
   * @param backend Backend implementation
   * @param name Queue name
   * @param prefix Key prefix (default: "bull")
   */
  public Queue(IQueueBackend backend, String name, String prefix) {
    this.backend = backend;
    this.name = name;
    this.prefix = prefix;
    this.keys = new QueueKeys(prefix, name);
  }

  /** Creates a Queue with default "bull" prefix. */
  public Queue(IQueueBackend backend, String name) {
    this(backend, name, "bull");
  }

  /** Gets the queue name. */
  public String getName() {
    return name;
  }

  /** Gets the qualified queue name (with prefix). */
  public String getQualifiedName() {
    return keys.getQualifiedName();
  }

  /** Gets the queue keys. */
  public QueueKeys getKeys() {
    return keys;
  }

  /** Gets the backend implementation. */
  public IQueueBackend getBackend() {
    return backend;
  }

  // =========================================================================
  // Job Operations
  // =========================================================================

  /**
   * Adds a job to the queue.
   *
   * @param options Job options
   * @return CompletionStage with the job ID
   */
  public CompletionStage<String> addJob(AddJobOptions options) {
    return backend.addJob(options);
  }

  /**
   * Adds a job with minimal options.
   *
   * @param name Job name
   * @param data Job data (JSON string)
   * @return CompletionStage with the job ID
   */
  public CompletionStage<String> addJob(String name, String data) {
    return addJob(
        new AddJobOptions(
            name,
            data,
            null,
            null,
            System.currentTimeMillis(),
            0,
            0,
            1,
            null,
            false,
            null,
            null,
            0,
            0,
            0,
            null,
            null,
            null,
            0));
  }

  /**
   * Adds multiple jobs in a batch.
   *
   * @param optionsList List of job options
   * @return CompletionStage with list of job IDs
   */
  public CompletionStage<List<String>> addJobs(List<AddJobOptions> optionsList) {
    return backend.addJobs(optionsList);
  }

  /**
   * Gets a job by ID.
   *
   * @param jobId Job ID
   * @return CompletionStage with JobData
   */
  public CompletionStage<JobData> getJob(String jobId) {
    return backend.getJob(jobId);
  }

  /**
   * Gets a job by ID and wraps it in a Job object.
   *
   * @param jobId Job ID
   * @return CompletionStage with Job
   */
  public CompletionStage<Job> getJobAsJob(String jobId) {
    return backend.getJob(jobId).thenApply(data -> new Job(backend, jobId, name, data));
  }

  /**
   * Gets multiple jobs by IDs.
   *
   * @param jobIds List of job IDs
   * @return CompletionStage with list of JobData
   */
  public CompletionStage<List<JobData>> getJobs(List<String> jobIds) {
    return backend.getJobs(jobIds);
  }

  /**
   * Gets a job from any state (wait, active, completed, failed, delayed).
   *
   * @param jobId Job ID
   * @return CompletionStage with JobData
   */
  public CompletionStage<JobData> getJobFromAnyState(String jobId) {
    return backend.getJobFromAnyState(jobId);
  }

  /**
   * Updates job data.
   *
   * @param jobId Job ID
   * @param data New job data
   */
  public CompletionStage<Boolean> updateJobData(String jobId, String data) {
    return backend.updateJobData(jobId, data);
  }

  /**
   * Updates job progress.
   *
   * @param jobId Job ID
   * @param progress Progress value
   */
  public CompletionStage<Boolean> updateJobProgress(String jobId, Object progress) {
    return backend.updateJobProgress(jobId, progress);
  }

  /**
   * Changes job priority.
   *
   * @param jobId Job ID
   * @param priority New priority
   */
  public CompletionStage<Boolean> changeJobPriority(String jobId, int priority) {
    return backend.changeJobPriority(jobId, priority);
  }

  /**
   * Promotes a delayed job to wait list.
   *
   * @param jobId Job ID
   */
  public CompletionStage<Boolean> promoteJob(String jobId) {
    return backend.promoteJob(jobId);
  }

  /**
   * Retries a failed job.
   *
   * @param jobId Job ID
   * @param maxJobs Maximum jobs to process
   */
  public CompletionStage<Boolean> retryJob(String jobId, int maxJobs) {
    return backend.retryJob(jobId, name, maxJobs);
  }

  /**
   * Moves job to finished state.
   *
   * @param options Finish options
   */
  public CompletionStage<MoveToFinishedResult> moveToFinished(MoveToFinishedOptions options) {
    return backend.moveToFinished(options);
  }

  /**
   * Removes a job.
   *
   * @param jobId Job ID
   * @param removeChildren Whether to remove children
   */
  public CompletionStage<Boolean> removeJob(String jobId, boolean removeChildren) {
    return backend.removeJob(jobId, removeChildren);
  }

  /**
   * Removes multiple jobs by criteria.
   *
   * @param options Remove options
   */
  public CompletionStage<Long> removeJobs(RemoveJobsOptions options) {
    return backend.removeJobs(options);
  }

  /**
   * Cleans old jobs from completed/failed sets.
   *
   * @param options Clean options
   */
  public CompletionStage<Long> cleanJobs(CleanJobsOptions options) {
    return backend.cleanJobs(options);
  }

  /**
   * Drains jobs from the queue.
   *
   * @param options Drain options
   */
  public CompletionStage<Long> drainJobs(DrainJobsOptions options) {
    return backend.drainJobs(options);
  }

  /**
   * Pauses or resumes the queue.
   *
   * @param paused True to pause, false to resume
   */
  public CompletionStage<Boolean> pause(boolean paused) {
    return backend.pauseQueue(paused);
  }

  /** Checks if queue is paused. */
  public CompletionStage<Boolean> isPaused() {
    return backend.isPaused();
  }

  /** Gets job counts for all states. */
  public CompletionStage<JobCounts> getJobCounts() {
    return backend.getJobCounts();
  }

  /** Gets job counts for a specific priority. */
  public CompletionStage<JobCounts> getJobCountsPerPriority(int priority) {
    return backend.getJobCountsPerPriority(priority);
  }

  // =========================================================================
  // State Operations
  // =========================================================================

  /**
   * Gets the state of a job.
   *
   * @param jobId Job ID
   */
  public CompletionStage<JobState> getState(String jobId) {
    return backend.getState(jobId);
  }

  /**
   * Gets jobs by state with pagination.
   *
   * @param options Get jobs options
   */
  public CompletionStage<List<JobData>> getJobsByState(GetJobsOptions options) {
    return backend.getJobsByState(options);
  }

  /**
   * Gets jobs by state with pagination (cursor-based).
   *
   * @param options Paginated get jobs options
   */
  public CompletionStage<List<JobData>> getJobsByStatePaginated(GetJobsPaginatedOptions options) {
    return backend.getJobsByStatePaginated(options);
  }

  // =========================================================================
  // Delayed Jobs
  // =========================================================================

  /**
   * Moves a job to delayed state.
   *
   * @param jobId Job ID
   * @param timestamp Timestamp when job should be processed (ms since epoch)
   * @param targetQueue Optional target queue
   */
  public CompletionStage<Boolean> moveToDelayed(String jobId, long timestamp, String targetQueue) {
    return backend.moveToDelayed(jobId, timestamp, targetQueue);
  }

  /**
   * Changes the delay of a delayed job.
   *
   * @param jobId Job ID
   * @param delay New delay in milliseconds
   */
  public CompletionStage<Boolean> changeDelay(String jobId, long delay) {
    return backend.changeDelay(jobId, delay);
  }

  /**
   * Moves next available job to active (worker use).
   *
   * @param options Move to active options
   */
  public CompletionStage<NextJobData> moveToActive(MoveToActiveOptions options) {
    return backend.moveToActive(options);
  }

  // =========================================================================
  // Job Logs
  // =========================================================================

  /**
   * Adds a log entry to a job.
   *
   * @param jobId Job ID
   * @param log Log message
   */
  public CompletionStage<Void> addLog(String jobId, String log) {
    return backend.addLog(jobId, log);
  }

  /**
   * Gets logs for a job.
   *
   * @param jobId Job ID
   * @param start Start index
   * @param end End index
   */
  public CompletionStage<List<String>> getLogs(String jobId, int start, int end) {
    return backend.getLogs(jobId, start, end);
  }

  /**
   * Keeps only the last N logs for a job.
   *
   * @param jobId Job ID
   * @param count Number of logs to keep
   */
  public CompletionStage<Long> keepLogs(String jobId, int count) {
    return backend.keepLogs(jobId, count);
  }

  // =========================================================================
  // Dependencies (Flows)
  // =========================================================================

  /**
   * Adds a parent-child dependency.
   *
   * @param options Parent job options
   */
  public CompletionStage<Boolean> addParentJob(AddParentJobOptions options) {
    return backend.addParentJob(options);
  }

  /**
   * Removes a child dependency.
   *
   * @param options Remove child dependency options
   */
  public CompletionStage<Boolean> removeChildDependency(RemoveChildDependencyOptions options) {
    return backend.removeChildDependency(options);
  }

  /**
   * Releases parent if no pending dependencies.
   *
   * @param parentId Parent job ID
   * @param parentQueue Parent queue name
   */
  public CompletionStage<Boolean> releaseParentIfNoPendingDependencies(
      String parentId, String parentQueue) {
    return backend.releaseParentIfNoPendingDependencies(parentId, parentQueue);
  }

  /**
   * Gets dependency counts for a job.
   *
   * @param jobId Job ID
   */
  public CompletionStage<DependencyCounts> getDependencyCounts(String jobId) {
    return backend.getDependencyCounts(jobId);
  }

  // =========================================================================
  // Scheduler (Repeatable Jobs)
  // =========================================================================

  /**
   * Upserts a job scheduler (repeatable job).
   *
   * @param options Scheduler options
   */
  public CompletionStage<SchedulerResult> upsertJobScheduler(UpsertJobSchedulerOptions options) {
    return backend.upsertJobScheduler(options);
  }

  /**
   * Removes a job scheduler.
   *
   * @param schedulerId Scheduler ID
   */
  public CompletionStage<Boolean> removeJobScheduler(String schedulerId) {
    return backend.removeJobScheduler(schedulerId);
  }

  /**
   * Gets a job scheduler.
   *
   * @param schedulerId Scheduler ID
   */
  public CompletionStage<SchedulerData> getJobScheduler(String schedulerId) {
    return backend.getJobScheduler(schedulerId);
  }

  /**
   * Gets job schedulers with pagination.
   *
   * @param start Start index
   * @param end End index
   */
  public CompletionStage<List<SchedulerData>> getJobSchedulers(int start, int end) {
    return backend.getJobSchedulers(start, end);
  }

  /** Gets total schedulers count. */
  public CompletionStage<Long> getSchedulersCount() {
    return backend.getSchedulersCount();
  }

  // =========================================================================
  // Rate Limiting
  // =========================================================================

  /**
   * Gets rate limit TTL.
   *
   * @param maxJobs Maximum jobs in window
   * @param windowMs Window in milliseconds
   */
  public CompletionStage<Long> getRateLimitTtl(int maxJobs, long windowMs) {
    return backend.getRateLimitTtl(maxJobs, windowMs);
  }

  /**
   * Checks if rate limited.
   *
   * @param key Rate limit key
   * @param maxJobs Maximum jobs in window
   * @param windowMs Window in milliseconds
   */
  public CompletionStage<Boolean> isRateLimited(String key, int maxJobs, long windowMs) {
    return backend.isRateLimited(key, maxJobs, windowMs);
  }

  // =========================================================================
  // Metrics
  // =========================================================================

  /** Gets queue metrics. */
  public CompletionStage<MetricsData> getMetrics() {
    return backend.getMetrics();
  }

  // =========================================================================
  // Obliterate
  // =========================================================================

  /**
   * Obliterates the queue (removes all data).
   *
   * @param options Obliterate options
   */
  public CompletionStage<Long> obliterate(ObliterateOptions options) {
    return backend.obliterate(options);
  }

  // =========================================================================
  // Deduplication
  // =========================================================================

  /**
   * Removes a deduplication key.
   *
   * @param key Deduplication key
   */
  public CompletionStage<Boolean> removeDeduplicationKey(String key) {
    return backend.removeDeduplicationKey(key);
  }

  // =========================================================================
  // Worker Operations
  // =========================================================================

  /** Gets next delayed job timestamp. */
  public CompletionStage<List<MarkerResult>> getNextDelayedJobTimestamp() {
    return backend.getNextDelayedJobTimestamp();
  }

  /**
   * Moves stalled jobs back to wait.
   *
   * @param options Move stalled options
   */
  public CompletionStage<Long> moveStalledJobsToWait(MoveStalledJobsOptions options) {
    return backend.moveStalledJobsToWait(options);
  }

  /**
   * Extends lock for a job.
   *
   * @param jobId Job ID
   * @param token Lock token
   * @param lockDuration Lock duration
   */
  public CompletionStage<Boolean> extendLock(String jobId, String token, long lockDuration) {
    return backend.extendLock(jobId, token, lockDuration);
  }

  /**
   * Extends locks for multiple jobs.
   *
   * @param options Extend locks options
   */
  public CompletionStage<List<String>> extendLocks(ExtendLocksOptions options) {
    return backend.extendLocks(options);
  }

  /**
   * Releases lock for a job.
   *
   * @param jobId Job ID
   * @param token Lock token
   */
  public CompletionStage<Boolean> releaseLock(String jobId, String token) {
    return backend.releaseLock(jobId, token);
  }

  // =========================================================================
  // Queue Operations
  // =========================================================================

  /** Gets queue size (all states). */
  public CompletionStage<Long> getSize() {
    return backend.getQueueSize(name);
  }

  /** Gets waiting jobs count. */
  public CompletionStage<Long> getWaitingCount() {
    return backend.getWaitingCount();
  }

  /** Gets active jobs count. */
  public CompletionStage<Long> getActiveCount() {
    return backend.getActiveCount();
  }

  /** Gets completed jobs count. */
  public CompletionStage<Long> getCompletedCount() {
    return backend.getCompletedCount();
  }

  /** Gets failed jobs count. */
  public CompletionStage<Long> getFailedCount() {
    return backend.getFailedCount();
  }

  /** Gets delayed jobs count. */
  public CompletionStage<Long> getDelayedCount() {
    return backend.getDelayedCount();
  }

  // =========================================================================
  // Events
  // =========================================================================

  /**
   * Adds an event to the queue event stream.
   *
   * @param event Event JSON string
   */
  public CompletionStage<Long> addEvent(String event) {
    return backend.addEvent(event);
  }

  // =========================================================================
  // Worker Creation
  // =========================================================================

  /**
   * Creates a new Worker for this queue.
   *
   * @param processor Job processor function
   * @return Worker instance
   */
  public Worker createWorker(java.util.function.Function<Job, CompletionStage<String>> processor) {
    return createWorker(processor, WorkerOptions.builder().build());
  }

  /**
   * Creates a new Worker for this queue with options.
   *
   * @param processor Job processor function
   * @param options Worker options
   * @return Worker instance
   */
  public Worker createWorker(
      java.util.function.Function<Job, CompletionStage<String>> processor, WorkerOptions options) {
    return new Worker(this, processor, options);
  }

  // =========================================================================
  // QueueEvents Creation
  // =========================================================================

  /**
   * Creates a new QueueEvents consumer for this queue.
   *
   * @return QueueEvents instance
   */
  public QueueEvents createQueueEvents() {
    return new QueueEvents(this);
  }

  /**
   * Creates a new QueueEvents consumer with options.
   *
   * @param options QueueEvents options
   * @return QueueEvents instance
   */
  public QueueEvents createQueueEvents(QueueEventsOptions options) {
    return new QueueEvents(this, options);
  }

  // =========================================================================
  // Lifecycle
  // =========================================================================

  /** Connects to Redis (command connection). */
  public void connect() {
    backend.connect();
  }

  /** Connects blocking connection for BZPOPMIN/XREAD. */
  public void connectBlocking() {
    backend.connectBlocking();
  }

  /**
   * Waits until Redis is ready.
   *
   * @param timeout Total timeout
   * @param interval Poll interval
   */
  public void waitUntilReady(Duration timeout, Duration interval) {
    backend.waitUntilReady(timeout, interval);
  }

  /** Pings Redis to check connectivity. */
  public boolean ping() {
    return backend.ping();
  }

  /** Closes the queue and releases resources. */
  public void close() {
    backend.close();
  }

  @Override
  public String toString() {
    return "Queue{name='" + name + "', prefix='" + prefix + "'}";
  }
}
