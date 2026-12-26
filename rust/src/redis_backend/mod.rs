//! Redis implementation of the [`Backend`] contract.
//!
//! [`RedisBackend`] carries the queue identity (name and key prefix) and the
//! connection(s) it uses:
//!
//! * a [`RedisConnection`](crate::redis_connection::RedisConnection) for every non-blocking operation (Lua scripts and
//!   plain commands), and
//! * an optional dedicated
//!   [`BlockingRedisConnection`](crate::redis_connection::BlockingRedisConnection) used by
//!   [`Backend::wait_for_job`] (`BZPOPMIN` on the marker key) and
//!   [`Backend::read_events`] (`XREAD BLOCK`), so a blocked read never starves
//!   other operations.
//!
//! Every Lua script call, key name, MessagePack argument packing and reply
//! parsing of the crate lives in this module; [`Queue`](crate::Queue),
//! [`Job`](crate::Job), [`Worker`](crate::Worker),
//! [`FlowProducer`](crate::FlowProducer) and
//! [`QueueEvents`](crate::QueueEvents) only talk to the [`Backend`] trait.
//!
//! # Selecting the Redis backend
//!
//! Without any configuration the high-level classes build a Redis backend from
//! their `connection` and `prefix` options. To select the backend explicitly,
//! build a factory with [`RedisBackend::factory`], which opens its own
//! connections. To share one existing connection between components, use
//! [`RedisBackend::factory_with_connection`] instead:
//!
//! ```no_run
//! # async fn demo() -> bullmq::Result<()> {
//! use bullmq::options::RedisConnectionOptions;
//! use bullmq::{Queue, QueueOptions, RedisBackend};
//!
//! let factory = RedisBackend::factory(RedisConnectionOptions::default(), "bull");
//! let queue = Queue::with_options("emails", QueueOptions::default().backend(factory)).await?;
//! # let _ = queue; Ok(()) }
//! ```
//!
//! # Flow entries
//!
//! [`FlowEntry::queue_name`](crate::backend::FlowEntry::queue_name) is a bare
//! queue name, or `{prefix}:{queue}` to add the job under another key prefix
//! than the backend's. The parent of a flow entry
//! ([`ParentOptions::queue`](crate::ParentOptions)) is the qualified name
//! (`{prefix}:{queue}`) of the parent's queue.

mod events;
mod flow;
mod job;
mod pack;
mod parse;
mod queue;
mod scheduler;
mod worker;

use std::any::Any;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use async_trait::async_trait;
use tokio::sync::Mutex;

use crate::backend::*;
use crate::error::Error;
use crate::job_scheduler::JobSchedulerJson;
use crate::keys::{validate_prefix, validate_queue_name, QueueKeys};
use crate::options::{JobOptions, ParentOptions, RedisConnectionOptions};
use crate::redis_connection::{is_transient_connection_error, BlockingRedisConnection};
use crate::scripts::LuaScript;
use crate::types::{DependenciesCount, JobProgress, JobState, Metrics, RetryOptions};

use crate::redis_connection::RedisConnection;

/// The default key prefix, shared with the Node.js implementation.
const DEFAULT_PREFIX: &str = "bull";

/// Current Unix time in milliseconds.
pub(crate) fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_millis() as u64
}

/// The Redis implementation of [`Backend`].
///
/// See the [module documentation](self).
pub struct RedisBackend {
    name: String,
    keys: QueueKeys,
    conn: RedisConnection,
    /// Dedicated blocking connection, opened eagerly when the backend was built
    /// with [`BackendOptions::with_blocking_connection`], otherwise on first use.
    blocking: Mutex<Option<BlockingRedisConnection>>,
    /// This backend's own lifecycle, set by [`Backend::close`].
    life: Arc<Lifecycle>,
    /// The lifecycles of the backends this one was derived from with
    /// [`Backend::for_queue`]: closing any of them stops this backend too.
    ancestors: Vec<Arc<Lifecycle>>,
    owns_connection: bool,
}

/// The closed state of a backend.
#[derive(Debug)]
struct Lifecycle {
    /// Set by [`Backend::close`]: the blocking connection is released and not
    /// opened again.
    closed: AtomicBool,
    /// Flips to `true` in [`Backend::close`] so blocking reads already in
    /// flight stop waiting and report [`Error::ConnectionClosed`].
    signal: tokio::sync::watch::Sender<bool>,
}

impl Lifecycle {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            closed: AtomicBool::new(false),
            signal: tokio::sync::watch::channel(false).0,
        })
    }

    fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire)
    }

    fn close(&self) {
        self.closed.store(true, Ordering::Release);
        self.signal.send_replace(true);
    }

    async fn wait_closed(&self) {
        let mut closed = self.signal.subscribe();
        // The sender lives as long as `self`, so this only returns on close.
        let _ = closed.wait_for(|closed| *closed).await;
    }
}

impl std::fmt::Debug for RedisBackend {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RedisBackend")
            .field("queue", &self.name)
            .field("prefix", &self.keys.prefix())
            .field("owns_connection", &self.owns_connection)
            .finish_non_exhaustive()
    }
}

impl RedisBackend {
    /// Connect to Redis and build the backend of queue `name` under `prefix`.
    ///
    /// The backend owns the new connection. Validates the queue name and the
    /// prefix; neither may contain `:`.
    pub async fn connect(
        name: &str,
        connection: &RedisConnectionOptions,
        prefix: &str,
        opts: BackendOptions,
    ) -> Result<Self, Error> {
        validate_queue_name(name)?;
        validate_prefix(prefix)?;
        let conn = RedisConnection::new_managed_only(connection).await?;
        Self::build(name, prefix, conn, true, &opts).await
    }

    /// Build the backend of queue `name` under `prefix` on an existing
    /// connection. The connection is shared and left open when the backend is
    /// closed.
    pub async fn with_connection(
        name: &str,
        conn: RedisConnection,
        prefix: &str,
        opts: BackendOptions,
    ) -> Result<Self, Error> {
        validate_queue_name(name)?;
        validate_prefix(prefix)?;
        Self::build(name, prefix, conn, false, &opts).await
    }

    async fn build(
        name: &str,
        prefix: &str,
        conn: RedisConnection,
        owns_connection: bool,
        opts: &BackendOptions,
    ) -> Result<Self, Error> {
        let backend = Self {
            name: name.to_string(),
            keys: QueueKeys::new(name, Some(prefix)),
            conn,
            blocking: Mutex::new(None),
            life: Lifecycle::new(),
            ancestors: Vec::new(),
            owns_connection,
        };
        if opts.with_blocking_connection {
            backend.blocking().await?;
        }
        Ok(backend)
    }

    /// A backend over an existing connection and keys, without validation.
    pub(crate) fn from_parts(conn: RedisConnection, keys: QueueKeys) -> Self {
        Self {
            name: keys.name().to_string(),
            keys,
            conn,
            blocking: Mutex::new(None),
            life: Lifecycle::new(),
            ancestors: Vec::new(),
            owns_connection: false,
        }
    }

    /// A factory that opens a new Redis connection, owned by the backend, for
    /// every backend it builds.
    pub fn factory(connection: RedisConnectionOptions, prefix: &str) -> Arc<dyn BackendFactory> {
        Arc::new(RedisBackendFactory::new(connection, prefix))
    }

    /// A factory whose backends share `conn` instead of opening their own.
    pub fn factory_with_connection(conn: RedisConnection, prefix: &str) -> Arc<dyn BackendFactory> {
        Arc::new(RedisBackendFactory::with_connection(conn, prefix))
    }

    /// The Redis connection of the backend.
    pub fn connection(&self) -> &RedisConnection {
        &self.conn
    }

    /// The Redis keys of the queue.
    pub fn keys(&self) -> &QueueKeys {
        &self.keys
    }

    /// The key prefix of the queue.
    pub fn prefix(&self) -> &str {
        self.keys.prefix()
    }

    /// The dedicated blocking connection, opened on first use.
    async fn blocking(&self) -> Result<BlockingRedisConnection, Error> {
        let mut slot = self.blocking.lock().await;
        if self.is_closed() {
            return Err(Error::ConnectionClosed);
        }
        if let Some(conn) = slot.as_ref() {
            return Ok(conn.clone());
        }
        let conn = BlockingRedisConnection::new_managed(&self.conn).await?;
        *slot = Some(conn.clone());
        Ok(conn)
    }

    /// Run a blocking read, giving up with [`Error::ConnectionClosed`] as soon
    /// as the backend is closed. The read holds its own clone of the blocking
    /// connection, so dropping the slot in `close` would not interrupt it.
    async fn until_closed<T>(
        &self,
        read: impl std::future::Future<Output = Result<T, Error>>,
    ) -> Result<T, Error> {
        tokio::select! {
            result = read => result,
            _ = self.wait_closed() => Err(Error::ConnectionClosed),
        }
    }

    /// Whether this backend, or one it was derived from, was closed.
    fn is_closed(&self) -> bool {
        self.life.is_closed() || self.ancestors.iter().any(|life| life.is_closed())
    }

    /// Resolves once this backend, or one it was derived from, is closed.
    async fn wait_closed(&self) {
        let waits = std::iter::once(&self.life)
            .chain(self.ancestors.iter())
            .map(|life| Box::pin(life.wait_closed()));
        futures::future::select_all(waits).await;
    }

    fn script(&self, name: &str) -> Result<&LuaScript, Error> {
        self.conn
            .scripts()
            .get(name)
            .ok_or_else(|| Error::InvalidConfig(format!("script '{}' not found", name)))
    }

    /// Run the script `name` with `keys` and `args` on the managed connection.
    /// A handle on the command connection, or [`Error::ConnectionClosed`] once
    /// this backend (or the one it derives from) is closed, even when the
    /// connection was supplied by the caller and so is left open.
    fn live_connection(&self) -> Result<crate::redis_connection::AnyConnection, Error> {
        if self.is_closed() {
            return Err(Error::ConnectionClosed);
        }
        Ok(self.conn.connection())
    }

    async fn run(
        &self,
        name: &str,
        keys: &[String],
        args: &[&[u8]],
    ) -> Result<redis::Value, Error> {
        let script = self.script(name)?;
        let mut conn = self.live_connection()?;
        script.execute(&mut conn, keys, args).await
    }

    /// `key` of the job `job_id`: `{prefix}:{queue}:{job_id}`.
    fn job_key(&self, job_id: &str) -> String {
        self.keys.job_key(job_id)
    }

    /// Resolve the keys of a queue of this namespace: a bare name, or a qualified
    /// `{prefix}:{queue}` one.
    pub(crate) fn resolve_queue(&self, name: &str) -> Result<QueueKeys, Error> {
        match name.split_once(':') {
            Some((prefix, queue)) => {
                validate_prefix(prefix)?;
                validate_queue_name(queue)?;
                Ok(QueueKeys::new(queue, Some(prefix)))
            }
            None => {
                validate_queue_name(name)?;
                Ok(QueueKeys::new(name, Some(self.keys.prefix())))
            }
        }
    }

    /// The parent of a job added through the queue, resolved relative to the
    /// prefix of this queue.
    fn parent_args(&self, parent: &ParentOptions) -> Result<pack::ParentArgs, Error> {
        let queue_key = crate::keys::resolve_parent_queue_key(self.keys.prefix(), &parent.queue)?;
        Ok(pack::ParentArgs::new(queue_key, &parent.id))
    }
}

/// Builds [`RedisBackend`]s.
///
/// Created from the connection options and key prefix, or from an existing
/// [`RedisConnection`] that every backend of the factory then shares.
#[derive(Clone)]
pub struct RedisBackendFactory {
    prefix: String,
    source: ConnectionSource,
}

#[derive(Clone)]
enum ConnectionSource {
    Options(RedisConnectionOptions),
    Shared(RedisConnection),
}

impl std::fmt::Debug for RedisBackendFactory {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RedisBackendFactory")
            .field("prefix", &self.prefix)
            .field(
                "shared",
                &matches!(self.source, ConnectionSource::Shared(_)),
            )
            .finish_non_exhaustive()
    }
}

impl RedisBackendFactory {
    /// A factory that opens a new connection, owned by the backend, for every
    /// backend it builds.
    pub fn new(connection: RedisConnectionOptions, prefix: &str) -> Self {
        Self {
            prefix: prefix.to_string(),
            source: ConnectionSource::Options(connection),
        }
    }

    /// A factory whose backends share `conn`, leaving it open when they are
    /// closed.
    pub fn with_connection(conn: RedisConnection, prefix: &str) -> Self {
        Self {
            prefix: prefix.to_string(),
            source: ConnectionSource::Shared(conn),
        }
    }

    /// The key prefix of the backends the factory builds.
    pub fn prefix(&self) -> &str {
        &self.prefix
    }
}

impl Default for RedisBackendFactory {
    fn default() -> Self {
        Self::new(RedisConnectionOptions::default(), DEFAULT_PREFIX)
    }
}

#[async_trait]
impl BackendFactory for RedisBackendFactory {
    async fn create(&self, name: &str, opts: BackendOptions) -> Result<SharedBackend, Error> {
        let backend = match &self.source {
            ConnectionSource::Options(connection) => {
                RedisBackend::connect(name, connection, &self.prefix, opts).await?
            }
            ConnectionSource::Shared(conn) => {
                RedisBackend::with_connection(name, conn.clone(), &self.prefix, opts).await?
            }
        };
        Ok(Arc::new(backend))
    }
}

#[async_trait]
impl Backend for RedisBackend {
    fn as_any(&self) -> &dyn Any {
        self
    }

    fn kind(&self) -> &'static str {
        "redis"
    }

    async fn wait_until_ready(&self) -> Result<(), Error> {
        if self.is_closed() {
            return Err(Error::ConnectionClosed);
        }
        self.conn.ping().await
    }

    async fn close(&self) -> Result<(), Error> {
        // The dedicated blocking connection belongs to this backend even when
        // the regular connection was supplied by the caller. Dropping it here
        // releases its socket instead of waiting for the backend to be dropped.
        self.life.close();
        self.blocking.lock().await.take();
        if self.owns_connection {
            self.conn.close().await;
        }
        Ok(())
    }

    async fn set_name(&self, name: &str) -> Result<(), Error> {
        self.blocking().await?.managed_set_name(name).await
    }

    fn is_transient_error(&self, err: &Error) -> bool {
        match err {
            Error::Backend { transient, .. } => *transient,
            other => is_transient_connection_error(other),
        }
    }

    fn capabilities(&self) -> BackendCapabilities {
        BackendCapabilities {
            can_block_for_1ms: true,
            // Redis blocks for as long as it is asked to; callers bound the wait.
            maximum_block_timeout_ms: u64::MAX,
            can_wait_through_rate_limit: true,
        }
    }

    fn queue_name(&self) -> &str {
        &self.name
    }

    fn qualified_name(&self) -> String {
        self.keys.base()
    }

    fn resolve_parent(&self, parent: &ParentOptions) -> Result<ResolvedParent, Error> {
        let args = self.flow_parent_args(self.keys.prefix(), parent)?;
        Ok(ResolvedParent {
            parent: crate::types::ParentKeys {
                queue_key: args.queue_key,
                id: args.id,
            },
            parent_key: args.key,
        })
    }

    fn client_name(&self, suffix: &str) -> String {
        self.keys.client_name(suffix)
    }

    async fn add_job(&self, job: &NewJob) -> Result<String, Error> {
        self.add_job_impl(job).await
    }

    async fn add_jobs(&self, jobs: &[NewJob]) -> Result<Vec<String>, Error> {
        self.add_jobs_impl(jobs).await
    }

    async fn move_to_active(&self, opts: &MoveToActiveOptions) -> Result<FetchResult, Error> {
        self.move_to_active_impl(opts).await
    }

    async fn move_to_completed(
        &self,
        job_id: &str,
        return_value: &str,
        opts: &FinishOptions,
    ) -> Result<FinishResult, Error> {
        self.move_to_finished_impl(job_id, "completed", return_value, &[], opts)
            .await
    }

    async fn move_to_failed(
        &self,
        job_id: &str,
        failure: &FailureInfo,
        opts: &FinishOptions,
    ) -> Result<FinishResult, Error> {
        let fields = job::failure_fields(failure);
        self.move_to_finished_impl(job_id, "failed", &failure.reason, &fields, opts)
            .await
    }

    async fn move_to_delayed(
        &self,
        job_id: &str,
        token: &str,
        delay: u64,
        opts: &MoveToDelayedOptions,
    ) -> Result<Option<FetchResult>, Error> {
        self.move_to_delayed_impl(job_id, token, delay, opts).await
    }

    async fn move_job_from_active_to_wait(&self, job_id: &str, token: &str) -> Result<u64, Error> {
        self.move_job_from_active_to_wait_impl(job_id, token).await
    }

    async fn move_to_waiting_children(
        &self,
        job_id: &str,
        token: &str,
        child_key: Option<&str>,
    ) -> Result<bool, Error> {
        self.move_to_waiting_children_impl(job_id, token, child_key)
            .await
    }

    async fn retry_job(
        &self,
        job_id: &str,
        token: &str,
        lifo: bool,
        failure: Option<&FailureInfo>,
    ) -> Result<(), Error> {
        self.retry_job_impl(job_id, token, lifo, failure).await
    }

    async fn retry_finished_job(
        &self,
        job_id: &str,
        state: JobState,
        lifo: bool,
        opts: &RetryOptions,
    ) -> Result<(), Error> {
        self.retry_finished_job_impl(job_id, state, lifo, opts)
            .await
    }

    async fn promote(&self, job_id: &str) -> Result<(), Error> {
        self.promote_impl(job_id).await
    }

    async fn move_stalled_jobs_to_wait(&self, opts: &StalledOptions) -> Result<Vec<String>, Error> {
        self.move_stalled_jobs_to_wait_impl(opts).await
    }

    async fn retry_finished_jobs(
        &self,
        state: JobState,
        count: u64,
        timestamp: u64,
    ) -> Result<i64, Error> {
        self.retry_finished_jobs_impl(state, count, timestamp).await
    }

    async fn promote_jobs(&self, count: u64) -> Result<i64, Error> {
        self.promote_jobs_impl(count).await
    }

    async fn pause(&self, paused: bool) -> Result<(), Error> {
        self.pause_impl(paused).await
    }

    async fn is_paused(&self) -> Result<bool, Error> {
        self.is_paused_impl().await
    }

    async fn drain(&self, delayed: bool) -> Result<(), Error> {
        self.drain_impl(delayed).await
    }

    async fn clean_jobs(
        &self,
        state: JobState,
        timestamp: u64,
        limit: u64,
    ) -> Result<Vec<String>, Error> {
        let set = queue::clean_set_name(state)?;
        self.clean_set_impl(set, timestamp, limit).await
    }

    async fn obliterate(&self, force: bool, count: u64) -> Result<i64, Error> {
        self.obliterate_impl(force, count).await
    }

    async fn extend_lock(&self, job_id: &str, token: &str, duration: u64) -> Result<(), Error> {
        self.extend_lock_impl(job_id, token, duration).await
    }

    async fn extend_locks(&self, locks: &[JobLock], duration: u64) -> Result<Vec<String>, Error> {
        self.extend_locks_impl(locks, duration).await
    }

    async fn update_data(&self, job_id: &str, data: &serde_json::Value) -> Result<(), Error> {
        self.update_data_impl(job_id, data).await
    }

    async fn update_progress(&self, job_id: &str, progress: &JobProgress) -> Result<(), Error> {
        self.update_progress_impl(job_id, progress).await
    }

    async fn add_log(&self, job_id: &str, row: &str, keep_logs: Option<u32>) -> Result<u64, Error> {
        self.add_log_impl(job_id, row, keep_logs).await
    }

    async fn clear_logs(&self, job_id: &str, keep_logs: Option<u32>) -> Result<(), Error> {
        self.clear_logs_impl(job_id, keep_logs).await
    }

    async fn get_job_logs(
        &self,
        job_id: &str,
        start: i64,
        end: i64,
    ) -> Result<(Vec<String>, u64), Error> {
        self.get_job_logs_impl(job_id, start, end).await
    }

    async fn change_delay(&self, job_id: &str, delay: u64) -> Result<(), Error> {
        self.change_delay_impl(job_id, delay).await
    }

    async fn change_priority(&self, job_id: &str, priority: u32, lifo: bool) -> Result<(), Error> {
        self.change_priority_impl(job_id, priority, lifo).await
    }

    async fn remove(&self, job_id: &str, remove_children: bool) -> Result<bool, Error> {
        self.remove_impl(job_id, remove_children).await
    }

    async fn get_state(&self, job_id: &str) -> Result<JobState, Error> {
        self.get_state_impl(job_id).await
    }

    async fn get_job(&self, job_id: &str) -> Result<Option<JobRecord>, Error> {
        self.get_job_impl(job_id).await
    }

    async fn get_jobs(
        &self,
        types: &[String],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<JobRecord>, Error> {
        self.get_jobs_impl(types, start, end, asc).await
    }

    async fn get_counts(&self, types: &[String]) -> Result<Vec<u64>, Error> {
        self.get_counts_impl(types).await
    }

    async fn get_ranges(
        &self,
        types: &[String],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<String>, Error> {
        self.get_ranges_impl(types, start, end, asc).await
    }

    async fn is_maxed(&self) -> Result<bool, Error> {
        self.is_maxed_impl().await
    }

    async fn get_rate_limit_ttl(&self, max_jobs: u64) -> Result<i64, Error> {
        self.get_rate_limit_ttl_impl(max_jobs).await
    }

    async fn set_rate_limit(&self, ttl: u64) -> Result<(), Error> {
        self.set_rate_limit_impl(ttl).await
    }

    async fn remove_rate_limit(&self) -> Result<bool, Error> {
        self.remove_rate_limit_impl().await
    }

    async fn get_metrics(&self, state: JobState, start: i64, end: i64) -> Result<Metrics, Error> {
        self.get_metrics_impl(state, start, end).await
    }

    async fn get_client_list(&self) -> Result<Vec<String>, Error> {
        if self.is_closed() {
            return Err(Error::ConnectionClosed);
        }
        self.conn.client_lists().await
    }

    async fn get_counts_per_priority(&self, priorities: &[u32]) -> Result<Vec<u64>, Error> {
        self.get_counts_per_priority_impl(priorities).await
    }

    async fn get_delayed_count(&self, before: u64) -> Result<u64, Error> {
        self.get_delayed_count_impl(before).await
    }

    async fn set_queue_meta(&self, values: &[(String, String)]) -> Result<(), Error> {
        self.set_queue_meta_impl(values).await
    }

    async fn get_queue_meta_field(&self, field: &str) -> Result<Option<String>, Error> {
        self.get_queue_meta_field_impl(field).await
    }

    async fn get_queue_meta(&self) -> Result<HashMap<String, String>, Error> {
        self.get_queue_meta_impl().await
    }

    async fn remove_queue_meta_fields(&self, fields: &[&str]) -> Result<(), Error> {
        self.remove_queue_meta_fields_impl(fields).await
    }

    async fn last_event_id(&self) -> Result<String, Error> {
        self.last_event_id_impl().await
    }

    async fn read_events(&self, last_id: &str, block: u64) -> Result<Vec<StreamEvent>, Error> {
        self.read_events_impl(last_id, block).await
    }

    async fn trim_events(&self, max_length: u64) -> Result<u64, Error> {
        self.trim_events_impl(max_length).await
    }

    async fn publish_event(
        &self,
        event: &str,
        fields: &HashMap<String, String>,
        max_events: u64,
    ) -> Result<String, Error> {
        self.publish_event_impl(event, fields, max_events).await
    }

    async fn wait_for_job(&self, timeout: u64) -> Result<WaitResult, Error> {
        self.wait_for_job_impl(timeout).await
    }

    fn for_queue(&self, name: &str) -> Result<SharedBackend, Error> {
        let keys = self.resolve_queue(name)?;
        Ok(Arc::new(Self {
            name: keys.name().to_string(),
            keys,
            conn: self.conn.clone(),
            blocking: Mutex::new(None),
            life: Lifecycle::new(),
            ancestors: self
                .ancestors
                .iter()
                .chain(std::iter::once(&self.life))
                .cloned()
                .collect(),
            owns_connection: false,
        }))
    }

    async fn add_flow(&self, entries: &[FlowEntry]) -> Result<Vec<String>, Error> {
        self.add_flow_impl(entries).await
    }

    async fn get_dependencies(
        &self,
        job_id: &str,
        opts: Option<&DependenciesOptions>,
    ) -> Result<Dependencies, Error> {
        self.get_dependencies_impl(job_id, opts).await
    }

    async fn get_dependency_counts(&self, job_id: &str) -> Result<DependenciesCount, Error> {
        self.get_dependency_counts_impl(job_id).await
    }

    async fn get_processed_children_values(
        &self,
        job_id: &str,
    ) -> Result<HashMap<String, String>, Error> {
        self.hash_of(&format!("{}:processed", self.job_key(job_id)))
            .await
    }

    async fn get_ignored_children_failures(
        &self,
        job_id: &str,
    ) -> Result<HashMap<String, String>, Error> {
        self.hash_of(&format!("{}:failed", self.job_key(job_id)))
            .await
    }

    async fn remove_child_dependency(&self, job_id: &str, parent_key: &str) -> Result<bool, Error> {
        self.remove_child_dependency_impl(job_id, parent_key).await
    }

    async fn remove_unprocessed_children(&self, job_id: &str) -> Result<(), Error> {
        self.remove_unprocessed_children_impl(job_id).await
    }

    async fn add_job_scheduler(&self, s: &NewJobScheduler) -> Result<(String, u64), Error> {
        self.add_job_scheduler_impl(s).await
    }

    async fn update_job_scheduler_next_millis(
        &self,
        scheduler_id: &str,
        next_millis: u64,
        template_data: Option<&serde_json::Value>,
        job_opts: &JobOptions,
        producer_id: &str,
    ) -> Result<Option<String>, Error> {
        self.update_job_scheduler_impl(
            scheduler_id,
            next_millis,
            template_data,
            job_opts,
            producer_id,
        )
        .await
    }

    async fn remove_job_scheduler(&self, scheduler_id: &str) -> Result<bool, Error> {
        self.remove_job_scheduler_impl(scheduler_id).await
    }

    async fn get_job_scheduler(
        &self,
        scheduler_id: &str,
    ) -> Result<Option<JobSchedulerJson>, Error> {
        self.get_job_scheduler_impl(scheduler_id).await
    }

    async fn get_job_schedulers_range(
        &self,
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<JobSchedulerNext>, Error> {
        self.get_job_schedulers_range_impl(start, end, asc).await
    }

    async fn get_job_schedulers_count(&self) -> Result<u64, Error> {
        self.get_job_schedulers_count_impl().await
    }

    async fn is_job_scheduler(&self, id: &str) -> Result<bool, Error> {
        self.is_job_scheduler_impl(id).await
    }

    async fn get_deduplication_job_id(&self, dedup_id: &str) -> Result<Option<String>, Error> {
        self.get_deduplication_job_id_impl(dedup_id).await
    }

    async fn remove_deduplication_key(&self, dedup_id: &str, job_id: &str) -> Result<bool, Error> {
        self.remove_deduplication_key_impl(dedup_id, job_id).await
    }

    async fn delete_deduplication_key(&self, dedup_id: &str) -> Result<bool, Error> {
        self.delete_deduplication_key_impl(dedup_id).await
    }
}
