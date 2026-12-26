//! Datastore-agnostic queue backend contract.
//!
//! [`Backend`] describes every high-level operation that [`Queue`](crate::Queue),
//! [`Worker`](crate::Worker), [`QueueEvents`](crate::QueueEvents),
//! [`FlowProducer`](crate::FlowProducer) and [`Job`](crate::Job) need in order
//! to function. It is the Rust counterpart of the `Backend` interface of the Go
//! port, the `Backend` class of the Python port, the `IQueueBackend` interface
//! of the Node.js/.NET ports and the `BullMQ.Backend` behaviour of the Elixir
//! port, and it keeps the same operation names and semantics.
//!
//! The contract expresses queue semantics ("move job to active", "extend
//! lock", "promote job", …) independently of the underlying store. The Redis
//! implementation lives in [`crate::redis_backend`]; the PostgreSQL one (behind
//! the `postgres` cargo feature) lives in `crate::postgres`. Further datastores
//! plug in through a [`BackendFactory`] set on
//! [`QueueOptions::backend`](crate::QueueOptions),
//! [`WorkerOptions::backend`](crate::WorkerOptions) or
//! [`QueueEventsOptions::backend`](crate::QueueEventsOptions) without any change
//! to the high-level classes.
//!
//! # Rules for implementations
//!
//! * Methods use only the domain types of this module and of the crate.
//!   Datastore specifics (Lua scripts, key names, SQL, msgpack encoding, reply
//!   parsing) stay private to the implementation.
//! * A backend owns its connection(s). Callers never thread a connection or a
//!   transaction through an operation.
//! * Operations that fail because of queue semantics return
//!   [`Error::Script`](crate::Error::Script) (built with
//!   [`Error::from_script_code`](crate::Error::from_script_code)) carrying one of
//!   the [`error_code`](crate::error::error_code) constants (-1 to -11), or one
//!   of the dedicated variants such as [`Error::JobLockNotExist`], whatever
//!   the datastore reports natively. The shared PostgreSQL commands raise
//!   SQLSTATE `BM001` with the same code in the error detail.
//! * All methods must be safe for concurrent use.
//! * Times are Unix milliseconds and durations are expressed in milliseconds,
//!   as in every other BullMQ port.
//!
//! # Fetching jobs
//!
//! [`Backend::move_to_active`] moves the next job to active and locks it with a
//! token chosen by the worker. When no job can be fetched, the [`FetchResult`]
//! says why, so the worker knows how long it may sleep. A worker finishing a
//! job can ask for the next one in the same operation
//! ([`FinishOptions::fetch_next`]); the next job is then locked with the same
//! token. Between fetches an idle worker blocks in [`Backend::wait_for_job`].

use std::any::Any;
use std::collections::HashMap;
use std::sync::Arc;

use async_trait::async_trait;

use crate::error::Error;
use crate::job_scheduler::JobSchedulerJson;
use crate::options::{JobOptions, MetricsOptions, ParentOptions, RateLimiterOptions};
use crate::types::{JobProgress, JobState, Metrics, ParentKeys, RemoveOnFinish, RetryOptions};

/// A shared, dynamically dispatched backend.
pub type SharedBackend = Arc<dyn Backend>;

// ── Value types ──────────────────────────────────────────────────────────

/// A validated job ready to be stored by a [`Backend`].
///
/// `opts` is the effective set of job options: defaults already merged and
/// `timestamp` set. A custom job id, when any, is `opts.job_id`.
#[derive(Debug, Clone)]
pub struct NewJob {
    /// Job name handed to the processor.
    pub name: String,
    /// JSON payload.
    pub data: serde_json::Value,
    /// Effective job options.
    pub opts: JobOptions,
}

/// A job of a flow handed to [`Backend::add_flow`].
#[derive(Debug, Clone)]
pub struct FlowEntry {
    /// Bare name of the queue the job is added to.
    pub queue_name: String,
    /// The id the job is stored under: its custom id, or one the
    /// `FlowProducer` generated, because children must know their parent's id
    /// before it is stored.
    pub job_id: String,
    /// The validated job.
    pub job: NewJob,
    /// Adds the job in the waiting-children state: it is a parent and its
    /// children follow it in the entries.
    pub waiting_children: bool,
    /// The job's parent is the entry that precedes it in its own tree, which
    /// the `FlowProducer` sets for every child. It is `false` for a root, whose
    /// parent, if it names one, is an existing job: a backend must not treat
    /// that parent as a deduplicated ancestor of the flow.
    pub parent_in_flow: bool,
}

/// The stored representation of a job returned by a [`Backend`].
///
/// Field semantics follow [`Job`](crate::Job): `stacktrace`, `returnvalue` and
/// `failed_reason` are kept as the raw strings the datastore holds (`stacktrace`
/// is a JSON array, `returnvalue` is a JSON document).
#[derive(Debug, Clone, Default)]
pub struct JobRecord {
    /// Job id.
    pub id: String,
    /// Job name.
    pub name: String,
    /// JSON payload.
    pub data: serde_json::Value,
    /// Options the job was added with.
    pub opts: JobOptions,
    /// Progress.
    pub progress: JobProgress,
    /// Attempts made.
    pub attempts_made: u32,
    /// Times processing was started.
    pub attempts_started: u32,
    /// Creation time (Unix ms).
    pub timestamp: u64,
    /// Time processing started (Unix ms).
    pub processed_on: Option<u64>,
    /// Time the job finished (Unix ms).
    pub finished_on: Option<u64>,
    /// Failure reason, empty when none.
    pub failed_reason: String,
    /// JSON array of stack traces, empty when none.
    pub stacktrace: String,
    /// JSON encoded return value, empty when none.
    pub returnvalue: String,
    /// Parent reference, when the job is a child.
    pub parent: Option<ParentKeys>,
    /// Backend-specific parent key (Redis `{prefix}:{queue}:{id}`).
    pub parent_key: Option<String>,
    /// Name of the worker that processed the job.
    pub processed_by: Option<String>,
    /// How many times the job stalled.
    pub stalled_counter: u32,
    /// Current delay in milliseconds.
    pub delay: u64,
    /// Job scheduler id (`rjk`), when produced by a scheduler.
    pub repeat_job_key: Option<String>,
    /// Deduplication id (`deid`), when set.
    pub deduplication_id: Option<String>,
    /// Deferred failure reason (`defa`).
    pub deferred_failure: Option<String>,
}

/// The parent a job is added under, resolved to the identifiers a backend
/// persists. See [`Backend::resolve_parent`].
#[derive(Debug, Clone)]
pub struct ResolvedParent {
    /// The parent reference (`queue_key` and `id`).
    pub parent: ParentKeys,
    /// The backend-specific parent key (Redis `{prefix}:{queue}:{id}`).
    pub parent_key: String,
}

/// Worker settings needed to fetch a job. See [`Backend::move_to_active`].
#[derive(Debug, Clone, Default)]
pub struct MoveToActiveOptions {
    /// Lock token to acquire.
    pub token: String,
    /// How long the lock is held (ms).
    pub lock_duration: u64,
    /// Stored on the job as the processing worker.
    pub worker_name: Option<String>,
    /// Throttles how many jobs may be fetched per window.
    pub limiter: Option<RateLimiterOptions>,
}

/// The outcome of fetching a job, with [`Backend::move_to_active`] or as the
/// next job of a finishing operation. Mirrors the
/// `[jobData, id, rateLimitDelay, delayUntil]` tuple of the other ports.
///
/// When `job` is `None`, the other fields say why no job was fetched:
///
/// * `rate_limit_delay > 0`: the queue is rate limited for that long (ms).
/// * `next_delayed_at > 0`: nothing is ready, but a delayed job is due then.
/// * both zero: the queue is empty, paused or at its global concurrency limit.
#[derive(Debug, Clone, Default)]
pub struct FetchResult {
    /// The job moved to active, or `None`.
    pub job: Option<JobRecord>,
    /// How long the queue stays rate limited (ms) when `job` is `None`.
    pub rate_limit_delay: u64,
    /// When the next delayed job is due (Unix ms) when `job` is `None`; `0`
    /// means none, or unknown.
    pub next_delayed_at: u64,
}

/// The outcome of [`Backend::move_to_completed`] and [`Backend::move_to_failed`].
#[derive(Debug, Clone, Default)]
pub struct FinishResult {
    /// The recorded `finishedOn` timestamp (Unix ms).
    pub finished_on: u64,
    /// The outcome of fetching the next job. `None` when
    /// [`FinishOptions::fetch_next`] was not set, so callers can tell "not
    /// requested" from "nothing to fetch" (`Some` with a `None` job).
    pub next: Option<FetchResult>,
}

/// The outcome of [`Backend::wait_for_job`].
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct WaitResult {
    /// `true` when the wait ended because the queue signalled work, `false`
    /// when it timed out. Signals may be spurious.
    pub woken: bool,
    /// When the next delayed job is due (Unix ms), when the signal says so;
    /// `0` means a job may be ready now, or unknown.
    pub next_delayed_at: u64,
}

/// Describes why an attempt failed.
#[derive(Debug, Clone, Default)]
pub struct FailureInfo {
    /// The failure message.
    pub reason: String,
    /// Already trimmed stack traces to persist.
    pub stacktrace: Vec<String>,
}

/// Settings needed to move a job to a finished state and, optionally, fetch the
/// next one.
#[derive(Debug, Clone, Default)]
pub struct FinishOptions {
    /// Lock token held on the job. The next job, when fetched, is locked with
    /// the same token.
    pub token: String,
    /// Options of the job being finished (attempts, parent-failure policies, …).
    pub job_opts: JobOptions,
    /// Effective removal policy for the target state.
    pub keep_jobs: Option<RemoveOnFinish>,
    /// Worker lock duration (ms).
    pub lock_duration: u64,
    /// Worker name.
    pub worker_name: Option<String>,
    /// Worker rate limiter.
    pub limiter: Option<RateLimiterOptions>,
    /// Enables metrics collection.
    pub metrics: Option<MetricsOptions>,
    /// Fetches the next job in the same operation, as
    /// [`Backend::move_to_active`] would with `token`, `lock_duration`,
    /// `worker_name` and `limiter`.
    pub fetch_next: bool,
}

/// Tunes [`Backend::move_to_delayed`].
#[derive(Debug, Clone, Default)]
pub struct MoveToDelayedOptions {
    /// Keeps the attempts counter untouched.
    pub skip_attempt: bool,
    /// Recorded on the job when the delay is a retry backoff.
    pub failure: Option<FailureInfo>,
    /// Fetches the next job in the same operation, locked with the same token.
    pub fetch_next: bool,
    /// Lock duration of the next job (ms).
    pub lock_duration: u64,
    /// Stored on the next job as the processing worker.
    pub worker_name: Option<String>,
    /// Throttles fetching the next job.
    pub limiter: Option<RateLimiterOptions>,
}

/// Configures [`Backend::move_stalled_jobs_to_wait`].
#[derive(Debug, Clone, Copy, Default)]
pub struct StalledOptions {
    /// How many times a job may stall before failing.
    pub max_stalled_count: u32,
    /// The stalled check interval (ms).
    pub interval: u64,
}

/// Identifies the lock held on an active job.
#[derive(Debug, Clone)]
pub struct JobLock {
    /// Job id.
    pub job_id: String,
    /// Lock token.
    pub token: String,
}

/// Requests a page of a group of children. See [`DependenciesOptions`].
#[derive(Debug, Clone, Copy, Default)]
pub struct DependencyPage {
    /// Where the page starts: `0` for the first page, then the next cursor
    /// reported with the previous page.
    pub cursor: u64,
    /// How many children to return. `0` means the default (20). On Redis it is a
    /// hint for the processed, unprocessed and ignored groups.
    pub count: u64,
}

/// Selects the children returned by [`Backend::get_dependencies`]: only the
/// groups whose page is set are returned, one page each.
#[derive(Debug, Clone, Default)]
pub struct DependenciesOptions {
    /// Pages through the completed children.
    pub processed: Option<DependencyPage>,
    /// Pages through the children that have not finished yet.
    pub unprocessed: Option<DependencyPage>,
    /// Pages through the children whose failure was ignored.
    pub ignored: Option<DependencyPage>,
    /// Pages through the children that failed their parent.
    pub failed: Option<DependencyPage>,
}

/// The children of a parent job grouped by status. Children are identified by
/// their key, `{qualified_name}:{id}` (for example `bull:emails:42` on Redis and
/// `emails:42` on PostgreSQL), which works across queues.
///
/// A group that was not requested is `None`; a next cursor is `0` once the
/// last page of its group was returned.
#[derive(Debug, Clone, Default)]
pub struct Dependencies {
    /// Child key → raw JSON return value of every completed child.
    pub processed: Option<HashMap<String, String>>,
    /// Keys of the children that have not finished.
    pub unprocessed: Option<Vec<String>>,
    /// Child key → failure reason of every child whose failure was ignored.
    pub ignored: Option<HashMap<String, String>>,
    /// Keys of the children that failed with `fail_parent_on_failure`.
    pub failed: Option<Vec<String>>,
    /// Cursor of the next processed page (`0` = no more).
    pub next_processed_cursor: u64,
    /// Cursor of the next unprocessed page (`0` = no more).
    pub next_unprocessed_cursor: u64,
    /// Cursor of the next ignored page (`0` = no more).
    pub next_ignored_cursor: u64,
    /// Cursor of the next failed page (`0` = no more).
    pub next_failed_cursor: u64,
}

/// A job scheduler to store with [`Backend::add_job_scheduler`], with the
/// options of the job of its next iteration.
#[derive(Debug, Clone, Default)]
pub struct NewJobScheduler {
    /// Scheduler id.
    pub id: String,
    /// When the next iteration is due (Unix ms). Ignored for `every`
    /// schedulers, whose next iteration the backend computes from `every`,
    /// `offset` and `start_date`.
    pub next_millis: u64,
    /// Name of the jobs the scheduler produces.
    pub name: String,
    /// Cron pattern.
    pub pattern: Option<String>,
    /// Repeat interval (ms).
    pub every: Option<u64>,
    /// IANA time zone.
    pub tz: Option<String>,
    /// Maximum number of iterations.
    pub limit: Option<u64>,
    /// Offset (ms); only set for `every` schedulers.
    pub offset: Option<u64>,
    /// Start date (Unix ms).
    pub start_date: Option<u64>,
    /// End date (Unix ms).
    pub end_date: Option<u64>,
    /// JSON payload of every job.
    pub template_data: Option<serde_json::Value>,
    /// Options of every job.
    pub template_opts: Option<JobOptions>,
    /// Options of the job of the next iteration.
    pub job_opts: JobOptions,
    /// The job that produced this iteration, if any.
    pub producer_id: Option<String>,
}

/// A scheduler id with the due time of its next job, as listed by
/// [`Backend::get_job_schedulers_range`].
#[derive(Debug, Clone)]
pub struct JobSchedulerNext {
    /// Scheduler id.
    pub id: String,
    /// When its next job is due (Unix ms).
    pub next: u64,
}

/// One entry of the queue event stream.
#[derive(Debug, Clone, Default)]
pub struct StreamEvent {
    /// Opaque, backend-specific event id: a stream entry id such as
    /// `1700000000000-0` on Redis, a number such as `42` on PostgreSQL. Ids
    /// increase with every event; pass one as `last_id` to resume after it.
    pub id: String,
    /// Every field of the event, including `event` and `jobId`.
    pub fields: HashMap<String, String>,
}

/// Datastore capability flags reported to the worker.
#[derive(Debug, Clone, Copy)]
pub struct BackendCapabilities {
    /// The blocking primitive can wait for as little as 1 ms.
    pub can_block_for_1ms: bool,
    /// Largest meaningful blocking timeout (ms) for the blocking primitive.
    pub maximum_block_timeout_ms: u64,
    /// The blocking primitive stays quiet while the queue is rate limited and
    /// wakes when the limit is removed or a job is added, so a rate-limited
    /// worker can wait on it for the limit's TTL. When `false`, the primitive
    /// reports work that the limiter still holds back, and the worker waits
    /// with a timer instead.
    pub can_wait_through_rate_limit: bool,
}

impl Default for BackendCapabilities {
    fn default() -> Self {
        Self {
            can_block_for_1ms: true,
            maximum_block_timeout_ms: 10_000,
            can_wait_through_rate_limit: true,
        }
    }
}

/// Describes the role of the backend being built by a [`BackendFactory`].
///
/// Datastore settings such as addresses, credentials or a Redis key prefix
/// belong to the options of the factory itself.
#[derive(Debug, Clone, Default)]
pub struct BackendOptions {
    /// Requests a connection dedicated to [`Backend::wait_for_job`] and
    /// [`Backend::read_events`], so a blocked read never starves other
    /// operations.
    pub with_blocking_connection: bool,
    /// Appended to the base client name of the dedicated blocking connection,
    /// for example `":w:<worker>"` or `":qe"`. An optional hint that a backend
    /// may ignore: the PostgreSQL backend uses it for `application_name`,
    /// while Redis connection naming goes through `Backend::set_name`.
    pub client_name_suffix: String,
    /// The longest blocking read the owner will request (ms). An optional
    /// hint a backend may use to size socket read timeouts or ignore, as the
    /// built-in backends currently do.
    pub block_timeout_ms: u64,
}

// ── Factory ──────────────────────────────────────────────────────────────

/// Builds a [`Backend`] for the queue called `name`.
///
/// It is injected through the `backend` field of
/// [`QueueOptions`](crate::QueueOptions), [`WorkerOptions`](crate::WorkerOptions),
/// [`QueueEventsOptions`](crate::QueueEventsOptions) and
/// [`FlowProducerOptions`](crate::FlowProducerOptions). The queue name has
/// already been validated when the factory is called.
#[async_trait]
pub trait BackendFactory: Send + Sync {
    /// Builds the backend of queue `name`.
    async fn create(&self, name: &str, opts: BackendOptions) -> Result<SharedBackend, Error>;
}

// ── The contract ─────────────────────────────────────────────────────────

/// Datastore-agnostic queue backend. See the [module documentation](self).
#[async_trait]
pub trait Backend: Send + Sync + 'static {
    /// Downcast support (for example to reach the Redis connection of a
    /// [`RedisBackend`](crate::redis_backend::RedisBackend)).
    fn as_any(&self) -> &dyn Any;

    // ── Connection lifecycle ─────────────────────────────────────────────

    /// A short backend identifier, for example `"redis"` or `"postgres"`.
    fn kind(&self) -> &'static str;

    /// Resolves once the backend's connection(s) accept operations.
    async fn wait_until_ready(&self) -> Result<(), Error>;

    /// Releases every connection owned by the backend. Connections that were
    /// supplied by the caller are left open.
    async fn close(&self) -> Result<(), Error>;

    /// Labels the connection used for blocking reads, for observability. A no-op
    /// for backends without such a concept.
    async fn set_name(&self, name: &str) -> Result<(), Error>;

    /// Reports whether `err` is a connectivity or availability problem worth
    /// retrying, as opposed to a logic error.
    fn is_transient_error(&self, err: &Error) -> bool;

    /// Datastore capability flags.
    fn capabilities(&self) -> BackendCapabilities;

    // ── Queue identity ───────────────────────────────────────────────────

    /// The bare queue name.
    fn queue_name(&self) -> &str;

    /// The cross-backend logical identifier of the queue, used for example as a
    /// flow parent reference. Redis: `{prefix}:{queue}`; backends without a
    /// prefix (PostgreSQL) return the bare queue name, as Node does.
    fn qualified_name(&self) -> String;

    /// Resolves the parent a job is added under into the identifiers the
    /// backend persists, without touching the datastore. The result matches
    /// what fetching the job later reports as [`JobRecord::parent`] and
    /// [`JobRecord::parent_key`].
    fn resolve_parent(&self, parent: &ParentOptions) -> Result<ResolvedParent, Error>;

    /// Builds the connection name used for worker discovery. Redis:
    /// `{prefix}:{base64(queue)}{suffix}`; PostgreSQL: `{queue}{suffix}`.
    fn client_name(&self, suffix: &str) -> String;

    // ── Adding jobs ──────────────────────────────────────────────────────

    /// Adds a single job, routing it to its initial state (wait, delayed,
    /// prioritized, waiting-children) based on its options, and returns its id.
    async fn add_job(&self, job: &NewJob) -> Result<String, Error>;

    /// Adds many jobs in a single efficient operation (a Redis pipeline, an SQL
    /// transaction, …) and returns their ids in order. When the datastore
    /// rejects a job it returns an error; PostgreSQL then adds none of them,
    /// while Redis keeps those it accepted.
    async fn add_jobs(&self, jobs: &[NewJob]) -> Result<Vec<String>, Error>;

    // ── Job state transitions ────────────────────────────────────────────

    /// Atomically moves the next eligible job to active, locks it with
    /// `opts.token` for `opts.lock_duration` and returns it. When no job can be
    /// fetched it returns a result with a `None` job and the reason (see
    /// [`FetchResult`]). It never blocks waiting for a job.
    async fn move_to_active(&self, opts: &MoveToActiveOptions) -> Result<FetchResult, Error>;

    /// Moves an active job owned by `opts.token` to completed and records
    /// `return_value` (a JSON document). When `opts.fetch_next` is set it then
    /// fetches the next job exactly as [`move_to_active`](Self::move_to_active)
    /// would, locked with the same token, and reports it in
    /// [`FinishResult::next`].
    async fn move_to_completed(
        &self,
        job_id: &str,
        return_value: &str,
        opts: &FinishOptions,
    ) -> Result<FinishResult, Error>;

    /// Moves an active job owned by `opts.token` to failed and records
    /// `failure`. Fetching the next job works as in
    /// [`move_to_completed`](Self::move_to_completed).
    async fn move_to_failed(
        &self,
        job_id: &str,
        failure: &FailureInfo,
        opts: &FinishOptions,
    ) -> Result<FinishResult, Error>;

    /// Reschedules an active job owned by `token` to run after `delay` ms. With
    /// `opts.fetch_next` it then tries to fetch the next job, locked with the
    /// same token, and returns the outcome; otherwise it returns `None`.
    ///
    /// Unlike the finishing operations it may report only a fetched job,
    /// without the rate-limit or delayed-job hints, so a result with a `None`
    /// job means "fetch again", not "drained".
    ///
    /// An empty `token` skips the lock check (Node's default token `"0"`).
    async fn move_to_delayed(
        &self,
        job_id: &str,
        token: &str,
        delay: u64,
        opts: &MoveToDelayedOptions,
    ) -> Result<Option<FetchResult>, Error>;

    /// Puts an active job back in the wait list (or the prioritized set,
    /// keeping its priority) without counting an attempt, and releases its
    /// lock. Workers use it when a processor reports that the queue is rate
    /// limited. An empty `token` skips the lock check. Returns the remaining
    /// rate-limit time (ms), or `0` when the queue is not rate limited.
    async fn move_job_from_active_to_wait(&self, job_id: &str, token: &str) -> Result<u64, Error>;

    /// Parks an active parent job until its children finish. `child_key` is the
    /// key (`{qualified_name}:{id}`) of the child the job waits for, if any.
    /// Returns `true` when the job was moved and `false` when there were no
    /// pending dependencies.
    async fn move_to_waiting_children(
        &self,
        job_id: &str,
        token: &str,
        child_key: Option<&str>,
    ) -> Result<bool, Error>;

    /// Puts an active job straight back into the wait list.
    async fn retry_job(
        &self,
        job_id: &str,
        token: &str,
        lifo: bool,
        failure: Option<&FailureInfo>,
    ) -> Result<(), Error>;

    /// Reprocesses a completed or failed job, resetting its attempt counters as
    /// `opts` asks.
    async fn retry_finished_job(
        &self,
        job_id: &str,
        state: JobState,
        lifo: bool,
        opts: &RetryOptions,
    ) -> Result<(), Error>;

    /// Makes a delayed job available immediately.
    async fn promote(&self, job_id: &str) -> Result<(), Error>;

    /// Recovers active jobs whose lock expired and returns the ids of the jobs
    /// that stalled.
    async fn move_stalled_jobs_to_wait(&self, opts: &StalledOptions) -> Result<Vec<String>, Error>;

    // ── Bulk and administrative transitions ──────────────────────────────

    /// Moves up to `count` jobs of `state` (completed or failed) that finished
    /// at or before `timestamp` (Unix ms) back to wait. Returns a cursor, not a
    /// count: `0` once nothing is left to move, positive while more may remain.
    async fn retry_finished_jobs(
        &self,
        state: JobState,
        count: u64,
        timestamp: u64,
    ) -> Result<i64, Error>;

    /// Moves up to `count` delayed jobs back to wait. Returns a cursor as
    /// [`retry_finished_jobs`](Self::retry_finished_jobs) does.
    async fn promote_jobs(&self, count: u64) -> Result<i64, Error>;

    /// Pauses (`true`) or resumes (`false`) the whole queue.
    async fn pause(&self, paused: bool) -> Result<(), Error>;

    /// Whether the queue is paused.
    async fn is_paused(&self) -> Result<bool, Error>;

    /// Removes waiting jobs, and delayed jobs too when `delayed` is `true`.
    async fn drain(&self, delayed: bool) -> Result<(), Error>;

    /// Removes up to `limit` jobs of `state` that finished before `timestamp`
    /// (Unix ms) and returns their ids. `limit == 0` means no limit.
    async fn clean_jobs(
        &self,
        state: JobState,
        timestamp: u64,
        limit: u64,
    ) -> Result<Vec<String>, Error>;

    /// Destroys the queue and its contents, removing up to `count` jobs per
    /// call. Returns a cursor: `0` once the obliteration is complete.
    async fn obliterate(&self, force: bool, count: u64) -> Result<i64, Error>;

    // ── Locks ────────────────────────────────────────────────────────────

    /// Refreshes the lock of one active job. Fails with
    /// [`Error::JobLockNotExist`] / a script error when the lock is gone or
    /// owned by another token.
    async fn extend_lock(&self, job_id: &str, token: &str, duration: u64) -> Result<(), Error>;

    /// Refreshes the locks of several active jobs at once and returns the ids
    /// whose lock could not be extended.
    async fn extend_locks(&self, locks: &[JobLock], duration: u64) -> Result<Vec<String>, Error>;

    // ── Job mutations ────────────────────────────────────────────────────

    /// Replaces the JSON payload of a job.
    async fn update_data(&self, job_id: &str, data: &serde_json::Value) -> Result<(), Error>;

    /// Stores a job's progress and emits the progress event.
    async fn update_progress(&self, job_id: &str, progress: &JobProgress) -> Result<(), Error>;

    /// Appends a row to the job's log, keeping at most `keep_logs` rows when
    /// set, and returns the number of rows.
    async fn add_log(&self, job_id: &str, row: &str, keep_logs: Option<u32>) -> Result<u64, Error>;

    /// Removes the log rows of a job, keeping the latest `keep_logs` rows when
    /// set.
    async fn clear_logs(&self, job_id: &str, keep_logs: Option<u32>) -> Result<(), Error>;

    /// Returns the log rows at positions `start..=end` (a negative `end` counts
    /// from the last row) and the total row count.
    async fn get_job_logs(
        &self,
        job_id: &str,
        start: i64,
        end: i64,
    ) -> Result<(Vec<String>, u64), Error>;

    /// Changes the delay (ms) of a delayed job.
    async fn change_delay(&self, job_id: &str, delay: u64) -> Result<(), Error>;

    /// Changes the priority (and lifo flag) of a waiting job.
    async fn change_priority(&self, job_id: &str, priority: u32, lifo: bool) -> Result<(), Error>;

    /// Deletes a job and, optionally, its children. Returns `false` when the
    /// job (or a dependency) is locked by another worker.
    async fn remove(&self, job_id: &str, remove_children: bool) -> Result<bool, Error>;

    // ── Queue and job queries ────────────────────────────────────────────

    /// The state of a job, or [`JobState::Unknown`].
    async fn get_state(&self, job_id: &str) -> Result<JobState, Error>;

    /// The stored job, or `None` when it does not exist.
    async fn get_job(&self, job_id: &str) -> Result<Option<JobRecord>, Error>;

    /// The jobs of each of `types` in turn, those at positions `start..=end` of
    /// that type, ordered as [`get_ranges`](Self::get_ranges) orders them. A job
    /// is returned once even if it shows up in two types, and jobs removed
    /// meanwhile are skipped.
    ///
    /// `types` are Node job types: `wait`/`waiting`, `paused`, `active`,
    /// `delayed`, `prioritized`, `completed`, `failed`, `waiting-children`.
    async fn get_jobs(
        &self,
        types: &[String],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<JobRecord>, Error>;

    /// The number of jobs per requested type (see [`get_jobs`](Self::get_jobs)),
    /// in order.
    async fn get_counts(&self, types: &[String]) -> Result<Vec<u64>, Error>;

    /// The ids of the jobs of each of `types` in turn, those at positions
    /// `start..=end` (a negative `end` counts from the last one) of that type,
    /// oldest or first due first when `asc` is set. An id is returned once even
    /// if it shows up in two types.
    async fn get_ranges(
        &self,
        types: &[String],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<String>, Error>;

    /// Whether the queue reached its global concurrency limit.
    async fn is_maxed(&self) -> Result<bool, Error>;

    /// The time left in the current rate limit window (ms), once at least
    /// `max_jobs` jobs were counted in it, and `0` otherwise. A `max_jobs` of
    /// `0` uses the max of the global rate limit and, without one, returns the
    /// time left whatever the count, or `-2` when no window is open (`-1` for a
    /// window without expiry), as Redis `PTTL` does.
    async fn get_rate_limit_ttl(&self, max_jobs: u64) -> Result<i64, Error>;

    /// Rate limits the whole queue for `ttl` ms (at least 1), as if the
    /// limiter's window were full.
    async fn set_rate_limit(&self, ttl: u64) -> Result<(), Error>;

    /// Clears the rate limit window. Returns `true` when there was one.
    async fn remove_rate_limit(&self) -> Result<bool, Error>;

    /// Metrics collected for the `Completed` or `Failed` state. `start..=end`
    /// select the data points (`end == -1` for all).
    async fn get_metrics(&self, state: JobState, start: i64, end: i64) -> Result<Metrics, Error>;

    /// The connection list(s) of the datastore, used for worker discovery, in
    /// the `CLIENT LIST` format: one string per server (a cluster has several),
    /// one connection per line as space-separated `key=value` fields, including
    /// `name`. Redis returns `CLIENT LIST` itself; other backends report their
    /// named connections as `name=<name>` lines, or nothing.
    async fn get_client_list(&self) -> Result<Vec<String>, Error>;

    /// For each of `priorities`, how many waiting jobs have that priority; `0`
    /// counts the waiting jobs without a priority.
    async fn get_counts_per_priority(&self, priorities: &[u32]) -> Result<Vec<u64>, Error>;

    /// How many delayed jobs are due strictly before `before` (Unix ms).
    async fn get_delayed_count(&self, before: u64) -> Result<u64, Error>;

    // ── Queue metadata ───────────────────────────────────────────────────

    /// Sets one or more queue metadata fields.
    async fn set_queue_meta(&self, values: &[(String, String)]) -> Result<(), Error>;

    /// Reads a single metadata field, `None` when it does not exist.
    async fn get_queue_meta_field(&self, field: &str) -> Result<Option<String>, Error>;

    /// Every field of the queue metadata, or an empty map when there is none.
    async fn get_queue_meta(&self) -> Result<HashMap<String, String>, Error>;

    /// Removes metadata fields.
    async fn remove_queue_meta_fields(&self, fields: &[&str]) -> Result<(), Error>;

    // ── Events and the worker blocking primitive ─────────────────────────

    /// The id of the newest event, or `"0-0"` when there is none (the Redis
    /// stream syntax, which other backends reuse for "before the first event").
    /// Reading from it only yields events produced afterwards.
    async fn last_event_id(&self) -> Result<String, Error>;

    /// Blocks up to `block` ms waiting for events newer than `last_id`. Returns
    /// no events when the wait times out. `block == 0` blocks indefinitely where
    /// the backend supports it.
    async fn read_events(&self, last_id: &str, block: u64) -> Result<Vec<StreamEvent>, Error>;

    /// Trims the event stream to about `max_length` events and returns how many
    /// it removed.
    async fn trim_events(&self, max_length: u64) -> Result<u64, Error>;

    /// Appends an event called `event` with `fields` (besides the `event`
    /// field) to the event stream, trimmed to about `max_events` where the
    /// backend trims on add, and returns its id.
    async fn publish_event(
        &self,
        event: &str,
        fields: &HashMap<String, String>,
        max_events: u64,
    ) -> Result<String, Error>;

    /// Blocks up to `timeout` ms until the queue signals that a job may be
    /// available or that a delayed job was scheduled. A timeout is not an
    /// error: it returns a default [`WaitResult`]. Uses the connection
    /// dedicated to blocking reads.
    ///
    /// A backend MAY return early, with or without `woken`, for example when a
    /// signal was meant for another worker or its blocking primitive cannot wait
    /// that long. The caller must cope by fetching again or waiting again; it
    /// must never rely on `wait_for_job` for timing.
    ///
    /// Workers may call it while some of their jobs are still being processed,
    /// so it must not report work that cannot be claimed, for example while the
    /// queue is paused or at its global concurrency limit.
    async fn wait_for_job(&self, timeout: u64) -> Result<WaitResult, Error>;

    // ── Flows ────────────────────────────────────────────────────────────

    /// Returns a backend for another queue of the same namespace that shares
    /// this backend's connections, as Node's `forQueue` does. `name` is a bare
    /// queue name or a qualified name as returned by
    /// [`qualified_name`](Self::qualified_name). The returned backend does not
    /// own the connections and stops working once this backend is closed.
    fn for_queue(&self, name: &str) -> Result<SharedBackend, Error>;

    /// Inserts the jobs of one or more flows in a single operation and returns
    /// their ids in order. Each entry names its own queue, which may differ from
    /// this backend's. Entries are ordered so that a parent comes before its
    /// children, and a parent is released from waiting-children only once the
    /// whole tree has been inserted, if none of its children is pending.
    ///
    /// When the datastore rejects an entry (its parent does not exist, or it
    /// already exists under another parent) it returns an error for the first
    /// rejected entry. A datastore that can roll back, such as PostgreSQL, then
    /// adds none of the entries; Redis keeps those it accepted.
    async fn add_flow(&self, entries: &[FlowEntry]) -> Result<Vec<String>, Error>;

    /// The children of a parent job grouped by status. With `None` options every
    /// group is returned in full; otherwise only the requested groups are, one
    /// page each, with the cursor of the next page.
    async fn get_dependencies(
        &self,
        job_id: &str,
        opts: Option<&DependenciesOptions>,
    ) -> Result<Dependencies, Error>;

    /// How many children of a parent job are in each status.
    async fn get_dependency_counts(
        &self,
        job_id: &str,
    ) -> Result<crate::types::DependenciesCount, Error>;

    /// Child key → raw JSON return value of every completed child of a parent.
    async fn get_processed_children_values(
        &self,
        job_id: &str,
    ) -> Result<HashMap<String, String>, Error>;

    /// Child key → failure reason of every child of a parent whose failure was
    /// ignored (`ignore_dependency_on_failure` or `continue_parent_on_failure`).
    async fn get_ignored_children_failures(
        &self,
        job_id: &str,
    ) -> Result<HashMap<String, String>, Error>;

    /// Detaches a job that has not finished yet from the parent stored under
    /// `parent_key` (see [`JobRecord::parent_key`]), and moves the parent to
    /// wait when it was its last pending child. Returns `false` when there was
    /// no such dependency.
    async fn remove_child_dependency(&self, job_id: &str, parent_key: &str) -> Result<bool, Error>;

    /// Removes, recursively, the children of a parent job that have not been
    /// processed yet. Active, completed and failed children, and locked ones,
    /// are kept.
    async fn remove_unprocessed_children(&self, job_id: &str) -> Result<(), Error>;

    // ── Job schedulers ───────────────────────────────────────────────────

    /// Creates the job scheduler `s.id`, or replaces its schedule and template,
    /// and adds the job of its next iteration, removing the pending job of the
    /// previous one. Returns the id of the added job and its delay (ms).
    async fn add_job_scheduler(&self, s: &NewJobScheduler) -> Result<(String, u64), Error>;

    /// Advances the job scheduler `scheduler_id` to the iteration due at
    /// `next_millis` and adds its job, with options `job_opts` and the stored
    /// template data (`template_data` is a fallback). Only the job of the
    /// current iteration, `producer_id`, may advance it. Returns the id of the
    /// added job, or `None` when none was added: the scheduler is gone,
    /// `producer_id` is not the current iteration, or the job already exists (a
    /// `duplicated` event is then emitted).
    async fn update_job_scheduler_next_millis(
        &self,
        scheduler_id: &str,
        next_millis: u64,
        template_data: Option<&serde_json::Value>,
        job_opts: &JobOptions,
        producer_id: &str,
    ) -> Result<Option<String>, Error>;

    /// Removes a job scheduler and the job of its next iteration while that job
    /// is still delayed. Reports whether the scheduler existed.
    async fn remove_job_scheduler(&self, scheduler_id: &str) -> Result<bool, Error>;

    /// A job scheduler with the due time of its next job, or `None` when it does
    /// not exist.
    async fn get_job_scheduler(
        &self,
        scheduler_id: &str,
    ) -> Result<Option<JobSchedulerJson>, Error>;

    /// The job schedulers ranked `start..=end` (a negative `end` counts from the
    /// last one) by the due time of their next job, latest first unless `asc`.
    async fn get_job_schedulers_range(
        &self,
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<JobSchedulerNext>, Error>;

    /// The number of job schedulers.
    async fn get_job_schedulers_count(&self) -> Result<u64, Error>;

    /// Whether `id` is a job scheduler, as opposed to a legacy repeatable job.
    async fn is_job_scheduler(&self, id: &str) -> Result<bool, Error>;

    // ── Deduplication ────────────────────────────────────────────────────

    /// The id of the job that holds the deduplication id `dedup_id`, or `None`
    /// when no job holds it: it was never set, was removed, or its TTL expired.
    async fn get_deduplication_job_id(&self, dedup_id: &str) -> Result<Option<String>, Error>;

    /// Releases the deduplication id `dedup_id` if the job `job_id` still holds
    /// it, and reports whether it did.
    async fn remove_deduplication_key(&self, dedup_id: &str, job_id: &str) -> Result<bool, Error>;

    /// Releases the deduplication id `dedup_id`, whichever job holds it, and
    /// reports whether there was one to release.
    async fn delete_deduplication_key(&self, dedup_id: &str) -> Result<bool, Error>;
}
