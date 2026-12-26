package io.github.taskforcesh.bullmq;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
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
import io.github.taskforcesh.bullmq.opts.JobsOptions;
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
   * Adds a job using the high-level {@link JobsOptions} model.
   *
   * @param name Job name
   * @param data Job data (JSON string)
   * @param opts Job options (may be null)
   * @return CompletionStage with the created Job
   */
  public CompletionStage<Job> add(String name, String data, JobsOptions opts) {
    JobsOptions effective = opts != null ? opts : JobsOptions.builder().build();
    if ("0".equals(effective.jobId)
        || (effective.jobId != null && effective.jobId.startsWith("0:"))) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("JobId cannot be '0' or start with '0:'"));
    }
    try {
      Job.validateOptions(effective, effective.parent != null);
    } catch (RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
    return Job.create(backend, this.name, name, data, effective);
  }

  /** Adds a job with default options. */
  public CompletionStage<Job> add(String name, String data) {
    return add(name, data, JobsOptions.builder().build());
  }

  /**
   * Adds several jobs in batch after validating all of them.
   *
   * @param optionsList job options list
   * @return CompletionStage with the allocated job IDs
   */
  public CompletionStage<List<String>> addBulk(List<AddJobOptions> optionsList) {
    try {
      if (optionsList != null) {
        for (var options : optionsList) {
          if ("0".equals(options.jobId())
              || (options.jobId() != null && options.jobId().startsWith("0:"))) {
            throw new IllegalArgumentException("JobId cannot be '0' or start with '0:'");
          }
          if (options.deduplication() != null && options.parent() != null) {
            throw new IllegalArgumentException(
                "Deduplication and parent options cannot be used together");
          }
        }
      }
    } catch (RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
    return backend.addJobs(optionsList);
  }

  /** A name/data/options tuple accepted by {@link #addBulkJobs(List)}. */
  public record BulkJob(String name, String data, JobsOptions opts) {}

  /**
   * Adds several high-level jobs in batch after validating all of them.
   *
   * @param jobs jobs to add
   * @return CompletionStage with the created jobs
   */
  public CompletionStage<List<Job>> addBulkJobs(List<BulkJob> jobs) {
    if (jobs == null || jobs.isEmpty()) {
      return CompletableFuture.completedFuture(List.of());
    }
    try {
      for (var job : jobs) {
        JobsOptions opts = job.opts() != null ? job.opts() : JobsOptions.builder().build();
        if ("0".equals(opts.jobId) || (opts.jobId != null && opts.jobId.startsWith("0:"))) {
          throw new IllegalArgumentException("JobId cannot be '0' or start with '0:'");
        }
        Job.validateOptions(opts, opts.parent != null);
      }
    } catch (RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
    CompletableFuture<List<Job>> chain =
        CompletableFuture.completedFuture(new java.util.ArrayList<Job>());
    for (var job : jobs) {
      chain =
          chain.thenCompose(
              list ->
                  add(job.name(), job.data(), job.opts())
                      .thenApply(
                          created -> {
                            list.add(created);
                            return list;
                          }));
    }
    return chain;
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
    return backend
        .getJob(jobId)
        .thenApply(data -> data == null ? null : new Job(backend, jobId, name, data));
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

  /** Moves all failed jobs (in pages of 1000) back to wait. */
  public CompletionStage<Void> retryJobs() {
    return retryJobs("failed", 1000, System.currentTimeMillis());
  }

  /** Moves jobs of the given state back to wait. */
  public CompletionStage<Void> retryJobs(String state) {
    return retryJobs(state, 1000, System.currentTimeMillis());
  }

  /** Moves jobs of the given state back to wait in pages of {@code count}. */
  public CompletionStage<Void> retryJobs(String state, int count) {
    return retryJobs(state, count, System.currentTimeMillis());
  }

  /** Moves jobs of the given state up to {@code timestamp} back to wait. */
  public CompletionStage<Void> retryJobs(String state, int count, long timestamp) {
    String effectiveState = state == null || state.isEmpty() ? "failed" : state;
    return moveJobsInPages(effectiveState, count, timestamp);
  }

  /** Promotes all delayed jobs back to wait in pages of 1000. */
  public CompletionStage<Void> promoteJobs() {
    return promoteJobs(1000);
  }

  /** Promotes delayed jobs back to wait in pages of {@code count}. */
  public CompletionStage<Void> promoteJobs(int count) {
    return moveJobsInPages("delayed", count, Long.MAX_VALUE);
  }

  private CompletionStage<Void> moveJobsInPages(String state, int count, long timestamp) {
    int effectiveCount = count > 0 ? count : 1000;
    return backend
        .moveJobsToWait(state, effectiveCount, timestamp)
        .thenCompose(
            cursor ->
                cursor != 0L
                    ? moveJobsInPages(state, effectiveCount, timestamp)
                    : CompletableFuture.completedFuture(null));
  }

  /**
   * Removes old jobs from a state set.
   *
   * @param grace grace period in ms
   * @param limit maximum jobs to remove (0 = unlimited)
   * @param type state type
   * @return number of removed jobs
   */
  public CompletionStage<Long> clean(long grace, int limit, String type) {
    String state = type == null || type.isEmpty() ? "completed" : type;
    if ("waiting".equals(state)) {
      state = "wait";
    }
    return backend.cleanJobs(
        new CleanJobsOptions(
            name, (int) Math.min(Integer.MAX_VALUE, Math.max(0, grace)), limit, state, 0L));
  }

  /** Removes waiting and prioritized jobs (not delayed). */
  public CompletionStage<Void> drain() {
    return drain(false);
  }

  /**
   * Removes waiting (and optionally delayed) jobs.
   *
   * @param delayed whether delayed jobs should also be drained
   */
  public CompletionStage<Void> drain(boolean delayed) {
    return backend
        .drainJobs(new DrainJobsOptions(name, delayed ? 1 : 0))
        .thenApply(ignored -> null);
  }

  /** Removes the job and its children. */
  public CompletionStage<Boolean> remove(String jobId) {
    return remove(jobId, true);
  }

  /** Removes the job, optionally including its children. */
  public CompletionStage<Boolean> remove(String jobId, boolean removeChildren) {
    return backend.removeJob(jobId, removeChildren);
  }

  /** Pauses the queue. */
  public CompletionStage<Boolean> pause() {
    return pause(true);
  }

  /** Resumes the queue. */
  public CompletionStage<Boolean> resume() {
    return pause(false);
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

  /**
   * Manually rate limits the queue for {@code expireMs} milliseconds.
   *
   * @param expireMs rate limit duration in milliseconds
   */
  public CompletionStage<Void> rateLimit(long expireMs) {
    return backend.setRateLimit(expireMs);
  }

  /** Removes the manual rate limit key, returning whether it existed. */
  public CompletionStage<Boolean> removeRateLimitKey() {
    return backend.removeRateLimitKey();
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

  /** Pauses and obliterates the queue, looping until Redis reports cursor 0. */
  public CompletionStage<Void> obliterate() {
    return obliterate(false, 1000);
  }

  /** Pauses and obliterates the queue with the given batch size. */
  public CompletionStage<Void> obliterate(boolean force, int count) {
    int effectiveCount = count > 0 ? count : 1000;
    return backend.pauseQueue(true).thenCompose(ignored -> obliterateLoop(force, effectiveCount));
  }

  private CompletionStage<Void> obliterateLoop(boolean force, int count) {
    return backend
        .obliterate(new ObliterateOptions(name, count, force))
        .thenCompose(
            cursor ->
                cursor != 0L
                    ? obliterateLoop(force, count)
                    : CompletableFuture.completedFuture(null));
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
