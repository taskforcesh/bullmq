//! [`PostgresBackend`], the PostgreSQL implementation of [`Backend`].

use std::any::Any;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use serde_json::Value;
use sqlx::postgres::{PgConnectOptions, PgRow};
use sqlx::{PgPool, Row};
use tokio::sync::watch;
use tokio::time::Instant;

use crate::backend::{
    Backend, BackendCapabilities, BackendFactory, BackendOptions, Dependencies,
    DependenciesOptions, FailureInfo, FetchResult, FinishOptions, FinishResult, FlowEntry, JobLock,
    JobRecord, JobSchedulerNext, MoveToActiveOptions, MoveToDelayedOptions, NewJob,
    NewJobScheduler, ResolvedParent, SharedBackend, StalledOptions, StreamEvent, WaitResult,
};
use crate::error::{error_code, Error};
use crate::job_scheduler::JobSchedulerJson;
use crate::options::{JobOptions, ParentOptions, RateLimiterOptions};
use crate::queue::SPACE_IN_NAME;
use crate::types::{
    DependenciesCount, JobProgress, JobState, Metrics, MetricsMeta, ParentKeys, RemoveOnFinish,
    RetryOptions,
};

use super::client_name::client_name_as_set;
use super::errors::{
    backend_error, for_job, is_foreign_key_violation, is_transient, job_code_error, map_sqlx,
};
use super::listener::{Listener, EVENTS_CHANNEL, JOBS_CHANNEL};
use super::migrate::server_major;
use super::options::PostgresOptions;
use super::pool::{close_pool, Hub};
use super::record::{
    clamp_i32, clamp_u64_i32, encode_opts, int_at, int_col, job_from_row, lock_token_of,
    negative_code, now_ms, prepare_add, scheduler_from_row, scheduler_opts, template_data, to_i64,
    to_u64, BatchEntry,
};
use super::sql::cmd;

/// The lock duration used when none is given, as in the other ports.
const DEFAULT_LOCK_MILLIS: i64 = 30_000;
/// The page size of [`Backend::get_dependencies`] when a page does not set one,
/// as in Node.js.
const DEFAULT_DEPENDENCY_PAGE: u64 = 20;
/// The most events read per round trip.
const EVENT_READ_BATCH: i64 = 100;

/// Job ids fetched per query by `get_jobs`.
const GET_JOBS_BATCH: usize = 500;

/// Longest a blocking event read sleeps between reads of the event table, so
/// an event whose notification was coalesced away is still found.
const EVENT_POLL_INTERVAL: Duration = Duration::from_secs(5);
/// Largest meaningful blocking timeout (ms): PostgreSQL `LISTEN`/`NOTIFY` keeps
/// its connection open and re-arms the wait to the next due delayed job, so
/// there is no reason to cap it at 10 seconds as on Redis.
const MAXIMUM_BLOCK_TIMEOUT_MS: u64 = 3_600_000;
/// How long `close` waits, in total, for in-flight best-effort metrics writes.
const METRICS_DRAIN_TIMEOUT: Duration = Duration::from_secs(5);

/// Signals that a backend (and the ones derived from it) was closed.
struct Lifetime {
    closed: watch::Sender<bool>,
    /// The backends derived with `for_queue`, closed along with this one.
    children: std::sync::Mutex<Vec<std::sync::Weak<Lifetime>>>,
}

impl Lifetime {
    fn new() -> Self {
        Self {
            closed: watch::channel(false).0,
            children: std::sync::Mutex::new(Vec::new()),
        }
    }

    /// The lifetime of a backend derived from this one: closing it leaves this
    /// one open, closing this one closes it.
    fn child(&self) -> Arc<Lifetime> {
        let child = Arc::new(Lifetime::new());
        let mut children = self.children.lock().unwrap_or_else(|e| e.into_inner());
        if self.is_closed() {
            child.close();
        } else {
            children.retain(|c| c.strong_count() > 0);
            children.push(Arc::downgrade(&child));
        }
        child
    }

    fn is_closed(&self) -> bool {
        *self.closed.borrow()
    }

    fn close(&self) {
        let children = {
            let mut children = self.children.lock().unwrap_or_else(|e| e.into_inner());
            self.closed.send_replace(true);
            std::mem::take(&mut *children)
        };
        for child in children.iter().filter_map(std::sync::Weak::upgrade) {
            child.close();
        }
    }

    fn subscribe(&self) -> watch::Receiver<bool> {
        self.closed.subscribe()
    }
}

/// What [`PostgresBackend::wait_for_job`] needs to know about the queue.
struct QueueProbe {
    /// A job is waiting and the queue is neither paused nor at its global
    /// concurrency limit.
    claimable: bool,
    /// The queue is paused or at its global concurrency limit, so no job can
    /// be claimed, delayed or not.
    held: bool,
    /// When the next delayed job is due (Unix ms).
    next_delayed: Option<i64>,
}

/// The settings of a fetch shared by `move_to_active` and the commands that
/// fetch the next job.
struct FetchArgs {
    token: String,
    lock_ms: i64,
    worker_name: Option<String>,
    limiter_max: Option<i32>,
    limiter_duration: Option<i64>,
}

impl FetchArgs {
    fn new(
        token: &str,
        lock_duration: u64,
        worker_name: Option<&str>,
        limiter: Option<&RateLimiterOptions>,
    ) -> Self {
        let lock_ms = to_i64(lock_duration);
        Self {
            token: lock_token(token),
            lock_ms: if lock_ms <= 0 {
                DEFAULT_LOCK_MILLIS
            } else {
                lock_ms
            },
            worker_name: worker_name.filter(|n| !n.is_empty()).map(str::to_string),
            limiter_max: limiter.map(|l| clamp_u64_i32(l.max)),
            limiter_duration: limiter.map(|l| to_i64(l.duration)),
        }
    }
}

/// Maps an empty token to `"0"`, the token the shared commands treat as "skip
/// the lock check", as Node's default token does.
fn lock_token(token: &str) -> String {
    if token.is_empty() {
        "0".to_string()
    } else {
        token.to_string()
    }
}

/// Turns a removal policy into the retention parameters of the finishing
/// commands, as Node's `normalizeKeep` does: `(remove_all, keep_age,
/// keep_count)`.
fn keep_args(keep: Option<&RemoveOnFinish>) -> (bool, Option<i64>, Option<i32>) {
    // Removing every job, or keeping a count of 0, removes the job straight
    // away, as on Redis. The keep-count retention of the shared SQL would
    // instead trim the whole finished set down to 0 jobs, so ask for the
    // removal of this job only.
    match keep {
        None | Some(RemoveOnFinish::Bool(false)) => (false, None, None),
        Some(RemoveOnFinish::Bool(true)) | Some(RemoveOnFinish::Count(0)) => (true, None, None),
        Some(RemoveOnFinish::Count(n)) => (false, None, Some(clamp_u64_i32(*n as u64))),
        Some(RemoveOnFinish::Options(k)) => {
            if k.count == Some(0) {
                return (true, None, None);
            }
            (
                false,
                k.age.map(to_i64),
                k.count.map(|c| clamp_u64_i32(c as u64)),
            )
        }
    }
}

/// The stack trace parameter: a JSON array, or NULL when there are no frames
/// so the shared SQL keeps the trace stored by earlier attempts.
fn stacktrace_arg(trace: &[String]) -> Option<Value> {
    if trace.is_empty() {
        None
    } else {
        Some(Value::Array(
            trace.iter().cloned().map(Value::String).collect(),
        ))
    }
}

/// The failed reason and stack trace parameters, NULL when there is no
/// failure to record.
fn failure_args(failure: Option<&FailureInfo>) -> (Option<String>, Option<Value>) {
    match failure {
        None => (None, None),
        Some(f) => (Some(f.reason.clone()), stacktrace_arg(&f.stacktrace)),
    }
}

/// Accepts a bare queue name or a Redis style `{prefix}:{queue}` one and
/// returns the queue name.
fn bare_queue_name(name: &str) -> Result<String, Error> {
    let queue = name.rsplit_once(':').map_or(name, |(_, queue)| queue);
    if queue.is_empty() {
        return Err(Error::InvalidConfig(
            "queue name must be provided".to_string(),
        ));
    }
    Ok(queue.to_string())
}

/// Validates the name of the queue a backend is built for.
fn validate_queue_name(name: &str) -> Result<(), Error> {
    if name.is_empty() || name.contains(':') {
        return Err(Error::InvalidConfig(
            "Queue name must be non-empty and cannot contain :".to_string(),
        ));
    }
    Ok(())
}

/// The event id a stored event is read back as.
fn event_cursor(id: &str) -> Result<Option<i64>, Error> {
    if id == "$" {
        return Ok(None);
    }
    let head = id.split('-').next().unwrap_or(id);
    head.parse::<i64>()
        .map(Some)
        .map_err(|_| Error::InvalidConfig(format!("invalid event id {id:?}")))
}

/// Builds an event with the fields of a Redis stream entry: strings as they
/// are, other JSON values as their JSON text.
fn stream_event(id: i64, name: String, data: Option<Value>) -> StreamEvent {
    let mut fields = HashMap::new();
    if let Some(Value::Object(map)) = data {
        for (key, value) in map {
            let text = match value {
                Value::String(s) => s,
                other => other.to_string(),
            };
            fields.insert(key, text);
        }
    }
    fields.insert("event".to_string(), name);
    StreamEvent {
        id: id.to_string(),
        fields,
    }
}

/// A scalar integer result of a command.
fn scalar(row: &PgRow) -> Result<i64, Error> {
    Ok(int_at(row, 0)?.unwrap_or(0))
}

/// A job state as the type names of the shared commands.
fn state_name(state: JobState) -> &'static str {
    state.as_str()
}

/// A metrics statement that no longer borrows the backend.
struct MetricsStatement {
    pool: PgPool,
    queue: String,
    kind: String,
    max_data_points: i32,
    finished_on: i64,
}

impl MetricsStatement {
    async fn run(self) {
        let _ = sqlx::query(cmd::COLLECT_METRICS)
            .bind(self.queue)
            .bind(self.kind)
            .bind(self.max_data_points)
            .bind(self.finished_on)
            .execute(&self.pool)
            .await;
    }
}

/// The PostgreSQL implementation of [`Backend`].
///
/// It stores queues in PostgreSQL tables and drives every state transition
/// through the SQL shared by all BullMQ ports (the migrations and commands of
/// `src/postgres`), so Rust producers and workers interoperate with the
/// Node.js, Python, Elixir, Go and .NET ports on the same schema.
///
/// Build it through a [`PostgresBackendFactory`](super::PostgresBackendFactory)
/// (see [`PostgresBackend::factory`]), which lets queues, workers, queue
/// events and flow producers share one connection pool, or directly with
/// [`PostgresBackend::new`].
pub struct PostgresBackend {
    name: String,
    hub: Arc<Hub>,
    pool: PgPool,
    life: Arc<Lifetime>,
    connect: PgConnectOptions,
    /// Whether this backend registered as a user of the pool, and so releases
    /// it when closed. Backends derived with `for_queue` do not.
    owns_pool_use: bool,
    /// The registration as a user of the pool, shared with the backends
    /// derived by `for_queue` so the pool outlives the jobs that use them.
    lease: Arc<PoolLease>,
    ready: AtomicBool,
    server_major: AtomicI32,
    jobs: Listener,
    events: Listener,
    /// The due time of the delayed job `wait_for_job` reported last.
    reported_delay: AtomicI64,
}

/// A backend's registration as a user of the shared pool. The registration is
/// released by an explicit `close`, or when the last backend holding the lease
/// (the one that made it and those derived with `for_queue`, such as the ones
/// behind the jobs of a flow) is dropped, so a dropped `FlowProducer` does not
/// close the pool under the jobs it returned. The last release closes an owned
/// pool.
struct PoolLease {
    hub: Arc<Hub>,
    released: AtomicBool,
    /// Metrics writes running off the caller's path, awaited by `close` so
    /// closing the pool does not drop the counts they still have to write.
    metrics: std::sync::Mutex<Vec<tokio::task::JoinHandle<()>>>,
}

impl PoolLease {
    /// Runs a metrics write in the background and keeps its handle.
    fn spawn_metrics(&self, statement: MetricsStatement) {
        let handle = tokio::spawn(statement.run());
        if let Ok(mut pending) = self.metrics.lock() {
            pending.retain(|h| !h.is_finished());
            pending.push(handle);
        }
    }

    /// Waits for the metrics writes still running, giving all of them
    /// [`METRICS_DRAIN_TIMEOUT`] together and aborting those that are not done
    /// by then. The writes are best effort, so a statement stuck behind a row
    /// lock must not hold up closing.
    async fn drain_metrics(&self) {
        let pending = match self.metrics.lock() {
            Ok(mut pending) => std::mem::take(&mut *pending),
            Err(_) => return,
        };
        let deadline = tokio::time::Instant::now() + METRICS_DRAIN_TIMEOUT;
        for mut handle in pending {
            if tokio::time::timeout_at(deadline, &mut handle)
                .await
                .is_err()
            {
                handle.abort();
            }
        }
    }

    /// Releases the registration once, returning the pool when it was the
    /// last user of an owned one.
    fn release(&self) -> Option<PgPool> {
        if self.released.swap(true, Ordering::AcqRel) {
            None
        } else {
            self.hub.release()
        }
    }
}

impl Drop for PoolLease {
    /// Releases the registration of a backend dropped without being closed,
    /// such as one whose queue failed to initialize, so the shared pool can
    /// still be closed by the last of the remaining backends.
    fn drop(&mut self) {
        if let Some(pool) = self.release() {
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                handle.spawn(async move { close_pool(&pool).await });
            }
        }
    }
}

impl std::fmt::Debug for PostgresBackend {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PostgresBackend")
            .field("queue", &self.name)
            .field("schema", &self.hub.schema)
            .finish()
    }
}

/// Bulk lock renewal that only renews leases that have not expired. Returns
/// the ids that could not be renewed, in input order. Params: `$1` queue,
/// `$2` ids, `$3` tokens, `$4` lock duration, `$5` now (ms).
const EXTEND_LIVE_LOCKS: &str = "\
WITH input AS ( \
  SELECT ids.job_id, toks.token, ids.ord \
    FROM unnest($2::text[]) WITH ORDINALITY AS ids(job_id, ord) \
    JOIN unnest($3::text[]) WITH ORDINALITY AS toks(token, ord) USING (ord) \
), \
updated AS ( \
  UPDATE job \
     SET locked_until_ms = $5::bigint + $4::bigint \
    FROM input \
   WHERE queue = $1 AND id = input.job_id AND state = 'active' \
     AND lock_token = input.token AND locked_until_ms > $5::bigint \
  RETURNING id \
) \
SELECT input.job_id AS id FROM input \
  LEFT JOIN updated ON updated.id = input.job_id \
 WHERE updated.id IS NULL \
 ORDER BY input.ord";

impl PostgresBackend {
    /// Cleans active jobs older than `timestamp`, skipping any whose lock is
    /// still live. The shared `clean` function checks only the creation time,
    /// so it could delete a job a worker has just claimed. Candidates are
    /// picked here (grace measured from the latest of the creation and
    /// processing times) and each is removed through `remove`, which checks
    /// the lock and deletes in one statement.
    async fn clean_active(&self, timestamp: u64, limit: u64) -> Result<Vec<String>, Error> {
        let pool = self.ready().await?;
        let candidates: Vec<String> = sqlx::query_scalar(
            "SELECT id FROM job \
             WHERE queue = $1 AND state = 'active' AND scheduler_id IS NULL \
               AND GREATEST(added_at_ms, COALESCE(processed_at_ms, 0)) <= $2 \
               AND (lock_token IS NULL OR locked_until_ms IS NULL OR locked_until_ms <= $3) \
             ORDER BY seq LIMIT NULLIF($4, 0)",
        )
        .bind(&self.name)
        .bind(to_i64(timestamp))
        .bind(now_ms())
        .bind(clamp_u64_i32(limit))
        .fetch_all(pool)
        .await
        .map_err(map_sqlx)?;
        let mut removed = Vec::with_capacity(candidates.len());
        for id in candidates {
            // The candidate may have completed, been retried or been locked
            // since it was selected, and the shared `remove` function does not
            // look at the state. Lock the row and check the same predicates
            // again in the transaction that removes it.
            let mut tx = pool.begin().await.map_err(map_sqlx)?;
            let parent: Option<(Option<String>, Option<String>)> = sqlx::query_as(
                "SELECT parent_queue, parent_id FROM job WHERE queue = $1 AND id = $2",
            )
            .bind(&self.name)
            .bind(&id)
            .fetch_optional(&mut *tx)
            .await
            .map_err(map_sqlx)?;
            let Some((parent_queue, parent_id)) = parent else {
                continue;
            };
            // Take the advisory locks in the order `move_to_failed` does: the
            // candidate's own lock first (a child that completes takes it
            // before it touches the dependency rows this removal cascades
            // to), then its parent's, the one `handle_child_failure` takes.
            // Both are taken before the row lock. Every path orders them from
            // the job up to its ancestors, so none waits on another in
            // opposite order.
            sqlx::query("SELECT pg_advisory_xact_lock(hashtext('bullmq:parent:' || $1::text || ':' || $2::text))")
                .bind(&self.name)
                .bind(&id)
                .execute(&mut *tx)
                .await
                .map_err(map_sqlx)?;
            if let (Some(pq), Some(pid)) = (parent_queue, parent_id) {
                sqlx::query("SELECT pg_advisory_xact_lock(hashtext('bullmq:parent:' || $1::text || ':' || $2::text))")
                    .bind(pq)
                    .bind(pid)
                    .execute(&mut *tx)
                    .await
                    .map_err(map_sqlx)?;
            }
            let still_expired = sqlx::query_scalar::<_, i32>(
                "SELECT 1 FROM job \
                 WHERE queue = $1 AND id = $2 AND state = 'active' AND scheduler_id IS NULL \
                   AND GREATEST(added_at_ms, COALESCE(processed_at_ms, 0)) <= $3 \
                   AND (lock_token IS NULL OR locked_until_ms IS NULL OR locked_until_ms <= $4) \
                 FOR UPDATE",
            )
            .bind(&self.name)
            .bind(&id)
            .bind(to_i64(timestamp))
            .bind(now_ms())
            .fetch_optional(&mut *tx)
            .await
            .map_err(map_sqlx)?;
            if still_expired.is_none() {
                continue;
            }
            let row = sqlx::query(cmd::REMOVE)
                .bind(&self.name)
                .bind(&id)
                .bind(false)
                .fetch_one(&mut *tx)
                .await
                .map_err(map_sqlx)?;
            tx.commit().await.map_err(map_sqlx)?;
            if scalar(&row)? > 0 {
                removed.push(id);
            }
        }
        if !removed.is_empty() {
            sqlx::query(
                "SELECT publish_event($1, 'cleaned', jsonb_build_object('count', $2::text))",
            )
            .bind(&self.name)
            .bind(removed.len().to_string())
            .execute(pool)
            .await
            .map_err(map_sqlx)?;
        }
        Ok(removed)
    }

    /// Returns a [`BackendFactory`] that builds PostgreSQL backends according
    /// to `options`. Set it as the `backend` option of the queue, worker, queue
    /// events and flow producer options.
    ///
    /// The backends built by the factory share one connection pool, which is
    /// created lazily and closed when the last of them is closed (a pool
    /// supplied in `options` is never closed). Invalid options are reported
    /// when the first backend is created.
    pub fn factory(options: PostgresOptions) -> Arc<dyn BackendFactory> {
        Arc::new(super::PostgresBackendFactory::new(options))
    }

    /// Creates a backend for the queue called `name` with its own connection
    /// pool. Most callers use [`PostgresBackend::factory`] instead and let the
    /// queue build the backend.
    ///
    /// It does not connect: the schema is migrated, or checked, by the first
    /// operation. It must be called within a Tokio runtime.
    pub fn new(
        name: &str,
        options: &PostgresOptions,
        backend_options: &BackendOptions,
    ) -> Result<Self, Error> {
        Self::from_hub(name, Arc::new(Hub::new(options)?), backend_options)
    }

    /// Creates a backend that draws from `hub`.
    pub(crate) fn from_hub(
        name: &str,
        hub: Arc<Hub>,
        backend_options: &BackendOptions,
    ) -> Result<Self, Error> {
        validate_queue_name(name)?;
        let pool = hub.acquire();
        let connect = hub.connect_options(&pool);
        // Only the dedicated connections carry the client name: pooled sessions
        // are shared by every backend of the process.
        let client_name = if backend_options.with_blocking_connection {
            format!("{name}{}", backend_options.client_name_suffix)
        } else {
            String::new()
        };
        let life = Arc::new(Lifetime::new());
        Ok(Self {
            jobs: Listener::new(
                name,
                JOBS_CHANNEL,
                &client_name,
                connect.clone(),
                life.subscribe(),
            ),
            events: Listener::new(
                name,
                EVENTS_CHANNEL,
                &client_name,
                connect.clone(),
                life.subscribe(),
            ),
            name: name.to_string(),
            lease: Arc::new(PoolLease {
                hub: hub.clone(),
                released: AtomicBool::new(false),
                metrics: std::sync::Mutex::new(Vec::new()),
            }),
            hub,
            pool,
            life,
            connect,
            owns_pool_use: true,
            ready: AtomicBool::new(false),
            server_major: AtomicI32::new(0),
            reported_delay: AtomicI64::new(0),
        })
    }

    /// The query pool. A pool built from a URL is closed after the last
    /// backend using it is closed.
    pub fn pool(&self) -> &PgPool {
        &self.pool
    }

    /// The schema the queue lives in.
    pub fn schema(&self) -> &str {
        &self.hub.schema
    }

    /// Opens a transaction that holds the advisory lock of one scheduler.
    ///
    /// The shared SQL functions read the scheduler row, then write it, without
    /// locking: two upserts, two advances or an advance and a removal that run
    /// at once can each pass their checks on the same state. Taking the lock
    /// first, even when the scheduler does not exist yet, makes them run one at
    /// a time. The lock is released when the transaction ends, and the
    /// statements that follow read the state the previous holder committed.
    async fn scheduler_tx(
        &self,
        pool: &PgPool,
        scheduler_id: &str,
    ) -> Result<sqlx::Transaction<'static, sqlx::Postgres>, Error> {
        let mut tx = pool.begin().await.map_err(map_sqlx)?;
        sqlx::query("SELECT pg_advisory_xact_lock(hashtext($1::text))")
            .bind(format!(
                "bullmq:scheduler:{}:{}:{}",
                self.hub.schema, self.name, scheduler_id
            ))
            .execute(&mut *tx)
            .await
            .map_err(map_sqlx)?;
        Ok(tx)
    }

    /// Makes sure the schema is ready, and returns the query pool.
    async fn ready(&self) -> Result<&PgPool, Error> {
        if self.life.is_closed() {
            return Err(Error::ConnectionClosed);
        }
        if !self.ready.load(Ordering::Acquire) {
            self.hub.prepare(&self.pool).await?;
            let major = server_major(&self.pool).await?;
            self.server_major.store(major, Ordering::Release);
            self.ready.store(true, Ordering::Release);
        }
        Ok(&self.pool)
    }

    /// Reads the job `id` of `queue`.
    async fn fetch_job(&self, queue: &str, id: &str) -> Result<Option<JobRecord>, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_JOB_DATA)
            .bind(queue)
            .bind(id)
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)?;
        row.as_ref().map(job_from_row).transpose()
    }

    /// Shapes the rows of a fetch. When no job was fetched it asks
    /// `next_signal` why: the rate limit if the queue is limited, otherwise the
    /// next delayed job.
    async fn fetch_result(
        &self,
        rows: &[PgRow],
        limiter_max: Option<i32>,
        now: i64,
    ) -> Result<FetchResult, Error> {
        if let Some(row) = rows.first() {
            return Ok(FetchResult {
                job: Some(job_from_row(row)?),
                ..FetchResult::default()
            });
        }
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::NEXT_SIGNAL)
            .bind(&self.name)
            .bind(limiter_max)
            .bind(now)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        let ttl = int_at(&row, 0)?;
        let next = int_at(&row, 1)?;
        let mut result = FetchResult::default();
        match (ttl, next) {
            (Some(ttl), _) if ttl > 0 => result.rate_limit_delay = to_u64(ttl),
            (_, Some(next)) if next > 0 => result.next_delayed_at = to_u64(next),
            _ => {}
        }
        Ok(result)
    }

    /// Runs `move_to_<target>`, or `move_to_<target>_fetch` with `fetch_next`.
    async fn move_to_finished(
        &self,
        job_id: &str,
        outcome: Outcome,
        opts: &FinishOptions,
    ) -> Result<FinishResult, Error> {
        let pool = self.ready().await?;
        let (remove_all, keep_age, keep_count) = keep_args(opts.keep_jobs.as_ref());
        let finished_on = now_ms();
        let token = lock_token(&opts.token);
        let kind = outcome.kind();

        let fetch = opts.fetch_next.then(|| {
            FetchArgs::new(
                &opts.token,
                opts.lock_duration,
                opts.worker_name.as_deref(),
                opts.limiter.as_ref(),
            )
        });
        let sql = match (&outcome, fetch.is_some()) {
            (Outcome::Completed(_), false) => cmd::MOVE_TO_COMPLETED,
            (Outcome::Completed(_), true) => cmd::MOVE_TO_COMPLETED_FETCH,
            (Outcome::Failed { .. }, false) => cmd::MOVE_TO_FAILED,
            (Outcome::Failed { .. }, true) => cmd::MOVE_TO_FAILED_FETCH,
        };
        let mut query = sqlx::query(sql).bind(&self.name).bind(job_id).bind(&token);
        query = match &outcome {
            Outcome::Completed(value) => query.bind(value),
            Outcome::Failed { reason, trace } => query.bind(reason).bind(trace),
        };
        query = query
            .bind(finished_on)
            .bind(remove_all)
            .bind(keep_age)
            .bind(keep_count);

        let mut result = FinishResult {
            finished_on: to_u64(finished_on),
            next: None,
        };
        let Some(fetch) = fetch else {
            query
                .execute(pool)
                .await
                .map_err(|e| for_job(map_sqlx(e), job_id, "active"))?;
            self.collect_metrics(kind, finished_on, opts).await;
            return Ok(result);
        };

        // Hold a connection before sampling the clock the new lease is based on.
        let mut conn = pool.acquire().await.map_err(map_sqlx)?;
        let now = now_ms();
        let rows = query
            .bind(fetch.lock_ms)
            .bind(now)
            .bind(fetch.worker_name.as_deref())
            .bind(fetch.limiter_max)
            .bind(fetch.limiter_duration)
            .fetch_all(&mut *conn)
            .await
            .map_err(|e| for_job(map_sqlx(e), job_id, "active"))?;
        drop(conn);
        self.collect_metrics_in_background(kind, finished_on, opts);
        // The job has finished: a failure to read the hints of an empty fetch
        // must not be reported as a failed finish, which the worker would retry
        // and find the job no longer active. Report no hints instead.
        result.next = Some(
            self.fetch_result(&rows, fetch.limiter_max, now)
                .await
                .unwrap_or_default(),
        );
        Ok(result)
    }

    /// Records a finished job in the per-minute metrics. As in the Node.js
    /// backend it is a separate, best-effort statement: the job has already
    /// moved, so a failure here must not be reported as a failed finish.
    async fn collect_metrics(&self, kind: &str, finished_on: i64, opts: &FinishOptions) {
        if let Some(statement) = self.metrics_statement(kind, finished_on, opts) {
            statement.run().await;
        }
    }

    /// Like [`collect_metrics`](Self::collect_metrics), but off the caller's
    /// path. Used when the finishing statement also claimed the next job: that
    /// job's lock is already running, so the worker must not wait on a metrics
    /// query (which can queue behind a busy pool) before it renews the lock.
    fn collect_metrics_in_background(&self, kind: &str, finished_on: i64, opts: &FinishOptions) {
        if let Some(statement) = self.metrics_statement(kind, finished_on, opts) {
            self.lease.spawn_metrics(statement);
        }
    }

    fn metrics_statement(
        &self,
        kind: &str,
        finished_on: i64,
        opts: &FinishOptions,
    ) -> Option<MetricsStatement> {
        let metrics = opts.metrics.as_ref().filter(|m| m.max_data_points > 0)?;
        Some(MetricsStatement {
            pool: self.pool.clone(),
            queue: self.name.clone(),
            kind: kind.to_string(),
            max_data_points: clamp_u64_i32(metrics.max_data_points as u64),
            finished_on,
        })
    }

    /// Runs a command that returns a status code, negative on error.
    async fn code_command(
        &self,
        sql: &'static str,
        job_id: &str,
        expected_state: &str,
        bind: impl FnOnce(
            sqlx::query::Query<'_, sqlx::Postgres, sqlx::postgres::PgArguments>,
        )
            -> sqlx::query::Query<'_, sqlx::Postgres, sqlx::postgres::PgArguments>,
    ) -> Result<i64, Error> {
        let pool = self.ready().await?;
        let row = bind(sqlx::query(sql).bind(&self.name).bind(job_id))
            .fetch_one(pool)
            .await
            .map_err(|e| for_job(map_sqlx(e), job_id, expected_state))?;
        let code = scalar(&row)?;
        if code < 0 {
            return Err(job_code_error(code, job_id, expected_state));
        }
        Ok(code)
    }

    /// The lock token held on a job, `None` when it is not locked or the lock
    /// has expired, as the shared commands treat an expired lease as missing.
    /// `found` is `false` when the job does not exist.
    async fn lock_of(&self, job_id: &str) -> Result<(Option<String>, bool), Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_JOB_DATA)
            .bind(&self.name)
            .bind(job_id)
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)?;
        match row {
            None => Ok((None, false)),
            Some(row) => {
                let live = int_col(&row, "locked_until_ms")?.is_some_and(|until| until > now_ms());
                Ok((lock_token_of(&row)?.filter(|_| live), true))
            }
        }
    }

    /// Runs the queries of `wait_for_job` on one connection.
    async fn probe(&self) -> Result<QueueProbe, Error> {
        let pool = self.ready().await?;
        let mut conn = pool.acquire().await.map_err(map_sqlx)?;
        let claimable: bool = sqlx::query_scalar(cmd::HAS_WAITING_JOB)
            .bind(&self.name)
            .fetch_one(&mut *conn)
            .await
            .map_err(map_sqlx)?;
        let next_delayed: Option<i64> = sqlx::query_scalar(cmd::NEXT_DELAY)
            .bind(&self.name)
            .fetch_one(&mut *conn)
            .await
            .map_err(map_sqlx)?;
        let maxed: bool = sqlx::query_scalar(cmd::IS_MAXED)
            .bind(&self.name)
            .fetch_one(&mut *conn)
            .await
            .map_err(map_sqlx)?;
        let paused: Option<Option<String>> = sqlx::query_scalar(cmd::GET_QUEUE_META_FIELD)
            .bind(&self.name)
            .bind("paused")
            .fetch_optional(&mut *conn)
            .await
            .map_err(map_sqlx)?;
        let paused = paused.flatten().is_some_and(|v| !v.is_empty() && v != "0");
        Ok(QueueProbe {
            claimable,
            held: maxed || paused,
            next_delayed,
        })
    }

    /// The id of the newest event, `0` when there is none.
    async fn max_event_id(&self) -> Result<i64, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::READ_EVENTS_MAX)
            .bind(&self.name)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        scalar(&row)
    }

    /// Reads a page of the events newer than `cursor`.
    async fn fetch_events(&self, cursor: i64) -> Result<Vec<StreamEvent>, Error> {
        let pool = self.ready().await?;
        let rows = sqlx::query(cmd::READ_EVENTS)
            .bind(&self.name)
            .bind(cursor)
            .bind(EVENT_READ_BATCH)
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)?;
        rows.iter()
            .map(|row| {
                let id = int_at(row, 0)?.unwrap_or(0);
                let name: String = row.try_get(1).map_err(map_sqlx)?;
                let data: Option<Value> = row.try_get(2).map_err(map_sqlx)?;
                Ok(stream_event(id, name, data))
            })
            .collect()
    }

    /// Runs `add_flow` on the entries of `payload` in a transaction, which it
    /// rolls back when an id is an error code, and then returns the index of
    /// that entry. `add_flow` returns a code for a job it cannot add (-5 for a
    /// missing parent) and goes on with the others, so the transaction is what
    /// keeps a failed batch from leaving the other jobs committed.
    ///
    /// `descendants` is only for flow insertion: entry `i` may be skipped when
    /// its parent, an earlier entry of the batch, was deduplicated, if
    /// `descendants[i]` says the parent is in its own tree. A root that names
    /// an existing parent, and a bulk add of independent jobs, must reject a
    /// missing parent instead.
    async fn run_add_flow(
        &self,
        payload: Value,
        descendants: Option<&[bool]>,
    ) -> Result<Vec<String>, (Option<usize>, Error)> {
        let pool = self.ready().await.map_err(|e| (None, e))?;
        let mut tx = pool.begin().await.map_err(|e| (None, map_sqlx(e)))?;
        let rows = sqlx::query(cmd::ADD_FLOW)
            .bind(&payload)
            .fetch_all(&mut *tx)
            .await
            .map_err(|e| (None, map_sqlx(e)))?;
        let mut ids: Vec<String> = Vec::with_capacity(rows.len());
        for row in &rows {
            ids.push(
                row.try_get::<String, _>(0)
                    .map_err(|e| (None, map_sqlx(e)))?,
            );
        }
        // A child whose parent is an earlier entry of this batch gets -5 when
        // that parent was not inserted because it was deduplicated: the existing
        // job wins and the descendants are intentionally skipped, as the Redis
        // backend does. Any other code, or -5 for an external parent, is an
        // error.
        let entries = payload.as_array().map(Vec::as_slice).unwrap_or_default();
        let field = |entry: &Value, name: &str| -> Option<String> {
            entry.get(name).and_then(Value::as_str).map(str::to_string)
        };
        // Where each job first appears in the batch. A parent listed after its
        // child is not a deduplicated ancestor: the child's missing parent is
        // an error and the batch is rolled back.
        let mut batch_position: HashMap<(String, String), usize> =
            HashMap::with_capacity(entries.len());
        for (position, e) in entries.iter().enumerate() {
            if let (Some(queue), Some(id)) =
                (field(e, "queue"), field(e, "id").filter(|i| !i.is_empty()))
            {
                batch_position.entry((queue, id)).or_insert(position);
            }
        }
        for (index, id) in ids.iter_mut().enumerate() {
            let Some(code) = negative_code(id) else {
                continue;
            };
            let entry = entries.get(index);
            let internal_parent = entry
                .and_then(|e| Some((field(e, "parentQueue")?, field(e, "parentId")?)))
                .is_some_and(|parent| batch_position.get(&parent).is_some_and(|&p| p < index));
            let in_tree = descendants.is_some_and(|d| d.get(index).copied().unwrap_or(false));
            if in_tree && code == error_code::PARENT_JOB_NOT_EXIST && internal_parent {
                if let Some(own) = entry.and_then(|e| field(e, "id")) {
                    *id = own;
                }
                continue;
            }
            // Dropping the transaction rolls it back.
            return Err((Some(index), Error::from_script_code(code)));
        }
        tx.commit().await.map_err(|e| (None, map_sqlx(e)))?;
        Ok(ids)
    }

    /// Resolves a parent into `(queue, id, key)`.
    fn resolve_parent_parts(parent: &ParentOptions) -> Result<(String, String, String), Error> {
        let queue = bare_queue_name(&parent.queue)
            .map_err(|_| Error::InvalidConfig("parent queue must be provided".to_string()))?;
        let key = format!("{queue}:{}", parent.id);
        Ok((queue, parent.id.clone(), key))
    }

    /// The child key groups of `get_dependencies` with `opts`.
    async fn dependencies_page(
        &self,
        job_id: &str,
        status: &str,
        page: crate::backend::DependencyPage,
    ) -> Result<(Vec<(String, Option<Value>)>, u64), Error> {
        let pool = self.ready().await?;
        let size = if page.count > 0 {
            page.count
        } else {
            DEFAULT_DEPENDENCY_PAGE
        };
        // The cursor is a position among all the children of the parent, not
        // among those in `status`: a child changing status between two pages
        // does not shift the children that follow it, so none is skipped.
        let rows = sqlx::query(
            "SELECT child_key, value, pos FROM (
                 SELECT child_key, value, status,
                        ROW_NUMBER() OVER (ORDER BY child_key) - 1 AS pos
                 FROM job_dependency
                 WHERE parent_queue = $1 AND parent_id = $2
             ) children
             WHERE status = $3::dep_status AND pos >= $4
             ORDER BY pos
             LIMIT $5",
        )
        .bind(&self.name)
        .bind(job_id)
        .bind(status)
        .bind(to_i64(page.cursor))
        .bind(to_i64(size))
        .fetch_all(pool)
        .await
        .map_err(map_sqlx)?;
        let mut out = Vec::with_capacity(rows.len());
        let mut next = 0;
        for row in &rows {
            let key: String = row.try_get(0).map_err(map_sqlx)?;
            let value: Option<Value> = row.try_get(1).map_err(map_sqlx)?;
            let pos: i64 = row.try_get(2).map_err(map_sqlx)?;
            next = to_u64(pos).saturating_add(1);
            out.push((key, value));
        }
        if (out.len() as u64) < size {
            next = 0;
        }
        Ok((out, next))
    }
}

/// How a job finishes.
enum Outcome {
    Completed(Value),
    Failed {
        reason: String,
        trace: Option<Value>,
    },
}

impl Outcome {
    fn kind(&self) -> &'static str {
        match self {
            Outcome::Completed(_) => "completed",
            Outcome::Failed { .. } => "failed",
        }
    }
}

/// The JSON text a stored JSON string holds, or the JSON text of any other
/// value.
fn json_text(value: Option<Value>) -> String {
    match value {
        Some(Value::String(s)) => s,
        Some(other) => other.to_string(),
        None => String::new(),
    }
}

/// The JSON document of a stored value, `null` when NULL.
fn json_doc(value: Option<Value>) -> String {
    value.map_or_else(|| "null".to_string(), |v| v.to_string())
}

#[async_trait]
impl Backend for PostgresBackend {
    fn as_any(&self) -> &dyn Any {
        self
    }

    fn kind(&self) -> &'static str {
        "postgres"
    }

    async fn wait_until_ready(&self) -> Result<(), Error> {
        self.ready().await.map(|_| ())
    }

    async fn close(&self) -> Result<(), Error> {
        self.life.close();
        self.jobs.close().await;
        self.events.close().await;
        if self.owns_pool_use {
            self.lease.drain_metrics().await;
            if let Some(pool) = self.lease.release() {
                close_pool(&pool).await;
            }
        }
        Ok(())
    }

    /// Sets the `application_name` of the dedicated connection used by
    /// [`wait_for_job`](Backend::wait_for_job), opening it when needed, so the
    /// worker is listed by worker discovery. Pooled connections are never
    /// named.
    async fn set_name(&self, name: &str) -> Result<(), Error> {
        if self.life.is_closed() {
            return Err(Error::ConnectionClosed);
        }
        self.jobs.set_name(name).await
    }

    fn is_transient_error(&self, err: &Error) -> bool {
        is_transient(err)
    }

    fn capabilities(&self) -> BackendCapabilities {
        BackendCapabilities {
            can_block_for_1ms: true,
            maximum_block_timeout_ms: MAXIMUM_BLOCK_TIMEOUT_MS,
            // Waiting jobs count as available work even while the limiter
            // holds them back.
            can_wait_through_rate_limit: false,
        }
    }

    fn queue_name(&self) -> &str {
        &self.name
    }

    fn qualified_name(&self) -> String {
        self.name.clone()
    }

    fn resolve_parent(&self, parent: &ParentOptions) -> Result<ResolvedParent, Error> {
        let (queue, id, key) = Self::resolve_parent_parts(parent)?;
        Ok(ResolvedParent {
            parent: ParentKeys {
                queue_key: queue,
                id,
            },
            parent_key: key,
        })
    }

    fn client_name(&self, suffix: &str) -> String {
        format!("{}{suffix}", self.name)
    }

    // ── Adding jobs ──────────────────────────────────────────────────────

    async fn add_job(&self, job: &NewJob) -> Result<String, Error> {
        let entry = prepare_add(&self.name, job, Self::resolve_parent_parts)?;
        let pool = self.ready().await?;
        let id: String = sqlx::query_scalar(cmd::ADD_JOB)
            .bind(&entry.queue)
            .bind(&entry.id)
            .bind(&entry.name)
            .bind(&job.data)
            .bind(&entry.opts)
            .bind(clamp_i32(entry.priority))
            .bind(entry.delay)
            .bind(entry.timestamp)
            .bind(clamp_i32(entry.attempts))
            .bind(entry.parent_queue.as_deref())
            .bind(entry.parent_id.as_deref())
            .bind(entry.parent_key.as_deref())
            .bind(entry.dedup_id.as_deref())
            .bind(entry.scheduler_id.as_deref())
            .bind(entry.lifo)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(id)
    }

    /// Adds every job atomically, so they become visible together, or none of
    /// them: set-based `add_jobs_bulk` when the jobs are independent, the
    /// row-by-row `add_flow` when some have a parent or a deduplication id.
    async fn add_jobs(&self, jobs: &[NewJob]) -> Result<Vec<String>, Error> {
        if jobs.is_empty() {
            return Ok(Vec::new());
        }
        let entries = jobs
            .iter()
            .map(|job| prepare_add(&self.name, job, Self::resolve_parent_parts))
            .collect::<Result<Vec<BatchEntry>, Error>>()?;
        let independent = entries
            .iter()
            .all(|e| e.parent_id.is_none() && e.dedup_id.is_none());
        let payload = serde_json::to_value(&entries)?;

        if !independent {
            return self.run_add_flow(payload, None).await.map_err(|(_, e)| e);
        }
        let pool = self.ready().await?;
        let ids: Vec<String> = sqlx::query_scalar(cmd::ADD_JOBS_BULK)
            .bind(&self.name)
            .bind(&payload)
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)?;
        if let Some(code) = ids.iter().find_map(|id| negative_code(id)) {
            return Err(Error::from_script_code(code));
        }
        Ok(ids)
    }

    // ── Job state transitions ────────────────────────────────────────────

    async fn move_to_active(&self, opts: &MoveToActiveOptions) -> Result<FetchResult, Error> {
        let args = FetchArgs::new(
            &opts.token,
            opts.lock_duration,
            opts.worker_name.as_deref(),
            opts.limiter.as_ref(),
        );
        // Sample the clock after readiness and after a pooled connection is
        // held: connecting, migrating or waiting for a free connection can
        // outlast the lock, which would hand the worker an already-expired lock.
        let pool = self.ready().await?;
        let mut conn = pool.acquire().await.map_err(map_sqlx)?;
        let now = now_ms();
        let rows = sqlx::query(cmd::MOVE_TO_ACTIVE)
            .bind(&self.name)
            .bind(&args.token)
            .bind(args.lock_ms)
            .bind(now)
            .bind(args.worker_name.as_deref())
            .bind(args.limiter_max)
            .bind(args.limiter_duration)
            .fetch_all(&mut *conn)
            .await
            .map_err(map_sqlx)?;
        drop(conn);
        self.fetch_result(&rows, args.limiter_max, now).await
    }

    async fn move_to_completed(
        &self,
        job_id: &str,
        return_value: &str,
        opts: &FinishOptions,
    ) -> Result<FinishResult, Error> {
        let value = if return_value.trim().is_empty() {
            Value::Null
        } else {
            serde_json::from_str(return_value)
                .unwrap_or_else(|_| Value::String(return_value.to_string()))
        };
        self.move_to_finished(job_id, Outcome::Completed(value), opts)
            .await
    }

    async fn move_to_failed(
        &self,
        job_id: &str,
        failure: &FailureInfo,
        opts: &FinishOptions,
    ) -> Result<FinishResult, Error> {
        let outcome = Outcome::Failed {
            reason: failure.reason.clone(),
            trace: stacktrace_arg(&failure.stacktrace),
        };
        self.move_to_finished(job_id, outcome, opts).await
    }

    async fn move_to_delayed(
        &self,
        job_id: &str,
        token: &str,
        delay: u64,
        opts: &MoveToDelayedOptions,
    ) -> Result<Option<FetchResult>, Error> {
        let ms = to_i64(delay);
        let (reason, trace) = failure_args(opts.failure.as_ref());
        let token_arg = lock_token(token);
        let pool = self.ready().await?;
        let process_at = now_ms().saturating_add(ms);
        sqlx::query(cmd::MOVE_TO_DELAYED)
            .bind(&self.name)
            .bind(job_id)
            .bind(&token_arg)
            .bind(process_at)
            .bind(ms)
            .bind(opts.skip_attempt)
            .bind(reason)
            .bind(trace)
            .execute(pool)
            .await
            .map_err(|e| for_job(map_sqlx(e), job_id, "active"))?;
        if !opts.fetch_next {
            return Ok(None);
        }
        let next = self
            .move_to_active(&MoveToActiveOptions {
                token: token.to_string(),
                lock_duration: opts.lock_duration,
                worker_name: opts.worker_name.clone(),
                limiter: opts.limiter.clone(),
            })
            .await;
        // The job is delayed already, so the call succeeded; an empty result
        // tells the worker to fetch again.
        Ok(Some(next.unwrap_or_default()))
    }

    /// The shared command leaves a job locked by another token alone without
    /// saying so; the lock is checked first so that, as on Redis, a missing or
    /// foreign lock is reported.
    async fn move_job_from_active_to_wait(&self, job_id: &str, token: &str) -> Result<u64, Error> {
        let token = lock_token(token);
        if token != "0" {
            let (held, found) = self.lock_of(job_id).await?;
            match (found, held) {
                (false, _) => {
                    return Err(job_code_error(error_code::JOB_NOT_EXIST, job_id, "active"))
                }
                (true, None) => {
                    return Err(job_code_error(
                        error_code::JOB_LOCK_NOT_EXIST,
                        job_id,
                        "active",
                    ))
                }
                (true, Some(held)) if held != token => {
                    return Err(Error::from_script_code(error_code::JOB_LOCK_MISMATCH))
                }
                _ => {}
            }
        }
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::MOVE_ACTIVE_TO_WAIT)
            .bind(&self.name)
            .bind(job_id)
            .bind(&token)
            .bind(now_ms())
            .fetch_one(pool)
            .await
            .map_err(|e| for_job(map_sqlx(e), job_id, "active"))?;
        let pttl = scalar(&row)?;
        if pttl < 0 {
            return Err(job_code_error(pttl, job_id, "active"));
        }
        Ok(to_u64(pttl))
    }

    /// When `child_key` is given, the job is only parked if that child is one of
    /// its pending dependencies, as on Redis.
    ///
    /// When the child is no longer pending, nothing is parked, but, as on
    /// Redis, a missing job (-1) or one with failed children (-9) is still
    /// reported. The child check and the parking share one transaction under
    /// the parent's advisory lock, the one a completing child takes first, so a
    /// child cannot finish in between.
    async fn move_to_waiting_children(
        &self,
        job_id: &str,
        token: &str,
        child_key: Option<&str>,
    ) -> Result<bool, Error> {
        let pool = self.ready().await?;
        let mut tx = pool.begin().await.map_err(map_sqlx)?;
        if let Some(child_key) = child_key.filter(|k| !k.is_empty()) {
            let Some((queue, id)) = child_key.split_once(':') else {
                return Err(Error::InvalidConfig(format!(
                    "invalid child key {child_key:?}: expected {{queue}}:{{id}}"
                )));
            };
            sqlx::query(
                "SELECT pg_advisory_xact_lock(hashtext('bullmq:parent:' || $1::text || ':' || $2::text))",
            )
            .bind(&self.name)
            .bind(job_id)
            .execute(&mut *tx)
            .await
            .map_err(map_sqlx)?;
            let child_pending: bool = sqlx::query_scalar(
                "SELECT EXISTS (SELECT 1 FROM job_dependency WHERE child_queue = $1 \
                 AND child_id = $2 AND parent_queue = $3 AND parent_id = $4 \
                 AND status = 'pending')",
            )
            .bind(queue)
            .bind(id)
            .bind(&self.name)
            .bind(job_id)
            .fetch_one(&mut *tx)
            .await
            .map_err(map_sqlx)?;
            if !child_pending {
                let (exists, failed): (bool, bool) = sqlx::query_as(
                    "SELECT EXISTS (SELECT 1 FROM job WHERE queue = $1 AND id = $2), \
                     EXISTS (SELECT 1 FROM job_dependency WHERE parent_queue = $1 \
                     AND parent_id = $2 AND status = 'failed')",
                )
                .bind(&self.name)
                .bind(job_id)
                .fetch_one(&mut *tx)
                .await
                .map_err(map_sqlx)?;
                if !exists {
                    return Err(job_code_error(error_code::JOB_NOT_EXIST, job_id, "active"));
                }
                if failed {
                    return Err(job_code_error(
                        error_code::JOB_HAS_FAILED_CHILDREN,
                        job_id,
                        "active",
                    ));
                }
                return Ok(false);
            }
        } else {
            // No child named: like Redis, only a parent that has pending
            // children moves; otherwise report `false` before any lock or
            // state check, so a stale token or a non-active job is not an error.
            sqlx::query(
                "SELECT pg_advisory_xact_lock(hashtext('bullmq:parent:' || $1::text || ':' || $2::text))",
            )
            .bind(&self.name)
            .bind(job_id)
            .execute(&mut *tx)
            .await
            .map_err(map_sqlx)?;
            let row: Option<(i32, bool)> = sqlx::query_as(
                "SELECT pending_deps, EXISTS (SELECT 1 FROM job_dependency \
                 WHERE parent_queue = $1 AND parent_id = $2 AND status = 'failed') \
                 FROM job WHERE queue = $1 AND id = $2",
            )
            .bind(&self.name)
            .bind(job_id)
            .fetch_optional(&mut *tx)
            .await
            .map_err(map_sqlx)?;
            let Some((pending, failed)) = row else {
                return Err(job_code_error(error_code::JOB_NOT_EXIST, job_id, "active"));
            };
            if failed {
                return Err(job_code_error(
                    error_code::JOB_HAS_FAILED_CHILDREN,
                    job_id,
                    "active",
                ));
            }
            if pending <= 0 {
                return Ok(false);
            }
        }
        let row = sqlx::query(cmd::MOVE_TO_WAITING_CHILDREN)
            .bind(&self.name)
            .bind(job_id)
            .bind(lock_token(token))
            .fetch_one(&mut *tx)
            .await
            .map_err(|e| for_job(map_sqlx(e), job_id, "active"))?;
        let code = scalar(&row)?;
        if code < 0 {
            return Err(job_code_error(code, job_id, "active"));
        }
        tx.commit().await.map_err(map_sqlx)?;
        Ok(code == 1)
    }

    async fn retry_job(
        &self,
        job_id: &str,
        token: &str,
        lifo: bool,
        failure: Option<&FailureInfo>,
    ) -> Result<(), Error> {
        let (reason, trace) = failure_args(failure);
        let pool = self.ready().await?;
        sqlx::query(cmd::RETRY_JOB)
            .bind(&self.name)
            .bind(job_id)
            .bind(lock_token(token))
            .bind(lifo)
            .bind(reason)
            .bind(trace)
            .execute(pool)
            .await
            .map_err(|e| for_job(map_sqlx(e), job_id, "active"))?;
        Ok(())
    }

    async fn retry_finished_job(
        &self,
        job_id: &str,
        state: JobState,
        lifo: bool,
        opts: &RetryOptions,
    ) -> Result<(), Error> {
        if !matches!(state, JobState::Completed | JobState::Failed) {
            return Err(Error::InvalidConfig(format!(
                "cannot retry a job in state {:?}: only completed or failed jobs",
                state_name(state)
            )));
        }
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::REPROCESS_JOB)
            .bind(&self.name)
            .bind(job_id)
            .bind(state_name(state))
            .bind(lifo)
            .bind(opts.reset_attempts_made)
            .bind(opts.reset_attempts_started)
            .fetch_one(pool)
            .await
            .map_err(|e| for_job(map_sqlx(e), job_id, state_name(state)))?;
        let code = scalar(&row)?;
        if code != 1 {
            return Err(job_code_error(code, job_id, state_name(state)));
        }
        Ok(())
    }

    async fn promote(&self, job_id: &str) -> Result<(), Error> {
        self.code_command(cmd::PROMOTE, job_id, "delayed", |q| q)
            .await
            .map(|_| ())
    }

    /// The shared SQL uses a two-phase mark and sweep, so a job just fetched is
    /// never reclaimed.
    async fn move_stalled_jobs_to_wait(&self, opts: &StalledOptions) -> Result<Vec<String>, Error> {
        let pool = self.ready().await?;
        sqlx::query_scalar(cmd::MOVE_STALLED_JOBS_TO_WAIT)
            .bind(&self.name)
            .bind(clamp_u64_i32(u64::from(opts.max_stalled_count)))
            .bind(now_ms())
            .bind(to_i64(opts.interval))
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)
    }

    // ── Bulk and administrative transitions ──────────────────────────────

    async fn retry_finished_jobs(
        &self,
        state: JobState,
        count: u64,
        timestamp: u64,
    ) -> Result<i64, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::RETRY_JOBS)
            .bind(&self.name)
            .bind(state_name(state))
            .bind(clamp_u64_i32(count))
            .bind(to_i64(timestamp))
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        scalar(&row)
    }

    async fn promote_jobs(&self, count: u64) -> Result<i64, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::PROMOTE_JOBS)
            .bind(&self.name)
            .bind(clamp_u64_i32(count))
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        scalar(&row)
    }

    async fn pause(&self, paused: bool) -> Result<(), Error> {
        let pool = self.ready().await?;
        sqlx::query(cmd::PAUSE)
            .bind(&self.name)
            .bind(paused)
            .execute(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(())
    }

    async fn is_paused(&self) -> Result<bool, Error> {
        let value = self.get_queue_meta_field("paused").await?;
        Ok(value.is_some_and(|v| !v.is_empty() && v != "0"))
    }

    async fn drain(&self, delayed: bool) -> Result<(), Error> {
        let pool = self.ready().await?;
        sqlx::query(cmd::DRAIN)
            .bind(&self.name)
            .bind(delayed)
            .execute(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(())
    }

    async fn clean_jobs(
        &self,
        state: JobState,
        timestamp: u64,
        limit: u64,
    ) -> Result<Vec<String>, Error> {
        let pool = self.ready().await?;
        if state == JobState::Active {
            return self.clean_active(timestamp, limit).await;
        }
        sqlx::query_scalar(cmd::CLEAN)
            .bind(&self.name)
            .bind(state_name(state))
            .bind(to_i64(timestamp))
            .bind(clamp_u64_i32(limit))
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)
    }

    async fn obliterate(&self, force: bool, count: u64) -> Result<i64, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::OBLITERATE)
            .bind(&self.name)
            .bind(clamp_u64_i32(count))
            .bind(force)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        match scalar(&row)? {
            -1 => Err(Error::Script {
                code: -1,
                message: "Cannot obliterate non-paused queue".to_string(),
            }),
            -2 => Err(Error::Script {
                code: -2,
                message: "Cannot obliterate queue with active jobs".to_string(),
            }),
            cursor if cursor < 0 => Ok(0),
            cursor => Ok(cursor),
        }
    }

    // ── Locks ────────────────────────────────────────────────────────────

    async fn extend_lock(&self, job_id: &str, token: &str, duration: u64) -> Result<(), Error> {
        let pool = self.ready().await?;
        // Hold a connection before sampling the clock the new deadline is based on.
        let mut conn = pool.acquire().await.map_err(map_sqlx)?;
        // The shared `extend_lock` function does not check expiry, so a stale
        // worker could revive a lease that already ran out (as stalled-job
        // detection treats as lost). On Redis an expired lock key is gone and
        // cannot be extended, so require a lease that is still live.
        let result = sqlx::query(
            "UPDATE job SET locked_until_ms = $5::bigint + $4::bigint \
             WHERE queue = $1 AND id = $2 AND state = 'active' AND lock_token = $3 \
               AND locked_until_ms > $5::bigint",
        )
        .bind(&self.name)
        .bind(job_id)
        .bind(token)
        .bind(to_i64(duration))
        .bind(now_ms())
        .execute(&mut *conn)
        .await
        .map_err(map_sqlx)?;
        if result.rows_affected() != 1 {
            return Err(Error::JobLockNotExist(job_id.to_string()));
        }
        Ok(())
    }

    async fn extend_locks(&self, locks: &[JobLock], duration: u64) -> Result<Vec<String>, Error> {
        if locks.is_empty() {
            return Ok(Vec::new());
        }
        let ids: Vec<String> = locks.iter().map(|l| l.job_id.clone()).collect();
        let tokens: Vec<String> = locks.iter().map(|l| l.token.clone()).collect();
        let pool = self.ready().await?;
        // Same as `extend_lock`: the shared `extend_locks` command also renews
        // expired leases, so add the expiry condition here. Hold a connection
        // before sampling the clock the new deadline is based on.
        let mut conn = pool.acquire().await.map_err(map_sqlx)?;
        sqlx::query_scalar(EXTEND_LIVE_LOCKS)
            .bind(&self.name)
            .bind(&ids)
            .bind(&tokens)
            .bind(to_i64(duration))
            .bind(now_ms())
            .fetch_all(&mut *conn)
            .await
            .map_err(map_sqlx)
    }

    // ── Job mutations ────────────────────────────────────────────────────

    async fn update_data(&self, job_id: &str, data: &Value) -> Result<(), Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::UPDATE_DATA)
            .bind(&self.name)
            .bind(job_id)
            .bind(data)
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)?;
        if row.is_none() {
            return Err(Error::JobNotFound(job_id.to_string()));
        }
        Ok(())
    }

    async fn update_progress(&self, job_id: &str, progress: &JobProgress) -> Result<(), Error> {
        let value = serde_json::to_value(progress)?;
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::UPDATE_PROGRESS)
            .bind(&self.name)
            .bind(job_id)
            .bind(&value)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        if scalar(&row)? == 0 {
            return Err(Error::JobNotFound(job_id.to_string()));
        }
        Ok(())
    }

    async fn add_log(&self, job_id: &str, row: &str, keep_logs: Option<u32>) -> Result<u64, Error> {
        let pool = self.ready().await?;
        // `ADD_LOG` takes the next ordinal as `MAX(idx) + 1`, so two concurrent
        // logs of one job could pick the same one and lose a row to the primary
        // key. A transaction-scoped advisory lock per job serializes the
        // allocation, and the append and the retention trim run in the same
        // transaction.
        let mut tx = pool.begin().await.map_err(map_sqlx)?;
        sqlx::query("SELECT pg_advisory_xact_lock(hashtext($1))")
            .bind(format!("bullmq:log:{}:{job_id}", self.name))
            .execute(&mut *tx)
            .await
            .map_err(map_sqlx)?;
        let inserted = sqlx::query(cmd::ADD_LOG)
            .bind(&self.name)
            .bind(job_id)
            .bind(row)
            .fetch_one(&mut *tx)
            .await
            .map_err(|e| {
                if is_foreign_key_violation(&e) {
                    Error::JobNotFound(job_id.to_string())
                } else {
                    map_sqlx(e)
                }
            })?;
        let count = scalar(&inserted)? + 1;
        if let Some(keep) = keep_logs.filter(|k| *k > 0) {
            let keep = i64::from(keep);
            if count > keep {
                sqlx::query(cmd::TRIM_LOGS)
                    .bind(&self.name)
                    .bind(job_id)
                    .bind(count - keep)
                    .execute(&mut *tx)
                    .await
                    .map_err(map_sqlx)?;
            }
        }
        let retained = sqlx::query(cmd::GET_JOB_LOGS_COUNT)
            .bind(&self.name)
            .bind(job_id)
            .fetch_one(&mut *tx)
            .await
            .map_err(map_sqlx)?;
        let retained = to_u64(scalar(&retained)?);
        tx.commit().await.map_err(map_sqlx)?;
        Ok(retained)
    }

    async fn clear_logs(&self, job_id: &str, keep_logs: Option<u32>) -> Result<(), Error> {
        let pool = self.ready().await?;
        sqlx::query(cmd::CLEAR_LOGS)
            .bind(&self.name)
            .bind(job_id)
            .bind(keep_logs.map(i64::from))
            .execute(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(())
    }

    /// The log rows in `[start, end]`, with the semantics of Redis `LRANGE`,
    /// together with the total number of rows.
    async fn get_job_logs(
        &self,
        job_id: &str,
        start: i64,
        end: i64,
    ) -> Result<(Vec<String>, u64), Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_JOB_LOGS_COUNT)
            .bind(&self.name)
            .bind(job_id)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        let count = scalar(&row)?;
        let from = if start < 0 {
            count.saturating_add(start).max(0)
        } else {
            start
        };
        let to = if end < 0 {
            count.saturating_add(end)
        } else {
            end
        };
        let limit = to.saturating_sub(from).saturating_add(1);
        if limit <= 0 {
            return Ok((Vec::new(), to_u64(count)));
        }
        let rows: Vec<String> = sqlx::query_scalar(cmd::GET_JOB_LOGS_ASC)
            .bind(&self.name)
            .bind(job_id)
            .bind(from)
            .bind(limit)
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)?;
        Ok((rows, to_u64(count)))
    }

    async fn change_delay(&self, job_id: &str, delay: u64) -> Result<(), Error> {
        let delay = to_i64(delay);
        self.code_command(cmd::CHANGE_DELAY, job_id, "delayed", move |q| {
            q.bind(delay).bind(now_ms())
        })
        .await
        .map(|_| ())
    }

    async fn change_priority(&self, job_id: &str, priority: u32, lifo: bool) -> Result<(), Error> {
        let priority = clamp_u64_i32(u64::from(priority));
        self.code_command(cmd::CHANGE_PRIORITY, job_id, "waiting", move |q| {
            q.bind(priority).bind(lifo)
        })
        .await
        .map(|_| ())
    }

    async fn remove(&self, job_id: &str, remove_children: bool) -> Result<bool, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::REMOVE)
            .bind(&self.name)
            .bind(job_id)
            .bind(remove_children)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        if scalar(&row)? > 0 {
            return Ok(true);
        }
        // The command also reports 0 for a job that does not exist, which, as
        // on Redis, counts as removed.
        Ok(self.get_state(job_id).await? == JobState::Unknown)
    }

    // ── Queue and job queries ────────────────────────────────────────────

    /// Prioritized is not a stored state on PostgreSQL: it is a waiting job
    /// with a priority.
    async fn get_state(&self, job_id: &str) -> Result<JobState, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_STATE)
            .bind(&self.name)
            .bind(job_id)
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)?;
        let Some(row) = row else {
            return Ok(JobState::Unknown);
        };
        // `state` is an enum, whose binary format is its label.
        let state: String = row.try_get_unchecked(0).map_err(map_sqlx)?;
        let priority = int_at(&row, 1)?.unwrap_or(0);
        let state = JobState::from_redis_str(&state);
        if state == JobState::Waiting && priority > 0 {
            return Ok(JobState::Prioritized);
        }
        Ok(state)
    }

    async fn get_job(&self, job_id: &str) -> Result<Option<JobRecord>, Error> {
        self.fetch_job(&self.name.clone(), job_id).await
    }

    /// The jobs are read after their ids; a job removed after its id was read is
    /// skipped.
    async fn get_jobs(
        &self,
        types: &[String],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<JobRecord>, Error> {
        let ids = self.get_ranges(types, start, end, asc).await?;
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        // One query per page rather than one per job; the rows are put back in
        // the order of `ids`, and a job removed in between is skipped.
        let pool = self.ready().await?;
        let mut by_id: HashMap<String, JobRecord> = HashMap::with_capacity(ids.len());
        for chunk in ids.chunks(GET_JOBS_BATCH) {
            let rows = sqlx::query("SELECT * FROM job WHERE queue = $1 AND id = ANY($2)")
                .bind(&self.name)
                .bind(chunk)
                .fetch_all(pool)
                .await
                .map_err(map_sqlx)?;
            for row in &rows {
                let record = job_from_row(row)?;
                by_id.insert(record.id.clone(), record);
            }
        }
        Ok(ids.iter().filter_map(|id| by_id.remove(id)).collect())
    }

    /// As with Redis, a paused queue keeps counting its jobs as waiting, and
    /// the `paused` type counts none.
    async fn get_counts(&self, types: &[String]) -> Result<Vec<u64>, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_COUNTS)
            .bind(&self.name)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        let mut counts = Vec::with_capacity(types.len());
        for ty in types {
            let column = match ty.as_str() {
                "wait" | "waiting" => "waiting",
                "active" => "active",
                "completed" => "completed",
                "failed" => "failed",
                "delayed" => "delayed",
                "prioritized" => "prioritized",
                "waiting-children" => "waiting-children",
                _ => {
                    counts.push(0);
                    continue;
                }
            };
            counts.push(to_u64(int_col(&row, column)?.unwrap_or(0)));
        }
        Ok(counts)
    }

    async fn get_ranges(
        &self,
        types: &[String],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<String>, Error> {
        let pool = self.ready().await?;
        // The SQL slices `[start, end]` and reads every negative `end` as
        // "to the last one" and clamps a negative `start` to zero. To keep the
        // Redis meaning (`-n` counts back from the last job) the bounds are
        // resolved against the size of each type first, before a connection is
        // held, so a pool of one connection cannot deadlock.
        // `prioritized` and `waiting-children` cannot be sliced descending by
        // the SQL: it flips only the last sort key of `prioritized`
        // (`priority, seq`) and always sorts `waiting-children` ascending. A
        // descending request for them is turned into the mirrored ascending
        // slice and its page is reversed.
        let mut ranges: Vec<(&String, i64, i64, bool)> = Vec::with_capacity(types.len());
        for ty in types {
            let mirrored = !asc && matches!(ty.as_str(), "prioritized" | "waiting-children");
            if !mirrored && start >= 0 && end >= -1 {
                // Handled by the SQL as is (`-1` is the last job).
                ranges.push((ty, start, end, false));
                continue;
            }
            let len = i64::try_from(self.get_counts(std::slice::from_ref(ty)).await?[0])
                .unwrap_or(i64::MAX);
            let from = if start < 0 {
                (len + start).max(0)
            } else {
                start
            };
            let to = if end < 0 { len + end } else { end.min(len - 1) };
            if len > 0 && from <= to {
                if mirrored {
                    ranges.push((ty, len - 1 - to, len - 1 - from, true));
                } else {
                    ranges.push((ty, from, to, false));
                }
            }
        }
        let mut conn = pool.acquire().await.map_err(map_sqlx)?;
        let mut ids: Vec<String> = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for (ty, start, end, mirrored) in ranges {
            let mut page: Vec<String> = sqlx::query_scalar(cmd::GET_RANGE)
                .bind(&self.name)
                .bind(ty)
                .bind(clamp_i32(start))
                .bind(clamp_i32(end))
                .bind(asc || mirrored)
                .fetch_all(&mut *conn)
                .await
                .map_err(map_sqlx)?;
            if mirrored {
                page.reverse();
            }
            // As with the Redis lists, the list-like states come newest first
            // and are reversed for ascending order.
            if asc && matches!(ty.as_str(), "wait" | "waiting" | "paused" | "active") {
                page.reverse();
            }
            for id in page {
                if seen.insert(id.clone()) {
                    ids.push(id);
                }
            }
        }
        Ok(ids)
    }

    async fn is_maxed(&self) -> Result<bool, Error> {
        let pool = self.ready().await?;
        sqlx::query_scalar(cmd::IS_MAXED)
            .bind(&self.name)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)
    }

    async fn get_rate_limit_ttl(&self, max_jobs: u64) -> Result<i64, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_RATE_LIMIT_TTL)
            .bind(&self.name)
            .bind(clamp_u64_i32(max_jobs))
            .bind(now_ms())
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        scalar(&row)
    }

    async fn set_rate_limit(&self, ttl: u64) -> Result<(), Error> {
        if ttl < 1 {
            return Err(Error::InvalidConfig(
                "rate limit ttl must be at least 1ms".to_string(),
            ));
        }
        let pool = self.ready().await?;
        sqlx::query(cmd::SET_RATE_LIMIT)
            .bind(&self.name)
            .bind(to_i64(ttl))
            .bind(now_ms())
            .execute(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(())
    }

    async fn remove_rate_limit(&self) -> Result<bool, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::REMOVE_RATE_LIMIT)
            .bind(&self.name)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(scalar(&row)? > 0)
    }

    async fn get_metrics(&self, state: JobState, start: i64, end: i64) -> Result<Metrics, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_METRICS)
            .bind(&self.name)
            .bind(state_name(state))
            .bind(clamp_i32(start))
            .bind(clamp_i32(end))
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)?;
        let Some(row) = row else {
            return Ok(Metrics::default());
        };
        let data: Vec<i64> = row.try_get("data").map_err(map_sqlx)?;
        Ok(Metrics {
            meta: MetricsMeta {
                count: to_u64(int_col(&row, "total")?.unwrap_or(0)),
                prev_ts: to_u64(int_col(&row, "prev_ts")?.unwrap_or(0)),
                prev_count: to_u64(int_col(&row, "prev_count")?.unwrap_or(0)),
            },
            data: data.into_iter().map(to_u64).collect(),
            count: to_u64(int_col(&row, "num_points")?.unwrap_or(0)),
        })
    }

    /// Reports the named sessions of the database as `name=<name>` lines, the
    /// shape of Redis `CLIENT LIST` that worker discovery parses. Only the
    /// dedicated connections of workers and queue events listeners are named.
    /// The names of this queue's connections are reported as their clients set
    /// them, with PostgreSQL's escaping of non-ASCII bytes undone.
    async fn get_client_list(&self) -> Result<Vec<String>, Error> {
        let pool = self.ready().await?;
        let names: Vec<String> = sqlx::query_scalar(cmd::GET_CLIENT_LIST)
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)?;
        let major = self.server_major.load(Ordering::Acquire);
        let lines: Vec<String> = names
            .iter()
            .map(|n| {
                let name = client_name_as_set(&self.name, major, n);
                format!("name={}", name.replace(' ', &SPACE_IN_NAME.to_string()))
            })
            .collect();
        Ok(vec![lines.join("\n")])
    }

    async fn get_counts_per_priority(&self, priorities: &[u32]) -> Result<Vec<u64>, Error> {
        if priorities.is_empty() {
            return Ok(Vec::new());
        }
        let wanted: Vec<i64> = priorities.iter().map(|p| i64::from(*p)).collect();
        let pool = self.ready().await?;
        let counts: Vec<i64> = sqlx::query_scalar(cmd::GET_COUNTS_PER_PRIORITY)
            .bind(&self.name)
            .bind(&wanted)
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(counts.into_iter().map(to_u64).collect())
    }

    async fn get_delayed_count(&self, before: u64) -> Result<u64, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_DELAYED_COUNT)
            .bind(&self.name)
            .bind(to_i64(before))
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(to_u64(scalar(&row)?))
    }

    // ── Queue metadata ───────────────────────────────────────────────────

    async fn set_queue_meta(&self, values: &[(String, String)]) -> Result<(), Error> {
        if values.is_empty() {
            return Ok(());
        }
        let fields: Vec<String> = values.iter().map(|(f, _)| f.clone()).collect();
        let vals: Vec<String> = values.iter().map(|(_, v)| v.clone()).collect();
        let pool = self.ready().await?;
        sqlx::query(cmd::SET_QUEUE_META)
            .bind(&self.name)
            .bind(&fields)
            .bind(&vals)
            .execute(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(())
    }

    async fn get_queue_meta_field(&self, field: &str) -> Result<Option<String>, Error> {
        let pool = self.ready().await?;
        let value: Option<Option<String>> = sqlx::query_scalar(cmd::GET_QUEUE_META_FIELD)
            .bind(&self.name)
            .bind(field)
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(value.flatten())
    }

    /// A NULL value reads as an empty string.
    async fn get_queue_meta(&self) -> Result<HashMap<String, String>, Error> {
        let pool = self.ready().await?;
        let rows = sqlx::query(cmd::GET_QUEUE_META)
            .bind(&self.name)
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)?;
        let mut meta = HashMap::with_capacity(rows.len());
        for row in &rows {
            let field: String = row.try_get(0).map_err(map_sqlx)?;
            let value: Option<String> = row.try_get(1).map_err(map_sqlx)?;
            meta.insert(field, value.unwrap_or_default());
        }
        Ok(meta)
    }

    async fn remove_queue_meta_fields(&self, fields: &[&str]) -> Result<(), Error> {
        if fields.is_empty() {
            return Ok(());
        }
        let fields: Vec<String> = fields.iter().map(|f| (*f).to_string()).collect();
        let pool = self.ready().await?;
        sqlx::query(cmd::REMOVE_QUEUE_META_FIELDS)
            .bind(&self.name)
            .bind(&fields)
            .execute(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(())
    }

    // ── Events and the worker blocking primitive ─────────────────────────

    async fn last_event_id(&self) -> Result<String, Error> {
        match self.max_event_id().await? {
            0 => Ok("0-0".to_string()),
            id => Ok(id.to_string()),
        }
    }

    /// The wait listens for notifications on the events channel with the
    /// dedicated events connection. As with Redis `XREAD`, a zero `block` waits
    /// until an event arrives.
    async fn read_events(&self, last_id: &str, block: u64) -> Result<Vec<StreamEvent>, Error> {
        if self.life.is_closed() {
            return Err(Error::ConnectionClosed);
        }
        let cursor = match event_cursor(last_id)? {
            Some(cursor) => cursor,
            None => self.max_event_id().await?,
        };
        self.events.ensure().await?;
        let deadline = (block > 0).then(|| Instant::now() + Duration::from_millis(block));
        let mut closed = self.life.subscribe();
        loop {
            // Taken before the read, so a notification sent after it is not
            // missed.
            let mut signalled = self.events.signalled();
            let events = match self.fetch_events(cursor).await {
                Ok(events) => events,
                Err(Error::ConnectionClosed) if self.life.is_closed() => return Ok(Vec::new()),
                Err(e) => return Err(e),
            };
            if !events.is_empty() {
                return Ok(events);
            }
            let remaining = match deadline {
                Some(deadline) => {
                    let remaining = deadline.saturating_duration_since(Instant::now());
                    if remaining.is_zero() {
                        return Ok(Vec::new());
                    }
                    remaining
                }
                None => Duration::from_secs(3600),
            };
            // `publish_event` coalesces its notifications, so read again at
            // least every poll interval; the deadline is checked on each pass.
            let remaining = remaining.min(EVENT_POLL_INTERVAL);
            tokio::select! {
                _ = tokio::time::sleep(remaining) => {}
                _ = signalled.changed() => {}
                _ = closed.wait_for(|c| *c) => return Ok(Vec::new()),
            }
        }
    }

    /// The shared SQL has no command to trim the event stream on demand
    /// (`publish_event` trims to `opts.maxLenEvents` as it adds events), so this
    /// deletes all but the newest `max_length` events of the queue and returns
    /// how many it removed.
    async fn trim_events(&self, max_length: u64) -> Result<u64, Error> {
        let pool = self.ready().await?;
        let keep = i64::try_from(max_length).unwrap_or(i64::MAX);
        let result = sqlx::query(
            "DELETE FROM event WHERE queue = $1 AND id <= COALESCE(( \
                 SELECT id FROM event WHERE queue = $1 \
                 ORDER BY id DESC OFFSET $2 LIMIT 1), 0)",
        )
        .bind(&self.name)
        .bind(keep)
        .execute(pool)
        .await
        .map_err(map_sqlx)?;
        Ok(result.rows_affected())
    }

    /// `publish_event` trims the events of the queue to its `opts.maxLenEvents`
    /// rather than to `max_events`, as in Node's PostgreSQL backend.
    async fn publish_event(
        &self,
        event: &str,
        fields: &HashMap<String, String>,
        _max_events: u64,
    ) -> Result<String, Error> {
        let data: serde_json::Map<String, Value> = fields
            .iter()
            .map(|(k, v)| (k.clone(), Value::String(v.clone())))
            .collect();
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::PUBLISH_EVENT)
            .bind(&self.name)
            .bind(event)
            .bind(Value::Object(data))
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(scalar(&row)?.to_string())
    }

    /// Blocks until a job may be claimed, a delayed job comes due, or `timeout`
    /// elapses.
    ///
    /// It subscribes to the jobs channel on the dedicated connection, then
    /// checks the queue: it returns at once when a job can be claimed, or with
    /// the due time of a delayed job it has not reported yet, as the delayed
    /// marker of Redis, which a blocked worker pops once, does. Otherwise it
    /// blocks until the next delayed job is due or a notification for this
    /// queue arrives, and then checks again, so a notification for work that
    /// cannot be claimed does not end the wait. Nothing is reported while the
    /// queue is paused or at its global concurrency limit. Closing the backend
    /// ends the wait at once.
    async fn wait_for_job(&self, timeout: u64) -> Result<WaitResult, Error> {
        if self.life.is_closed() {
            return Err(Error::ConnectionClosed);
        }
        let deadline = Instant::now() + Duration::from_millis(timeout.max(1));
        self.ready().await?;
        self.jobs.ensure().await?;
        let mut closed = self.life.subscribe();
        loop {
            // Taken before the check, so a notification sent after it is not
            // missed.
            let mut signalled = self.jobs.signalled();
            let probe = match self.probe().await {
                Ok(probe) => probe,
                // Closing ends the wait without an error.
                Err(Error::ConnectionClosed) if self.life.is_closed() => {
                    return Ok(WaitResult::default())
                }
                Err(e) => return Err(e),
            };
            if probe.claimable {
                return Ok(WaitResult {
                    woken: true,
                    next_delayed_at: 0,
                });
            }
            let mut wait = deadline.saturating_duration_since(Instant::now());
            let mut due_first = false;
            if let Some(next) = probe.next_delayed.filter(|_| !probe.held) {
                let due_in = next.saturating_sub(now_ms());
                if due_in <= 0 {
                    return Ok(WaitResult {
                        woken: true,
                        next_delayed_at: 0,
                    });
                }
                if self.reported_delay.swap(next, Ordering::AcqRel) != next {
                    return Ok(WaitResult {
                        woken: true,
                        next_delayed_at: to_u64(next),
                    });
                }
                let due_in = Duration::from_millis(to_u64(due_in));
                if due_in < wait {
                    wait = due_in;
                    due_first = true;
                }
            }
            if wait.is_zero() {
                return Ok(WaitResult::default());
            }
            // Finishing a job without fetching the next one notifies the
            // events channel only, so a queue held at its global concurrency
            // limit is checked again every poll interval.
            let polled = probe.held && wait > EVENT_POLL_INTERVAL;
            if polled {
                wait = EVENT_POLL_INTERVAL;
                due_first = false;
            }
            tokio::select! {
                _ = tokio::time::sleep(wait) => {
                    if polled {
                        continue;
                    }
                    return Ok(WaitResult { woken: due_first, next_delayed_at: 0 });
                }
                _ = signalled.changed() => {}
                _ = closed.wait_for(|c| *c) => return Ok(WaitResult::default()),
            }
        }
    }

    // ── Flows ────────────────────────────────────────────────────────────

    /// Returns a backend for another queue of the same schema that shares this
    /// backend's query pool. Closing it ends its own waits and `LISTEN`
    /// connections and leaves this backend and the pool alone; it also stops
    /// working once this backend is closed.
    fn for_queue(&self, name: &str) -> Result<SharedBackend, Error> {
        let queue = bare_queue_name(name)?;
        validate_queue_name(&queue)?;
        let life = self.life.child();
        Ok(Arc::new(PostgresBackend {
            jobs: Listener::new(
                &queue,
                JOBS_CHANNEL,
                "",
                self.connect.clone(),
                life.subscribe(),
            ),
            events: Listener::new(
                &queue,
                EVENTS_CHANNEL,
                "",
                self.connect.clone(),
                life.subscribe(),
            ),
            name: queue,
            hub: self.hub.clone(),
            pool: self.pool.clone(),
            life,
            connect: self.connect.clone(),
            owns_pool_use: false,
            lease: self.lease.clone(),
            ready: AtomicBool::new(self.ready.load(Ordering::Acquire)),
            server_major: AtomicI32::new(self.server_major.load(Ordering::Acquire)),
            reported_delay: AtomicI64::new(0),
        }))
    }

    /// Adds the entries with the shared `add_flow` command: a single statement
    /// that inserts the whole tree and releases, at the end, every parent left
    /// without pending children. It adds the whole tree or, when a job cannot
    /// be added, none of it.
    async fn add_flow(&self, entries: &[FlowEntry]) -> Result<Vec<String>, Error> {
        if entries.is_empty() {
            return Ok(Vec::new());
        }
        let mut batch = Vec::with_capacity(entries.len());
        for entry in entries {
            let queue = bare_queue_name(&entry.queue_name)?;
            let mut item = prepare_add(&queue, &entry.job, Self::resolve_parent_parts)?;
            item.id = entry.job_id.clone();
            item.add_to_waiting_children = entry.waiting_children;
            batch.push(item);
        }
        let payload = serde_json::to_value(&batch)?;
        let descendants: Vec<bool> = entries.iter().map(|e| e.parent_in_flow).collect();
        match self.run_add_flow(payload, Some(&descendants)).await {
            Ok(ids) if ids.len() == entries.len() => Ok(ids),
            Ok(ids) => Err(backend_error(format!(
                "add_flow returned {} ids for {} jobs",
                ids.len(),
                entries.len()
            ))),
            Err((Some(index), Error::Script { code, message })) if index < entries.len() => {
                Err(Error::Script {
                    code,
                    message: format!(
                        "flow job {} of queue {} was not added: {message}",
                        entries[index].job_id, entries[index].queue_name
                    ),
                })
            }
            Err((_, e)) => Err(e),
        }
    }

    /// Cursors are positions among the children of the parent.
    async fn get_dependencies(
        &self,
        job_id: &str,
        opts: Option<&DependenciesOptions>,
    ) -> Result<Dependencies, Error> {
        let pool = self.ready().await?;
        // Only `None` reads every group in full; options that request no group
        // return an empty `Dependencies`, as the Redis backend does.
        let Some(opts) = opts else {
            let rows = sqlx::query(cmd::GET_DEPENDENCIES)
                .bind(&self.name)
                .bind(job_id)
                .fetch_all(pool)
                .await
                .map_err(map_sqlx)?;
            let mut deps = Dependencies {
                processed: Some(HashMap::new()),
                unprocessed: Some(Vec::new()),
                ignored: Some(HashMap::new()),
                failed: Some(Vec::new()),
                ..Dependencies::default()
            };
            for row in &rows {
                let status: String = row.try_get(0).map_err(map_sqlx)?;
                let key: String = row.try_get(1).map_err(map_sqlx)?;
                let value: Option<Value> = row.try_get(2).map_err(map_sqlx)?;
                add_dependency(&mut deps, &status, key, value);
            }
            return Ok(deps);
        };

        let mut deps = Dependencies::default();
        if let Some(page) = opts.processed {
            let (rows, next) = self.dependencies_page(job_id, "processed", page).await?;
            deps.processed = Some(
                rows.into_iter()
                    .map(|(key, value)| (key, json_doc(value)))
                    .collect(),
            );
            deps.next_processed_cursor = next;
        }
        if let Some(page) = opts.unprocessed {
            let (rows, next) = self.dependencies_page(job_id, "pending", page).await?;
            deps.unprocessed = Some(rows.into_iter().map(|(key, _)| key).collect());
            deps.next_unprocessed_cursor = next;
        }
        if let Some(page) = opts.ignored {
            let (rows, next) = self.dependencies_page(job_id, "ignored", page).await?;
            deps.ignored = Some(
                rows.into_iter()
                    .map(|(key, value)| (key, json_text(value)))
                    .collect(),
            );
            deps.next_ignored_cursor = next;
        }
        if let Some(page) = opts.failed {
            let (rows, next) = self.dependencies_page(job_id, "failed", page).await?;
            deps.failed = Some(rows.into_iter().map(|(key, _)| key).collect());
            deps.next_failed_cursor = next;
        }
        Ok(deps)
    }

    async fn get_dependency_counts(&self, job_id: &str) -> Result<DependenciesCount, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_DEPENDENCY_COUNTS)
            .bind(&self.name)
            .bind(job_id)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(DependenciesCount {
            processed: to_u64(int_col(&row, "processed")?.unwrap_or(0)),
            unprocessed: to_u64(int_col(&row, "unprocessed")?.unwrap_or(0)),
            ignored: to_u64(int_col(&row, "ignored")?.unwrap_or(0)),
            failed: to_u64(int_col(&row, "failed")?.unwrap_or(0)),
        })
    }

    async fn get_processed_children_values(
        &self,
        job_id: &str,
    ) -> Result<HashMap<String, String>, Error> {
        let pool = self.ready().await?;
        let rows = sqlx::query(cmd::GET_PROCESSED_CHILDREN_VALUES)
            .bind(&self.name)
            .bind(job_id)
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)?;
        let mut out = HashMap::with_capacity(rows.len());
        for row in &rows {
            let key: String = row.try_get(0).map_err(map_sqlx)?;
            let value: Option<String> = row.try_get(1).map_err(map_sqlx)?;
            out.insert(key, value.unwrap_or_else(|| "null".to_string()));
        }
        Ok(out)
    }

    async fn get_ignored_children_failures(
        &self,
        job_id: &str,
    ) -> Result<HashMap<String, String>, Error> {
        let pool = self.ready().await?;
        let rows = sqlx::query(cmd::GET_IGNORED_CHILDREN_FAILURES)
            .bind(&self.name)
            .bind(job_id)
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)?;
        let mut out = HashMap::with_capacity(rows.len());
        for row in &rows {
            let key: String = row.try_get(0).map_err(map_sqlx)?;
            let reason: Option<String> = row.try_get(1).map_err(map_sqlx)?;
            out.insert(key, reason.unwrap_or_default());
        }
        Ok(out)
    }

    async fn remove_child_dependency(&self, job_id: &str, parent_key: &str) -> Result<bool, Error> {
        let pool = self.ready().await?;
        let map = |e| for_job(map_sqlx(e), job_id, "waiting-children");
        // The shared SQL function detaches whichever parent the child stores
        // and ignores `parent_key`. Take the advisory locks in the order
        // `move_to_failed` does (the child's own lock, then its parent's),
        // then lock the child row and compare the stored key, all in one
        // transaction. A different parent's key reports "no relationship" (as
        // Redis does) and nothing is detached.
        let mut tx = pool.begin().await.map_err(map)?;
        sqlx::query(
            "SELECT pg_advisory_xact_lock(hashtext('bullmq:parent:' || $1::text || ':' || $2::text))",
        )
        .bind(&self.name)
        .bind(job_id)
        .execute(&mut *tx)
        .await
        .map_err(map)?;
        let mut stored: Option<Option<String>> = None;
        for _ in 0..3 {
            let coords: Option<(Option<String>, Option<String>)> = sqlx::query_as(
                "SELECT parent_queue, parent_id FROM job WHERE queue = $1 AND id = $2",
            )
            .bind(&self.name)
            .bind(job_id)
            .fetch_optional(&mut *tx)
            .await
            .map_err(map)?;
            if let Some((Some(pq), Some(pid))) = &coords {
                sqlx::query(
                    "SELECT pg_advisory_xact_lock(hashtext('bullmq:parent:' || $1::text || ':' || $2::text))",
                )
                .bind(pq)
                .bind(pid)
                .execute(&mut *tx)
                .await
                .map_err(map)?;
            }
            let locked: Option<(Option<String>, Option<String>, Option<String>)> = sqlx::query_as(
                "SELECT parent_queue, parent_id, parent_key FROM job \
                 WHERE queue = $1 AND id = $2 FOR UPDATE",
            )
            .bind(&self.name)
            .bind(job_id)
            .fetch_optional(&mut *tx)
            .await
            .map_err(map)?;
            // Revalidate: the parent may have changed between the two reads.
            let same = match (&coords, &locked) {
                (Some((pq, pid)), Some((lq, lid, _))) => pq == lq && pid == lid,
                (None, None) => true,
                _ => false,
            };
            if same {
                stored = locked.map(|(_, _, key)| key);
                break;
            }
        }
        // A missing job falls through so the function raises its usual error.
        if matches!(&stored, Some(Some(key)) if key != parent_key) {
            return Ok(false);
        }
        // The shared SQL function does not look at the dependency's status. A
        // child that already resolved its dependency (completed or failed) has
        // nothing to remove, and removing it would release the parent early.
        let status: Option<String> = sqlx::query_scalar(
            "SELECT d.status::text FROM job j \
             JOIN job_dependency d ON d.parent_queue = j.parent_queue \
              AND d.parent_id = j.parent_id AND d.child_key = $1 || ':' || $2 \
             WHERE j.queue = $1 AND j.id = $2 FOR UPDATE OF d",
        )
        .bind(&self.name)
        .bind(job_id)
        .fetch_optional(&mut *tx)
        .await
        .map_err(map)?;
        if matches!(&status, Some(status) if status != "pending") {
            return Ok(false);
        }
        let row = sqlx::query(cmd::REMOVE_CHILD_DEPENDENCY)
            .bind(&self.name)
            .bind(job_id)
            .bind(parent_key)
            .bind(now_ms())
            .fetch_one(&mut *tx)
            .await
            .map_err(map)?;
        let removed = scalar(&row)? == 0;
        tx.commit().await.map_err(map)?;
        Ok(removed)
    }

    async fn remove_unprocessed_children(&self, job_id: &str) -> Result<(), Error> {
        let pool = self.ready().await?;
        sqlx::query(cmd::REMOVE_UNPROCESSED_CHILDREN)
            .bind(&self.name)
            .bind(job_id)
            .execute(pool)
            .await
            .map_err(|e| for_job(map_sqlx(e), job_id, "waiting-children"))?;
        Ok(())
    }

    // ── Job schedulers ───────────────────────────────────────────────────

    async fn add_job_scheduler(&self, s: &NewJobScheduler) -> Result<(String, u64), Error> {
        let opts = scheduler_opts(s);
        let template_opts = encode_opts(&s.template_opts.clone().unwrap_or_default())?;
        let job_opts = encode_opts(&s.job_opts)?;
        let data = template_data(s.template_data.as_ref());
        let next = if s.every.unwrap_or(0) == 0 {
            Some(to_i64(s.next_millis))
        } else {
            None
        };
        let pool = self.ready().await?;
        let mut tx = self.scheduler_tx(pool, &s.id).await?;
        let row = sqlx::query(cmd::ADD_JOB_SCHEDULER)
            .bind(&self.name)
            .bind(&s.id)
            .bind(next)
            .bind(&data)
            .bind(&template_opts)
            .bind(&opts)
            .bind(&job_opts)
            .bind(now_ms())
            .bind(s.producer_id.as_deref().filter(|p| !p.is_empty()))
            .fetch_one(&mut *tx)
            .await
            .map_err(map_sqlx)?;
        tx.commit().await.map_err(map_sqlx)?;
        let job_id: String = row.try_get(0).map_err(map_sqlx)?;
        let delay = int_at(&row, 1)?.unwrap_or(0);
        Ok((job_id, to_u64(delay)))
    }

    async fn update_job_scheduler_next_millis(
        &self,
        scheduler_id: &str,
        next_millis: u64,
        template_data_value: Option<&Value>,
        job_opts: &JobOptions,
        producer_id: &str,
    ) -> Result<Option<String>, Error> {
        let mut encoded = encode_opts(job_opts)?;
        // The options are those of the iteration that just ran. Its creation
        // timestamp must not be inherited: the SQL stamps the new iteration
        // with the current time when none is given.
        if let Some(map) = encoded.as_object_mut() {
            map.remove("timestamp");
        }
        let data = template_data(template_data_value);
        let pool = self.ready().await?;
        let mut tx = self.scheduler_tx(pool, scheduler_id).await?;
        let id: Option<String> = sqlx::query_scalar(cmd::UPDATE_JOB_SCHEDULER)
            .bind(&self.name)
            .bind(scheduler_id)
            .bind((next_millis != 0).then(|| to_i64(next_millis)))
            .bind(&data)
            .bind(&encoded)
            .bind(now_ms())
            .bind((!producer_id.is_empty()).then_some(producer_id))
            .fetch_one(&mut *tx)
            .await
            .map_err(map_sqlx)?;
        tx.commit().await.map_err(map_sqlx)?;
        Ok(id)
    }

    /// `remove_job_scheduler` returns 0 when the scheduler existed.
    async fn remove_job_scheduler(&self, scheduler_id: &str) -> Result<bool, Error> {
        let pool = self.ready().await?;
        let mut tx = self.scheduler_tx(pool, scheduler_id).await?;
        let row = sqlx::query(cmd::REMOVE_JOB_SCHEDULER)
            .bind(&self.name)
            .bind(scheduler_id)
            .fetch_one(&mut *tx)
            .await
            .map_err(map_sqlx)?;
        tx.commit().await.map_err(map_sqlx)?;
        Ok(scalar(&row)? == 0)
    }

    async fn get_job_scheduler(
        &self,
        scheduler_id: &str,
    ) -> Result<Option<JobSchedulerJson>, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_JOB_SCHEDULER)
            .bind(&self.name)
            .bind(scheduler_id)
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)?;
        row.as_ref()
            .map(|row| scheduler_from_row(scheduler_id, row))
            .transpose()
    }

    /// As in Node.js, a negative `end` means every remaining scheduler.
    async fn get_job_schedulers_range(
        &self,
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<JobSchedulerNext>, Error> {
        let mut start = start;
        let mut end = end;
        if start < 0 || end < 0 {
            let count = i64::try_from(self.get_job_schedulers_count().await?).unwrap_or(i64::MAX);
            if start < 0 {
                start = count.saturating_add(start).max(0);
            }
            if end < 0 {
                end = count.saturating_add(end);
                if end < 0 {
                    return Ok(Vec::new());
                }
            }
        }
        let limit = if end >= 0 {
            if end < start {
                return Ok(Vec::new());
            }
            Some(end - start + 1)
        } else {
            None
        };
        let pool = self.ready().await?;
        let rows = sqlx::query(cmd::GET_JOB_SCHEDULERS_RANGE)
            .bind(&self.name)
            .bind(asc)
            .bind(start)
            .bind(limit)
            .fetch_all(pool)
            .await
            .map_err(map_sqlx)?;
        let mut out = Vec::with_capacity(rows.len());
        for row in &rows {
            out.push(JobSchedulerNext {
                id: row.try_get(0).map_err(map_sqlx)?,
                next: to_u64(int_at(row, 1)?.unwrap_or(0)),
            });
        }
        Ok(out)
    }

    async fn get_job_schedulers_count(&self) -> Result<u64, Error> {
        let pool = self.ready().await?;
        let row = sqlx::query(cmd::GET_JOB_SCHEDULERS_COUNT)
            .bind(&self.name)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(to_u64(scalar(&row)?))
    }

    async fn is_job_scheduler(&self, id: &str) -> Result<bool, Error> {
        let pool = self.ready().await?;
        sqlx::query_scalar(cmd::IS_JOB_SCHEDULER)
            .bind(&self.name)
            .bind(id)
            .fetch_one(pool)
            .await
            .map_err(map_sqlx)
    }

    // ── Deduplication ────────────────────────────────────────────────────

    async fn get_deduplication_job_id(&self, dedup_id: &str) -> Result<Option<String>, Error> {
        let pool = self.ready().await?;
        sqlx::query_scalar(cmd::GET_DEDUPLICATION_JOB_ID)
            .bind(&self.name)
            .bind(dedup_id)
            .bind(now_ms())
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)
    }

    async fn remove_deduplication_key(&self, dedup_id: &str, job_id: &str) -> Result<bool, Error> {
        let pool = self.ready().await?;
        let removed: Option<String> = sqlx::query_scalar(cmd::REMOVE_DEDUPLICATION_KEY)
            .bind(&self.name)
            .bind(dedup_id)
            .bind(job_id)
            .bind(now_ms())
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(removed.is_some())
    }

    async fn delete_deduplication_key(&self, dedup_id: &str) -> Result<bool, Error> {
        let pool = self.ready().await?;
        let removed: Option<String> = sqlx::query_scalar(cmd::DELETE_DEDUPLICATION_KEY)
            .bind(&self.name)
            .bind(dedup_id)
            .fetch_optional(pool)
            .await
            .map_err(map_sqlx)?;
        Ok(removed.is_some())
    }
}

/// Adds a child to its group. The stored value is the return value of a
/// processed child and the failure reason, a JSON string, of an ignored one.
fn add_dependency(deps: &mut Dependencies, status: &str, key: String, value: Option<Value>) {
    match status {
        "processed" => {
            if let Some(map) = deps.processed.as_mut() {
                map.insert(key, json_doc(value));
            }
        }
        "pending" => {
            if let Some(list) = deps.unprocessed.as_mut() {
                list.push(key);
            }
        }
        "ignored" => {
            if let Some(map) = deps.ignored.as_mut() {
                map.insert(key, json_text(value));
            }
        }
        "failed" => {
            if let Some(list) = deps.failed.as_mut() {
                list.push(key);
            }
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::types::KeepJobs;
    use serde_json::json;

    /// An empty trace is NULL so the shared SQL keeps the stored history.
    #[test]
    fn an_empty_stacktrace_is_null() {
        assert_eq!(stacktrace_arg(&[]), None);
        assert_eq!(stacktrace_arg(&["at x".to_string()]), Some(json!(["at x"])));
    }

    /// A dropped backend that made derived ones keeps the pool open until the
    /// derived ones are dropped too, and an explicit close ends it at once.
    #[tokio::test]
    async fn derived_backends_keep_the_pool_alive_after_the_producer_drops() {
        let options = PostgresOptions::new("postgres://u:p@127.0.0.1:1/db");
        let hub = Arc::new(Hub::new(&options).unwrap());
        let root = PostgresBackend::from_hub("a", hub.clone(), &BackendOptions::default()).unwrap();
        let pool = root.pool().clone();
        let derived = root.for_queue("b").unwrap();
        drop(root);
        tokio::task::yield_now().await;
        assert!(!pool.is_closed(), "the derived backend still uses the pool");
        drop(derived);
        for _ in 0..50 {
            if pool.is_closed() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert!(pool.is_closed(), "the last backend dropped closes the pool");

        let root = PostgresBackend::from_hub("a", hub, &BackendOptions::default()).unwrap();
        let pool = root.pool().clone();
        let _derived = root.for_queue("b").unwrap();
        root.close().await.unwrap();
        assert!(pool.is_closed(), "an explicit close closes the pool");
    }

    /// Closing a derived lifetime leaves its parent open and wakes its own
    /// waiters; closing the parent closes the derived ones, even later ones.
    #[test]
    fn a_child_lifetime_closes_with_its_parent_only() {
        let parent = Lifetime::new();
        let child = parent.child();
        let grandchild = child.child();
        let mut waiter = grandchild.subscribe();
        child.close();
        assert!(child.is_closed());
        assert!(grandchild.is_closed());
        assert!(*waiter.borrow_and_update());
        assert!(!parent.is_closed());

        let sibling = parent.child();
        parent.close();
        assert!(sibling.is_closed());
        assert!(parent.child().is_closed(), "derived after the close");
    }

    #[test]
    fn keep_args_follow_node() {
        assert_eq!(keep_args(None), (false, None, None));
        assert_eq!(
            keep_args(Some(&RemoveOnFinish::Bool(true))),
            (true, None, None)
        );
        assert_eq!(
            keep_args(Some(&RemoveOnFinish::Count(0))),
            (true, None, None)
        );
        assert_eq!(
            keep_args(Some(&RemoveOnFinish::Count(5))),
            (false, None, Some(5))
        );
        assert_eq!(
            keep_args(Some(&RemoveOnFinish::Options(KeepJobs {
                age: Some(60),
                count: Some(2),
                limit: None
            }))),
            (false, Some(60), Some(2))
        );
        assert_eq!(
            keep_args(Some(&RemoveOnFinish::Options(KeepJobs {
                age: None,
                count: Some(0),
                limit: None
            }))),
            (true, None, None)
        );
    }

    #[test]
    fn queue_names_are_validated() {
        assert!(validate_queue_name("emails").is_ok());
        assert!(validate_queue_name("").is_err());
        assert!(validate_queue_name("a:b").is_err());
        assert_eq!(bare_queue_name("bull:emails").unwrap(), "emails");
        assert_eq!(bare_queue_name("emails").unwrap(), "emails");
        assert!(bare_queue_name("bull:").is_err());
    }

    #[test]
    fn event_cursors_accept_stream_ids() {
        assert_eq!(event_cursor("0-0").unwrap(), Some(0));
        assert_eq!(event_cursor("42").unwrap(), Some(42));
        assert_eq!(event_cursor("17-3").unwrap(), Some(17));
        assert_eq!(event_cursor("$").unwrap(), None);
        assert!(event_cursor("nope").is_err());
    }

    #[test]
    fn stream_events_stringify_fields() {
        let event = stream_event(
            7,
            "progress".to_string(),
            Some(json!({"jobId": "1", "data": {"a": 1}, "n": 5})),
        );
        assert_eq!(event.id, "7");
        assert_eq!(event.fields["event"], "progress");
        assert_eq!(event.fields["jobId"], "1");
        assert_eq!(event.fields["data"], "{\"a\":1}");
        assert_eq!(event.fields["n"], "5");
    }
}
