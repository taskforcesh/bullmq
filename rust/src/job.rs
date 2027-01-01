use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::sync::broadcast;

use crate::backend::{
    Backend, DependenciesOptions, DependencyPage, FailureInfo, FinishOptions, JobRecord,
    MoveToDelayedOptions, SharedBackend,
};
use crate::error::{error_code, Error};
use crate::keys::QueueKeys;
use crate::options::JobOptions;
use crate::redis_backend::RedisBackend;
use crate::redis_connection::RedisConnection;
use crate::types::{
    DependenciesCount, DependenciesResult, JobProgress, JobState, ParentKeys, RetryOptions,
};

/// Internal event sent from Job to Worker when progress is updated.
#[derive(Debug, Clone)]
pub(crate) struct JobProgressEvent {
    pub job_id: String,
    pub progress: JobProgress,
}

/// Context for running backend operations from within a Job.
#[derive(Clone)]
pub struct ScriptContext {
    pub(crate) backend: SharedBackend,
    pub(crate) progress_tx: broadcast::Sender<JobProgressEvent>,
    pub(crate) token: String,
    pub(crate) lock_duration: u64,
}

impl std::fmt::Debug for ScriptContext {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ScriptContext").finish_non_exhaustive()
    }
}

/// Represents a job in the queue.
///
/// A `Job` holds the data to be processed and all associated metadata.
/// On Redis, jobs are stored as hash fields.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Job {
    /// Unique job identifier.
    id: String,
    /// Job name (used for routing to specific processors).
    name: String,
    /// The job's payload (arbitrary JSON).
    data: serde_json::Value,
    /// Job options.
    #[serde(default)]
    opts: JobOptions,
    /// Processing progress.
    #[serde(default)]
    progress: JobProgress,
    /// Number of attempts made.
    #[serde(default)]
    attempts_made: u32,
    /// Number of times processing was started.
    #[serde(default)]
    attempts_started: u32,
    /// Timestamp when the job was created (ms since epoch).
    timestamp: u64,
    /// Timestamp when processing started (ms since epoch).
    #[serde(skip_serializing_if = "Option::is_none")]
    processed_on: Option<u64>,
    /// Timestamp when the job finished (ms since epoch).
    #[serde(skip_serializing_if = "Option::is_none")]
    finished_on: Option<u64>,
    /// Reason the job failed (if applicable).
    #[serde(default)]
    failed_reason: String,
    /// Stack trace of the failure.
    #[serde(default)]
    stacktrace: String,
    /// Return value from processing.
    #[serde(default)]
    returnvalue: String,
    /// Parent job info.
    #[serde(skip_serializing_if = "Option::is_none")]
    parent: Option<ParentKeys>,
    /// Parent key (derived).
    #[serde(skip_serializing_if = "Option::is_none")]
    parent_key: Option<String>,
    /// Worker name that processed this job.
    #[serde(skip_serializing_if = "Option::is_none")]
    processed_by: Option<String>,
    /// Counter for stalled detections.
    #[serde(default)]
    stalled_counter: u32,
    /// Current delay value (may be updated by backoff retries).
    #[serde(default)]
    delay: u64,
    /// Repeat job key (scheduler ID, stored as `rjk` in Redis).
    #[serde(skip_serializing_if = "Option::is_none")]
    repeat_job_key: Option<String>,
    /// Deferred failure reason (set by fpof, stored as `defa` in Redis).
    /// When set, the worker should fail the job immediately without processing.
    #[serde(skip_serializing_if = "Option::is_none")]
    deferred_failure: Option<String>,
    /// Queue name (not stored in Redis, set from context).
    #[serde(skip)]
    queue_name: Option<String>,
    /// Marks the job to not be retried if it fails, even if `attempts` is set.
    /// Shared so a `discard()` call inside a processor is observed by the worker.
    #[serde(skip)]
    discarded: Arc<AtomicBool>,
    /// Script execution context (set by the worker, not serialized).
    #[serde(skip)]
    ctx: Option<ScriptContext>,
}

impl Job {
    /// Create a new job with the given name, data, and options.
    pub fn new(name: &str, data: serde_json::Value, opts: Option<JobOptions>) -> Self {
        let opts = opts.unwrap_or_default();
        let timestamp = opts.timestamp.unwrap_or_else(|| {
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_millis() as u64
        });

        Self {
            id: String::new(), // Assigned by Redis
            name: name.to_string(),
            data,
            opts: opts.clone(),
            progress: JobProgress::default(),
            attempts_made: 0,
            attempts_started: 0,
            timestamp,
            processed_on: None,
            finished_on: None,
            failed_reason: String::new(),
            stacktrace: String::new(),
            returnvalue: String::new(),
            parent: None,
            parent_key: None,
            processed_by: None,
            stalled_counter: 0,
            delay: opts.delay.unwrap_or(0),
            repeat_job_key: None,
            deferred_failure: None,
            queue_name: None,
            discarded: Arc::new(AtomicBool::new(false)),
            ctx: None,
        }
    }

    // ── Accessors ────────────────────────────────────────────────────────

    /// The job's unique ID.
    pub fn id(&self) -> &str {
        &self.id
    }

    /// The job's name.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// The job's data payload.
    pub fn data(&self) -> &serde_json::Value {
        &self.data
    }

    /// The job's options.
    pub fn opts(&self) -> &JobOptions {
        &self.opts
    }

    /// Current progress.
    pub fn progress(&self) -> &JobProgress {
        &self.progress
    }

    /// Number of attempts made so far.
    pub fn attempts_made(&self) -> u32 {
        self.attempts_made
    }

    /// Number of times the job has *started* processing (the `attemptsStarted`
    /// counter). Incremented each time a worker picks up the job.
    pub fn attempts_started(&self) -> u32 {
        self.attempts_started
    }

    /// The scheduler ID that produced this job (if any).
    pub fn repeat_job_key(&self) -> Option<&str> {
        self.repeat_job_key.as_deref()
    }

    /// Deferred failure reason (set when a child fails with failParentOnFailure).
    /// When set, the worker will fail this job without processing.
    pub fn deferred_failure(&self) -> Option<&str> {
        self.deferred_failure.as_deref()
    }

    /// Timestamp when the job was created.
    pub fn timestamp(&self) -> u64 {
        self.timestamp
    }

    /// Timestamp when processing finished.
    pub fn finished_on(&self) -> Option<u64> {
        self.finished_on
    }

    /// Timestamp when processing started.
    pub fn processed_on(&self) -> Option<u64> {
        self.processed_on
    }

    /// The reason the job failed.
    pub fn failed_reason(&self) -> &str {
        &self.failed_reason
    }

    /// The return value from processing.
    pub fn returnvalue(&self) -> &str {
        &self.returnvalue
    }

    /// The parent job information.
    pub fn parent(&self) -> Option<&ParentKeys> {
        self.parent.as_ref()
    }

    /// The parent key (fully qualified Redis key to parent job).
    pub fn parent_key(&self) -> Option<&String> {
        self.parent_key.as_ref()
    }

    /// The worker name that processed this job.
    pub fn processed_by(&self) -> Option<&str> {
        self.processed_by.as_deref()
    }

    /// The lock token for this job (set by the worker).
    pub fn token(&self) -> Option<&str> {
        self.ctx.as_ref().map(|ctx| ctx.token.as_str())
    }

    /// The delay before this job becomes available.
    pub fn delay(&self) -> u64 {
        self.delay
    }

    /// The job priority.
    pub fn priority(&self) -> u32 {
        self.opts.priority.unwrap_or(0)
    }

    /// The queue name this job belongs to.
    pub fn queue_name(&self) -> Option<&str> {
        self.queue_name.as_deref()
    }

    /// The qualified name of the queue (`prefix:queueName` on Redis).
    /// Only available when the job has a script context (i.e. inside a worker processor).
    pub fn queue_qualified_name(&self) -> Option<String> {
        self.ctx.as_ref().map(|ctx| ctx.backend.qualified_name())
    }

    /// Marks the job to not be retried if it fails, even if `attempts` is set.
    ///
    /// This mirrors Node.js `Job.discard()`. For new code, returning
    /// [`Error::Unrecoverable`] from the processor has the same effect. When
    /// called inside a processor and the job subsequently fails, the worker
    /// will not retry it.
    pub fn discard(&self) {
        self.discarded.store(true, Ordering::SeqCst);
    }

    /// Whether [`Job::discard`] has been called on this job.
    pub fn is_discarded(&self) -> bool {
        self.discarded.load(Ordering::SeqCst)
    }

    /// Shared handle to the discard flag, used by the worker to observe a
    /// `discard()` call made inside the processor.
    pub(crate) fn discarded_handle(&self) -> Arc<AtomicBool> {
        self.discarded.clone()
    }

    // ── Setters (for internal use) ───────────────────────────────────────

    pub(crate) fn set_id(&mut self, id: String) {
        self.id = id;
    }

    /// Set the queue name (for jobs loaded outside the worker context).
    pub(crate) fn set_queue_name(&mut self, name: String) {
        self.queue_name = Some(name);
    }

    /// Set the parent job info.
    pub(crate) fn set_parent(&mut self, parent: ParentKeys) {
        self.parent = Some(parent);
    }

    /// Set the parent key (fully qualified Redis key).
    pub(crate) fn set_parent_key(&mut self, key: String) {
        self.parent_key = Some(key);
    }

    /// Attach a script execution context (set by the worker before processing).
    pub(crate) fn set_context(&mut self, ctx: ScriptContext) {
        self.queue_name = Some(ctx.backend.queue_name().to_string());
        self.ctx = Some(ctx);
    }

    // ── Flow/dependency methods ──────────────────────────────────────────
    /// The script context, or an error for a job that has none.
    fn context(&self) -> Result<&ScriptContext, Error> {
        self.ctx
            .as_ref()
            .ok_or_else(|| Error::InvalidConfig("Job has no script context".to_string()))
    }

    /// Get the return values of all completed children.
    ///
    /// Returns a map of `{queue_prefix:queue_name:job_id => return_value}`.
    /// The values are JSON-parsed from the stored results.
    pub async fn get_children_values(&self) -> Result<HashMap<String, serde_json::Value>, Error> {
        let ctx = self.context()?;
        let result = ctx.backend.get_processed_children_values(&self.id).await?;
        Ok(parse_json_values(result))
    }

    /// Get the failure values of children that failed with `ignoreDependencyOnFailure`.
    ///
    /// Returns a map of `{queue_prefix:queue_name:job_id => failure_reason}`.
    pub async fn get_failed_children_values(&self) -> Result<HashMap<String, String>, Error> {
        let ctx = self.context()?;
        ctx.backend.get_ignored_children_failures(&self.id).await
    }

    /// Retrieve the failures of child jobs that were ignored via
    /// `ignoreDependencyOnFailure`.
    ///
    /// Returns a map of `{queue_prefix:queue_name:job_id => failure_reason}`.
    /// This is the preferred name; [`Job::get_failed_children_values`] is a
    /// deprecated alias kept for backwards compatibility.
    pub async fn get_ignored_children_failures(&self) -> Result<HashMap<String, String>, Error> {
        self.get_failed_children_values().await
    }

    /// Get the count of dependencies by type.
    ///
    /// Returns counts of processed, unprocessed, failed, and ignored children.
    pub async fn get_dependencies_count(&self) -> Result<DependenciesCount, Error> {
        let ctx = self.context()?;
        ctx.backend.get_dependency_counts(&self.id).await
    }

    /// Get a paginated view of this parent job's dependencies.
    ///
    /// `processed_cursor` / `unprocessed_cursor` are scan cursors (start at 0).
    /// `count` is a hint for how many entries to return per scan.
    ///
    /// Returns processed children (key -> return value), unprocessed child keys,
    /// and the next cursors (0 indicates the iteration is complete).
    pub async fn get_dependencies(
        &self,
        processed_cursor: u64,
        unprocessed_cursor: u64,
        count: u64,
    ) -> Result<DependenciesResult, Error> {
        let ctx = self.context()?;
        let opts = DependenciesOptions {
            processed: Some(DependencyPage {
                cursor: processed_cursor,
                count,
            }),
            unprocessed: Some(DependencyPage {
                cursor: unprocessed_cursor,
                count,
            }),
            ..Default::default()
        };
        let deps = ctx.backend.get_dependencies(&self.id, Some(&opts)).await?;

        Ok(DependenciesResult {
            processed: parse_json_values(deps.processed.unwrap_or_default()),
            next_processed_cursor: deps.next_processed_cursor,
            unprocessed: deps.unprocessed.unwrap_or_default(),
            next_unprocessed_cursor: deps.next_unprocessed_cursor,
        })
    }

    /// Get the unprocessed dependencies (children still pending).
    ///
    /// Returns a set of child job keys that haven't completed yet.
    pub async fn get_unprocessed_dependencies(&self) -> Result<Vec<String>, Error> {
        let ctx = self.context()?;
        collect_unprocessed_dependencies(ctx.backend.as_ref(), &self.id).await
    }

    // ── Backend-backed methods ───────────────────────────────────────────

    /// Remove this child's dependency from its parent.
    ///
    /// After calling this, the child job will no longer block the parent.
    /// If this was the last pending dependency, the parent will move to wait.
    /// Returns `true` if the dependency was successfully broken.
    pub async fn remove_child_dependency(&mut self) -> Result<bool, Error> {
        let ctx = self.context()?;
        let parent_key = self
            .parent_key
            .as_ref()
            .ok_or_else(|| Error::InvalidConfig("Job has no parent key".to_string()))?
            .clone();

        let removed = ctx
            .backend
            .remove_child_dependency(&self.id, &parent_key)
            .await?;
        if removed {
            // Successfully removed - clear parent info
            self.parent = None;
            self.parent_key = None;
        }
        Ok(removed)
    }

    /// Move job from active to waiting-children state.
    ///
    /// This is used by step-based processors that need to wait for dynamically
    /// added child jobs before continuing. The processor should return
    /// `Err(Error::WaitingChildren)` after calling this.
    ///
    /// `child_key` optionally specifies which child to wait for (format: `prefix:queueName:childId`).
    /// If None, waits for any pending dependencies.
    ///
    /// Returns:
    /// - `Ok(true)` if moved to waiting-children
    /// - `Ok(false)` if there are no pending dependencies
    /// - `Err(...)` if job is missing, lock missing, or job has failed children
    pub async fn move_to_waiting_children(&self, child_key: Option<&str>) -> Result<bool, Error> {
        let ctx = self.context()?;
        ctx.backend
            .move_to_waiting_children(&self.id, &ctx.token, child_key)
            .await
            .map_err(|err| match err.script_code() {
                Some(error_code::JOB_NOT_EXIST) => Error::JobNotFound(self.id.clone()),
                Some(error_code::JOB_LOCK_NOT_EXIST) => Error::JobLockNotExist(self.id.clone()),
                Some(error_code::JOB_NOT_IN_STATE) => {
                    Error::JobNotInState(self.id.clone(), "active".to_string())
                }
                // The job has at least one failed child (with failParentOnFailure).
                // Mirror Node.js `finishedErrors`: this is an unrecoverable error so the
                // job is not retried, and it carries the descriptive message.
                Some(error_code::JOB_HAS_FAILED_CHILDREN) => Error::Unrecoverable(format!(
                    "Cannot complete job {} because it has at least one failed child. moveToWaitingChildren",
                    self.id
                )),
                Some(code) => Error::InvalidConfig(format!(
                    "moveToWaitingChildren returned unexpected code: {}",
                    code
                )),
                None => err,
            })
    }

    /// Update job progress in the backend.
    ///
    /// Stores the progress on the job and publishes a progress event to the
    /// queue's event stream.
    pub async fn update_progress(&mut self, progress: JobProgress) -> Result<(), Error> {
        let ctx = self.context()?.clone();
        ctx.backend
            .update_progress(&self.id, &progress)
            .await
            .map_err(|err| match err.script_code() {
                Some(code) => {
                    Error::InvalidConfig(format!("updateProgress failed with code {}", code))
                }
                None => err,
            })?;

        self.progress = progress.clone();
        // Notify the worker about the progress update
        let _ = ctx.progress_tx.send(JobProgressEvent {
            job_id: self.id.clone(),
            progress,
        });
        Ok(())
    }

    /// Update job data in the backend.
    pub async fn update_data(&mut self, data: serde_json::Value) -> Result<(), Error> {
        let ctx = self.context()?;
        ctx.backend
            .update_data(&self.id, &data)
            .await
            .map_err(|err| match err.script_code() {
                Some(code) => Error::InvalidConfig(format!("updateData failed with code {}", code)),
                None => err,
            })?;
        self.data = data;
        Ok(())
    }

    /// Add a log entry to the job.
    pub async fn log(&self, log_row: &str) -> Result<u64, Error> {
        let ctx = self.context()?;
        ctx.backend
            .add_log(&self.id, log_row, self.opts.keep_logs)
            .await
    }

    /// Clear this job's logs.
    ///
    /// When `keep_logs` is `Some(n)`, the most recent `n` log entries are kept;
    /// otherwise all logs are removed.
    pub async fn clear_logs(&self, keep_logs: Option<u32>) -> Result<(), Error> {
        let ctx = self.context()?;
        ctx.backend.clear_logs(&self.id, keep_logs).await
    }

    /// Retry a completed or failed job by moving it back to the wait queue.
    ///
    /// `state` should be `"failed"` or `"completed"`.
    pub async fn retry(&mut self, state: &str, opts: Option<RetryOptions>) -> Result<(), Error> {
        let ctx = self.context()?;
        let state = match state {
            "failed" => JobState::Failed,
            "completed" => JobState::Completed,
            other => {
                return Err(Error::InvalidConfig(format!(
                    "only completed or failed jobs can be retried, got {other}"
                )))
            }
        };
        let retry_opts = opts.unwrap_or_default();
        let lifo = self.opts.lifo.unwrap_or(false);

        ctx.backend
            .retry_finished_job(&self.id, state, lifo, &retry_opts)
            .await
            .map_err(|err| match err.script_code() {
                Some(code) => {
                    Error::InvalidConfig(format!("reprocessJob failed with code {}", code))
                }
                None => err,
            })?;

        self.failed_reason = String::new();
        self.finished_on = None;
        self.processed_on = None;
        self.returnvalue = String::new();
        if retry_opts.reset_attempts_made {
            self.attempts_made = 0;
        }
        Ok(())
    }

    /// Get the current state of this job.
    pub async fn get_state(&self) -> Result<JobState, Error> {
        let ctx = self.context()?;
        ctx.backend.get_state(&self.id).await
    }

    /// Check if the job is completed.
    pub async fn is_completed(&self) -> Result<bool, Error> {
        Ok(self.get_state().await? == JobState::Completed)
    }

    /// Check if the job has failed.
    pub async fn is_failed(&self) -> Result<bool, Error> {
        Ok(self.get_state().await? == JobState::Failed)
    }

    /// Check if the job is active (being processed).
    pub async fn is_active(&self) -> Result<bool, Error> {
        Ok(self.get_state().await? == JobState::Active)
    }

    /// Check if the job is waiting.
    pub async fn is_waiting(&self) -> Result<bool, Error> {
        Ok(self.get_state().await? == JobState::Waiting)
    }

    /// Check if the job is delayed.
    pub async fn is_delayed(&self) -> Result<bool, Error> {
        Ok(self.get_state().await? == JobState::Delayed)
    }

    /// Check if the job is waiting for its children to complete.
    pub async fn is_waiting_children(&self) -> Result<bool, Error> {
        Ok(self.get_state().await? == JobState::WaitingChildren)
    }

    /// Extend the lock on this job.
    ///
    /// Useful for long-running jobs in manual processing mode to prevent
    /// the job from being considered stalled.
    pub async fn extend_lock(&self, token: &str, duration: u64) -> Result<(), Error> {
        let ctx = self.context()?;
        ctx.backend
            .extend_lock(&self.id, token, duration)
            .await
            .map_err(|err| match err.script_code() {
                Some(error_code::JOB_LOCK_NOT_EXIST) | Some(error_code::JOB_LOCK_MISMATCH) => {
                    Error::JobLocked(format!("could not extend lock for job {}", self.id))
                }
                _ => match err {
                    Error::JobLockNotExist(_) => {
                        Error::JobLocked(format!("could not extend lock for job {}", self.id))
                    }
                    other => other,
                },
            })
    }

    /// Promote a delayed job to the waiting state immediately.
    pub async fn promote(&self) -> Result<(), Error> {
        let ctx = self.context()?;
        ctx.backend.promote(&self.id).await
    }

    /// Change the delay of a delayed job.
    ///
    /// `delay` is the new delay in milliseconds from now.
    pub async fn change_delay(&self, delay: u64) -> Result<(), Error> {
        let ctx = self.context()?;
        ctx.backend.change_delay(&self.id, delay).await
    }

    /// Change the priority of a waiting job.
    ///
    /// `priority` - New priority value (0 = no priority).
    /// `lifo` - If true, use LIFO ordering within the same priority.
    pub async fn change_priority(&self, priority: u32, lifo: bool) -> Result<(), Error> {
        let ctx = self.context()?;
        ctx.backend.change_priority(&self.id, priority, lifo).await
    }

    /// Move the job to completed state (manual processing).
    ///
    /// Used when processing jobs manually via `worker.get_next_job()`.
    /// The lock token is taken from the job's script context.
    pub async fn move_to_completed(&mut self, return_value: &str) -> Result<(), Error> {
        self.move_to_finished(true, return_value).await
    }

    /// Move the job to failed state (manual processing).
    ///
    /// Used when processing jobs manually via `worker.get_next_job()`.
    /// The lock token is taken from the job's script context.
    pub async fn move_to_failed(&mut self, error: &str) -> Result<(), Error> {
        self.move_to_finished(false, error).await
    }

    /// Internal: move job to completed or failed.
    async fn move_to_finished(&mut self, completed: bool, value: &str) -> Result<(), Error> {
        let ctx = self.context()?.clone();

        // Keep all jobs, with no metrics, and leave the parent policies to the
        // stored job.
        let opts = FinishOptions {
            token: ctx.token.clone(),
            job_opts: JobOptions {
                attempts: self.opts.attempts,
                ..Default::default()
            },
            keep_jobs: None,
            lock_duration: ctx.lock_duration,
            worker_name: None,
            limiter: None,
            metrics: None,
            fetch_next: false,
        };

        // JSON-encode returnvalue to match worker behavior and cross-language compat
        let json_value = serde_json::to_string(value).unwrap_or_default();
        if completed {
            ctx.backend
                .move_to_completed(&self.id, &json_value, &opts)
                .await?;
            // Store the JSON-encoded string to match what's persisted.
            self.returnvalue = json_value;
        } else {
            let failure = FailureInfo {
                reason: value.to_string(),
                stacktrace: Vec::new(),
            };
            ctx.backend
                .move_to_failed(&self.id, &failure, &opts)
                .await?;
        }
        self.attempts_made += 1;
        Ok(())
    }

    /// Move the job to delayed state.
    ///
    /// This should be called from within a processor, followed by
    /// returning `Err(Error::Delayed)` to signal the worker not to
    /// move the job to completed/failed.
    ///
    /// `timestamp` is the Unix timestamp (in ms) when the job should
    /// become available again.
    pub async fn move_to_delayed(&self, timestamp: u64) -> Result<(), Error> {
        let ctx = self.context()?;

        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_millis() as u64;
        let delay = timestamp.saturating_sub(now);

        // Skip the attempt increment (like Node.js moveToDelayed).
        let opts = MoveToDelayedOptions {
            skip_attempt: true,
            lock_duration: ctx.lock_duration,
            ..Default::default()
        };
        ctx.backend
            .move_to_delayed(&self.id, &ctx.token, delay, &opts)
            .await?;
        Ok(())
    }

    /// Move this job from the active state back to wait (or prioritized).
    ///
    /// Mirrors Node.js `Job.moveToWait`. Requires the job to have a script
    /// context (i.e. obtained from a `Queue`/`Worker`). Returns the rate-limiter
    /// PTTL in milliseconds (`0` when no rate limit is active).
    ///
    /// `token` defaults to the job's current lock token when `None`, which is
    /// the common case inside a worker processor.
    pub async fn move_to_wait(&self, token: Option<&str>) -> Result<u64, Error> {
        let ctx = self.context()?;
        let token = token.unwrap_or(&ctx.token);
        ctx.backend
            .move_job_from_active_to_wait(&self.id, token)
            .await
    }

    // ── Redis serialization ──────────────────────────────────────────────

    /// Serialize this job to a flat list of (field, value) pairs for HSET.
    pub fn to_redis_hash(&self) -> Vec<(String, String)> {
        let mut fields = Vec::with_capacity(16);

        fields.push(("name".to_string(), self.name.clone()));
        fields.push((
            "data".to_string(),
            serde_json::to_string(&self.data).unwrap_or_default(),
        ));
        fields.push((
            "opts".to_string(),
            serde_json::to_string(&self.opts).unwrap_or_default(),
        ));
        fields.push(("timestamp".to_string(), self.timestamp.to_string()));
        fields.push(("delay".to_string(), self.delay().to_string()));
        fields.push(("priority".to_string(), self.priority().to_string()));
        fields.push(("atm".to_string(), self.attempts_made.to_string()));
        fields.push(("ats".to_string(), self.attempts_started.to_string()));
        fields.push(("stc".to_string(), self.stalled_counter.to_string()));

        if let Ok(progress_str) = serde_json::to_string(&self.progress) {
            fields.push(("progress".to_string(), progress_str));
        }

        if let Some(ref parent) = self.parent {
            if let Ok(parent_str) = serde_json::to_string(parent) {
                fields.push(("parent".to_string(), parent_str));
            }
        }

        if let Some(ref parent_key) = self.parent_key {
            fields.push(("parentKey".to_string(), parent_key.clone()));
        }

        if let Some(ref dedup) = self.opts.deduplication {
            fields.push(("deid".to_string(), dedup.id.clone()));
        }

        fields
    }

    /// Deserialize a job from Redis hash fields.
    pub fn from_redis_hash(id: &str, fields: &HashMap<String, String>) -> Result<Self, Error> {
        Ok(Self::from_record(JobRecord::from_redis_hash(id, fields)))
    }

    /// Build a job from the record a [`Backend`] returned.
    ///
    /// The job has no script context until one is attached by the queue or
    /// worker that loaded it.
    pub fn from_record(record: JobRecord) -> Self {
        Self {
            id: record.id,
            name: record.name,
            data: record.data,
            opts: record.opts,
            progress: record.progress,
            attempts_made: record.attempts_made,
            attempts_started: record.attempts_started,
            timestamp: record.timestamp,
            processed_on: record.processed_on,
            finished_on: record.finished_on,
            failed_reason: record.failed_reason,
            stacktrace: record.stacktrace,
            returnvalue: record.returnvalue,
            parent: record.parent,
            parent_key: record.parent_key,
            processed_by: record.processed_by,
            stalled_counter: record.stalled_counter,
            delay: record.delay,
            repeat_job_key: record.repeat_job_key,
            deferred_failure: record.deferred_failure,
            queue_name: None,
            discarded: Arc::new(AtomicBool::new(false)),
            ctx: None,
        }
    }

    /// Fetch a job from Redis by ID.
    pub async fn from_id(
        conn: &RedisConnection,
        keys: &QueueKeys,
        job_id: &str,
    ) -> Result<Option<Self>, Error> {
        let backend = RedisBackend::from_parts(conn.clone(), keys.clone());
        Ok(backend.get_job(job_id).await?.map(Self::from_record))
    }
}

impl JobRecord {
    /// Deserialize a job record from the fields of a Redis job hash.
    pub fn from_redis_hash(id: &str, fields: &HashMap<String, String>) -> Self {
        let opts: JobOptions = fields
            .get("opts")
            .and_then(|o| serde_json::from_str(o).ok())
            .unwrap_or_default();
        let delay: u64 = fields
            .get("delay")
            .and_then(|d| d.parse().ok())
            .unwrap_or_else(|| opts.delay.unwrap_or(0));

        Self {
            id: id.to_string(),
            name: fields.get("name").cloned().unwrap_or_default(),
            data: fields
                .get("data")
                .and_then(|d| serde_json::from_str(d).ok())
                .unwrap_or(serde_json::Value::Null),
            progress: fields
                .get("progress")
                .and_then(|p| serde_json::from_str(p).ok())
                .unwrap_or_default(),
            attempts_made: fields.get("atm").and_then(|a| a.parse().ok()).unwrap_or(0),
            attempts_started: fields.get("ats").and_then(|a| a.parse().ok()).unwrap_or(0),
            timestamp: fields
                .get("timestamp")
                .and_then(|t| t.parse().ok())
                .unwrap_or(0),
            processed_on: fields.get("processedOn").and_then(|t| t.parse().ok()),
            finished_on: fields.get("finishedOn").and_then(|t| t.parse().ok()),
            failed_reason: fields.get("failedReason").cloned().unwrap_or_default(),
            stacktrace: fields.get("stacktrace").cloned().unwrap_or_default(),
            returnvalue: fields.get("returnvalue").cloned().unwrap_or_default(),
            parent: fields.get("parent").and_then(|p| parse_parent(p)),
            parent_key: fields.get("parentKey").cloned(),
            processed_by: fields.get("pb").cloned(),
            stalled_counter: fields.get("stc").and_then(|s| s.parse().ok()).unwrap_or(0),
            delay,
            repeat_job_key: fields.get("rjk").cloned(),
            deduplication_id: fields.get("deid").cloned(),
            deferred_failure: fields.get("defa").cloned(),
            opts,
        }
    }
}

/// Parse the `parent` field of a job hash: `{"id": ..., "queueKey": ...}` as
/// the scripts store it, or the serialized form of [`ParentKeys`].
fn parse_parent(raw: &str) -> Option<ParentKeys> {
    let value: serde_json::Value = serde_json::from_str(raw).ok()?;
    let id = value.get("id")?.as_str()?.to_string();
    let queue_key = value
        .get("queueKey")
        .or_else(|| value.get("queue_key"))?
        .as_str()?
        .to_string();
    Some(ParentKeys { queue_key, id })
}

/// JSON-parse stored values, keeping a value that is not valid JSON as a string.
pub(crate) fn parse_json_values(
    values: HashMap<String, String>,
) -> HashMap<String, serde_json::Value> {
    values
        .into_iter()
        .map(|(key, value)| {
            let parsed = serde_json::from_str(&value).unwrap_or(serde_json::Value::String(value));
            (key, parsed)
        })
        .collect()
}

/// Collect every child of `job_id` that has not finished, page by page.
pub(crate) async fn collect_unprocessed_dependencies(
    backend: &dyn Backend,
    job_id: &str,
) -> Result<Vec<String>, Error> {
    let mut collected: Vec<String> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    let mut cursor = 0;
    loop {
        let opts = DependenciesOptions {
            unprocessed: Some(DependencyPage {
                cursor,
                count: 1000,
            }),
            ..Default::default()
        };
        let page = backend.get_dependencies(job_id, Some(&opts)).await?;
        for key in page.unprocessed.unwrap_or_default() {
            if seen.insert(key.clone()) {
                collected.push(key);
            }
        }
        cursor = page.next_unprocessed_cursor;
        if cursor == 0 {
            break;
        }
    }
    Ok(collected)
}
