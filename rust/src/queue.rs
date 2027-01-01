use std::collections::HashMap;
use std::future::{Future, IntoFuture};
use std::pin::Pin;
use std::sync::Arc;
use std::time::Duration;

use futures::StreamExt;
use serde::Serialize;
use tracing::{debug, instrument};

use crate::backend::{BackendFactory, BackendOptions, NewJob, NewJobScheduler, SharedBackend};
use crate::backend::{DependenciesOptions, DependencyPage, JobRecord};
use crate::error::Error;
use crate::job::{collect_unprocessed_dependencies, parse_json_values, Job, ScriptContext};
use crate::keys::{validate_custom_job_id, validate_prefix, validate_queue_name, QueueKeys};
use crate::options::{
    DeduplicationOptions, JobOptions, ParentOptions, QueueOptions, RepeatJobOptions,
};
use crate::redis_backend::{RedisBackend, RedisBackendFactory};
use crate::redis_connection::RedisConnection;
use crate::types::{
    BackoffStrategy, DependenciesCount, JobCounts, JobState, QueueMeta, RemoveOnFinish,
};

/// The version string stored in queue metadata for compatibility tracking.
const BULLMQ_VERSION: &str = "bullmq-official:0.1.0";

/// How many children a page of dependencies requests at a time.
const DEPENDENCY_PAGE_SIZE: u64 = 1000;
/// How many children `get_dependencies` hydrates at once.
const DEPENDENCY_HYDRATION_CONCURRENCY: usize = 16;

/// A callback invoked once per `(state, count)` pair by
/// [`Queue::record_job_counts_metric`]. This is the integration point for
/// forwarding job-count gauges to a metrics/telemetry backend.
pub type JobCountRecorder<'a> = &'a dyn Fn(&str, u64);

/// One dependency entry returned by [`Queue::get_dependencies`].
///
/// For `pending` dependencies, only `id` is populated.
/// For `processed` dependencies, `v` contains the parsed JSON return value,
/// or `err` contains the parse error message when the stored value is not
/// valid JSON.
#[derive(Debug, Clone, Default, serde::Serialize, serde::Deserialize)]
pub struct DependencyItem {
    /// Qualified child job key (`<prefix>:<queue>:<id>` on Redis).
    pub id: String,
    /// Parsed child return value (processed dependencies only).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub v: Option<serde_json::Value>,
    /// JSON parse error for `v` (processed dependencies only).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub err: Option<String>,
}

/// Paginated dependencies view returned by [`Queue::get_dependencies`].
///
/// Mirrors Node.js `Queue.getDependencies` and includes both dependency items
/// and the fetched child jobs.
#[derive(Debug, Clone, Default, serde::Serialize, serde::Deserialize)]
pub struct QueueDependencies {
    /// Dependency entries (pending keys or processed key/value pairs).
    pub items: Vec<DependencyItem>,
    /// Child jobs fetched for the returned `items`.
    pub jobs: Vec<Job>,
    /// Total number of entries in the dependency collection.
    pub total: u64,
}

/// A Queue is the main entry point for adding jobs to be processed.
///
/// It provides methods for adding single and bulk jobs, and managing
/// queue state (pause, resume, drain, obliterate).
///
/// A queue talks to its datastore through a [`Backend`](crate::Backend): Redis
/// by default, or any other one set with [`QueueOptions::backend`] or
/// [`Queue::with_backend`].
#[derive(Clone)]
pub struct Queue {
    name: String,
    backend: SharedBackend,
    default_job_options: JobOptions,
}

impl Queue {
    /// Client-side job validation, mirroring `Job.validateOptions` in Node.js.
    fn validate_job_options(
        name: &str,
        opts: &JobOptions,
        data: &serde_json::Value,
    ) -> Result<(), Error> {
        if let Some(size_limit) = opts.size_limit {
            let serialized = serde_json::to_string(data)?;
            if serialized.len() > size_limit {
                return Err(Error::InvalidConfig(format!(
                    "The size of job {} exceeds the limit {} bytes",
                    name, size_limit
                )));
            }
        }

        if let Some(job_id) = opts.job_id.as_deref() {
            if job_id == "0" || job_id.starts_with("0:") {
                return Err(Error::InvalidConfig(
                    "JobId cannot be '0' or start with '0:'".to_string(),
                ));
            }
            validate_custom_job_id(job_id)?;
        }

        Ok(())
    }

    /// Create a new Queue with default options.
    ///
    /// Uses a default Redis connection (`redis://127.0.0.1:6379`) and the `bull`
    /// key prefix. Use [`Queue::with_options`] to customize the connection,
    /// prefix, or default job options.
    ///
    /// ```no_run
    /// # async fn demo() -> bullmq::Result<()> {
    /// use bullmq::Queue;
    /// let queue = Queue::new("emails").await?;
    /// # let _ = queue; Ok(()) }
    /// ```
    pub async fn new(name: &str) -> Result<Self, Error> {
        Self::with_options(name, QueueOptions::default()).await
    }

    /// Create a new Queue with explicit options.
    ///
    /// The backend is built by [`QueueOptions::backend`] when set, otherwise it is
    /// a Redis backend built from [`QueueOptions::connection`] and
    /// [`QueueOptions::prefix`].
    pub async fn with_options(name: &str, opts: QueueOptions) -> Result<Self, Error> {
        validate_queue_name(name)?;
        let factory: Arc<dyn BackendFactory> = match opts.backend {
            Some(ref factory) => factory.clone(),
            None => {
                validate_prefix(&opts.prefix)?;
                Arc::new(RedisBackendFactory::new(
                    opts.connection.clone(),
                    &opts.prefix,
                ))
            }
        };
        let backend = factory.create(name, BackendOptions::default()).await?;
        Self::from_backend(name, backend, opts.default_job_options).await
    }

    /// Create a Queue with an existing Redis connection.
    ///
    /// The queue is always backed by Redis: [`QueueOptions::connection`] and
    /// [`QueueOptions::backend`] are ignored, and the connection is shared with
    /// the caller.
    pub async fn with_connection(
        name: &str,
        conn: RedisConnection,
        opts: QueueOptions,
    ) -> Result<Self, Error> {
        validate_queue_name(name)?;
        validate_prefix(&opts.prefix)?;
        let backend =
            RedisBackend::with_connection(name, conn, &opts.prefix, BackendOptions::default())
                .await?;
        Self::from_backend(name, Arc::new(backend), opts.default_job_options).await
    }

    /// Create a Queue on an existing [`Backend`](crate::Backend).
    ///
    /// Only [`QueueOptions::default_job_options`] is used; the connection and
    /// prefix options belong to the backend.
    ///
    /// The queue takes the backend over: [`Queue::close`] closes it, which
    /// also stops other components that share the same [`SharedBackend`].
    pub async fn with_backend(
        name: &str,
        backend: SharedBackend,
        opts: QueueOptions,
    ) -> Result<Self, Error> {
        validate_queue_name(name)?;
        if backend.queue_name() != name {
            return Err(Error::InvalidConfig(format!(
                "queue name {name:?} does not match the backend's queue {:?}",
                backend.queue_name()
            )));
        }
        Self::from_backend(name, backend, opts.default_job_options).await
    }

    async fn from_backend(
        name: &str,
        backend: SharedBackend,
        default_job_options: JobOptions,
    ) -> Result<Self, Error> {
        let queue = Self {
            name: name.to_string(),
            backend,
            default_job_options,
        };

        queue.update_meta().await?;

        Ok(queue)
    }

    /// The queue name.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// The [`Backend`](crate::Backend) the queue talks to.
    pub fn backend(&self) -> &SharedBackend {
        &self.backend
    }

    fn redis(&self) -> Option<&RedisBackend> {
        self.backend.as_any().downcast_ref::<RedisBackend>()
    }

    /// The queue keys helper, for a Redis-backed queue; `None` for any other
    /// backend.
    pub fn try_keys(&self) -> Option<&QueueKeys> {
        self.redis().map(RedisBackend::keys)
    }

    /// The queue keys helper.
    ///
    /// # Panics
    ///
    /// Panics if the queue is not backed by Redis; use
    /// [`try_keys`](Self::try_keys) to check.
    pub fn keys(&self) -> &QueueKeys {
        self.try_keys()
            .expect("keys() is only available on a Redis-backed queue")
    }

    /// The underlying Redis connection, for a Redis-backed queue; `None` for any
    /// other backend.
    pub fn try_connection(&self) -> Option<&RedisConnection> {
        self.redis().map(RedisBackend::connection)
    }

    /// The underlying Redis connection.
    ///
    /// # Panics
    ///
    /// Panics if the queue is not backed by Redis; use
    /// [`try_connection`](Self::try_connection) to check.
    pub fn connection(&self) -> &RedisConnection {
        self.try_connection()
            .expect("connection() is only available on a Redis-backed queue")
    }

    /// Add a job to the queue.
    ///
    /// Returns an [`AddJob`] builder that can be awaited directly, or customized
    /// fluently before awaiting:
    ///
    /// ```no_run
    /// # async fn demo(queue: bullmq::Queue) -> bullmq::Result<()> {
    /// use std::time::Duration;
    /// // simplest form:
    /// queue.add("cars", serde_json::json!({ "color": "blue" })).await?;
    /// // customized:
    /// queue
    ///     .add("cars", serde_json::json!({ "color": "blue" }))
    ///     .delay(Duration::from_secs(30))
    ///     .priority(5)
    ///     .await?;
    /// # Ok(()) }
    /// ```
    ///
    /// `data` can be any [`Serialize`] type (your own struct, a
    /// [`serde_json::Value`], …); it is serialized to JSON internally, so a
    /// serialization failure surfaces when the builder is awaited.
    pub fn add<T: Serialize>(&self, name: &str, data: T) -> AddJob<'_> {
        AddJob::new(self, name, data)
    }

    /// Internal single-job add used by [`AddJob`].
    #[instrument(skip(self, data, opts), fields(queue = %self.name))]
    async fn add_internal(
        &self,
        name: &str,
        data: serde_json::Value,
        opts: Option<JobOptions>,
    ) -> Result<Job, Error> {
        let merged_opts = self.merge_job_options(opts);
        let mut job = Job::new(name, data, merged_opts);
        self.add_job(&mut job).await?;
        job.set_context(self.make_script_context());
        Ok(job)
    }

    /// The validated job a backend stores.
    fn new_job(job: &Job) -> Result<NewJob, Error> {
        Self::validate_job_options(job.name(), job.opts(), job.data())?;
        Ok(NewJob {
            name: job.name().to_string(),
            data: job.data().clone(),
            opts: JobOptions {
                timestamp: Some(job.timestamp()),
                ..job.opts().clone()
            },
        })
    }

    /// Add multiple jobs to the queue in a single operation.
    ///
    /// The backend adds the jobs in the most efficient way it has; on Redis they
    /// are added concurrently over the multiplexed connection.
    #[instrument(skip(self, jobs), fields(queue = %self.name, count = jobs.len()))]
    pub async fn add_bulk(&self, jobs: Vec<BulkJob>) -> Result<Vec<Job>, Error> {
        if jobs.is_empty() {
            return Ok(Vec::new());
        }

        let mut job_objects: Vec<Job> = jobs
            .into_iter()
            .map(|bulk| {
                let BulkJob { name, data, opts } = bulk;
                let merged = self.merge_job_options(Some(opts));
                Ok(Job::new(&name, data?, merged))
            })
            .collect::<Result<_, Error>>()?;

        let new_jobs: Vec<NewJob> = job_objects
            .iter()
            .map(Self::new_job)
            .collect::<Result<_, Error>>()?;

        let ids = self.backend.add_jobs(&new_jobs).await?;

        let ctx = self.make_script_context();
        for (job, id) in job_objects.iter_mut().zip(ids) {
            job.set_id(id);
            job.set_context(ctx.clone());
        }

        Ok(job_objects)
    }

    /// Internal: add a single job.
    async fn add_job(&self, job: &mut Job) -> Result<(), Error> {
        let new_job = Self::new_job(job)?;
        let id = self.backend.add_job(&new_job).await?;
        job.set_id(id);

        debug!(job_id = %job.id(), name = %job.name(), "job added");
        Ok(())
    }

    /// Create a ScriptContext for jobs returned by queue methods.
    fn make_script_context(&self) -> ScriptContext {
        self.make_script_context_for(self.backend.clone())
    }

    /// Create a ScriptContext for jobs that belong to the queue of `backend`.
    fn make_script_context_for(&self, backend: SharedBackend) -> ScriptContext {
        let (progress_tx, _) = tokio::sync::broadcast::channel(1);
        ScriptContext {
            backend,
            progress_tx,
            token: String::new(),
            lock_duration: 0,
        }
    }

    /// Wrap a stored record in a job that belongs to this queue.
    fn job_from_record(&self, record: JobRecord) -> Job {
        let mut job = Job::from_record(record);
        job.set_context(self.make_script_context());
        job
    }

    /// Merge per-job options with queue default job options.
    /// Per-job options take precedence over defaults.
    fn merge_job_options(&self, opts: Option<JobOptions>) -> Option<JobOptions> {
        let defaults = &self.default_job_options;
        let is_default = defaults.attempts.is_none()
            && defaults.backoff.is_none()
            && defaults.remove_on_complete.is_none()
            && defaults.remove_on_fail.is_none()
            && defaults.delay.is_none()
            && defaults.priority.is_none()
            && defaults.lifo.is_none();

        if is_default {
            return opts;
        }

        let job_opts = opts.unwrap_or_default();
        Some(JobOptions {
            attempts: job_opts.attempts.or(defaults.attempts),
            backoff: job_opts
                .backoff
                .clone()
                .or_else(|| defaults.backoff.clone()),
            remove_on_complete: job_opts
                .remove_on_complete
                .clone()
                .or_else(|| defaults.remove_on_complete.clone()),
            remove_on_fail: job_opts
                .remove_on_fail
                .clone()
                .or_else(|| defaults.remove_on_fail.clone()),
            delay: job_opts.delay.or(defaults.delay),
            priority: job_opts.priority.or(defaults.priority),
            lifo: job_opts.lifo.or(defaults.lifo),
            job_id: job_opts.job_id,
            ..job_opts
        })
    }

    /// Update queue metadata (version).
    async fn update_meta(&self) -> Result<(), Error> {
        self.backend
            .set_queue_meta(&[("library".to_string(), BULLMQ_VERSION.to_string())])
            .await
    }

    /// Pause the queue.
    #[instrument(skip(self), fields(queue = %self.name))]
    pub async fn pause(&self) -> Result<(), Error> {
        self.backend.pause(true).await?;
        debug!("queue paused");
        Ok(())
    }

    /// Resume the queue.
    #[instrument(skip(self), fields(queue = %self.name))]
    pub async fn resume(&self) -> Result<(), Error> {
        self.backend.pause(false).await?;
        debug!("queue resumed");
        Ok(())
    }

    /// Check if the queue is paused.
    pub async fn is_paused(&self) -> Result<bool, Error> {
        self.backend.is_paused().await
    }

    /// Get a job by its ID.
    pub async fn get_job(&self, job_id: &str) -> Result<Option<Job>, Error> {
        let record = self.backend.get_job(job_id).await?;
        Ok(record.map(|record| self.job_from_record(record)))
    }

    /// Get the counts of jobs in each state.
    pub async fn get_job_counts(&self) -> Result<JobCounts, Error> {
        let types: Vec<String> = [
            "waiting",
            "active",
            "delayed",
            "prioritized",
            "completed",
            "failed",
            "waiting-children",
            "paused",
        ]
        .iter()
        .map(|t| t.to_string())
        .collect();
        let result = self.backend.get_counts(&types).await?;
        let count = |i: usize| result.get(i).copied().unwrap_or(0);

        Ok(JobCounts {
            waiting: count(0),
            active: count(1),
            delayed: count(2),
            prioritized: count(3),
            completed: count(4),
            failed: count(5),
            waiting_children: count(6),
            paused: count(7),
        })
    }

    /// Sanitize a list of job types: dedupe (preserving order) and add `paused`
    /// whenever `waiting` is requested.
    ///
    /// Note: `paused` is **not** a per-job state — there is no way to pause an
    /// individual job. It is the list where otherwise-`waiting` jobs are parked
    /// while the *queue* is paused (via [`Queue::pause`]). Because a waiting job
    /// may sit in either the `wait` or the `paused` list depending on whether the
    /// queue is paused, querying `waiting` must also include `paused` to return
    /// all waiting jobs. (This mirrors Node.js `sanitizeJobTypes`.)
    ///
    /// An empty input expands to all queryable states.
    fn sanitize_job_types(types: &[&str]) -> Vec<String> {
        if types.is_empty() {
            return [
                "active",
                "completed",
                "delayed",
                "failed",
                "paused",
                "prioritized",
                "waiting",
                "waiting-children",
            ]
            .iter()
            .map(|s| s.to_string())
            .collect();
        }

        let mut out: Vec<String> = Vec::new();
        let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();
        for t in types {
            if seen.insert((*t).to_string()) {
                out.push((*t).to_string());
            }
        }
        if types.contains(&"waiting") && seen.insert("paused".to_string()) {
            out.push("paused".to_string());
        }
        out
    }

    /// Return job IDs for the given states with pagination.
    ///
    /// `types` are state names (e.g. `"waiting"`, `"active"`, `"completed"`).
    /// `start`/`end` are zero-based inclusive indices (`-1` = last). When `asc`
    /// is true, jobs are returned in ascending (oldest-first) order.
    ///
    /// The requested types are sanitized via [`Queue::sanitize_job_types`]: an
    /// empty slice expands to all states, `waiting` also queries `paused`, and
    /// duplicate types are removed. Results from all requested states are
    /// concatenated and de-duplicated while preserving order.
    pub async fn get_ranges(
        &self,
        types: &[&str],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<String>, Error> {
        let sanitized = Self::sanitize_job_types(types);
        self.backend.get_ranges(&sanitized, start, end, asc).await
    }

    /// Return the jobs that are in the given states with pagination.
    ///
    /// `types` are state names. An empty slice returns jobs from all states.
    pub async fn get_jobs(
        &self,
        types: &[&str],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<Job>, Error> {
        let sanitized = Self::sanitize_job_types(types);
        let records = self.backend.get_jobs(&sanitized, start, end, asc).await?;
        Ok(records
            .into_iter()
            .map(|record| self.job_from_record(record))
            .collect())
    }

    /// Return jobs in the `waiting` (and `paused`) state.
    pub async fn get_waiting(&self, start: i64, end: i64) -> Result<Vec<Job>, Error> {
        self.get_jobs(&["waiting"], start, end, true).await
    }

    /// Return jobs in the `waiting-children` state (parents with pending children).
    pub async fn get_waiting_children(&self, start: i64, end: i64) -> Result<Vec<Job>, Error> {
        self.get_jobs(&["waiting-children"], start, end, true).await
    }

    /// Return jobs in the `active` state.
    pub async fn get_active(&self, start: i64, end: i64) -> Result<Vec<Job>, Error> {
        self.get_jobs(&["active"], start, end, true).await
    }

    /// Return jobs in the `delayed` state.
    pub async fn get_delayed(&self, start: i64, end: i64) -> Result<Vec<Job>, Error> {
        self.get_jobs(&["delayed"], start, end, true).await
    }

    /// Return jobs in the `prioritized` state.
    pub async fn get_prioritized(&self, start: i64, end: i64) -> Result<Vec<Job>, Error> {
        self.get_jobs(&["prioritized"], start, end, true).await
    }

    /// Return jobs in the `completed` state.
    pub async fn get_completed(&self, start: i64, end: i64) -> Result<Vec<Job>, Error> {
        self.get_jobs(&["completed"], start, end, false).await
    }

    /// Return jobs in the `failed` state.
    pub async fn get_failed(&self, start: i64, end: i64) -> Result<Vec<Job>, Error> {
        self.get_jobs(&["failed"], start, end, false).await
    }

    /// Return the job counts for each provided type, keyed by type name.
    ///
    /// An empty `types` slice returns counts for every queryable state.
    pub async fn get_job_counts_by_types(
        &self,
        types: &[&str],
    ) -> Result<HashMap<String, u64>, Error> {
        let sanitized = Self::sanitize_job_types(types);
        let counts = self.backend.get_counts(&sanitized).await?;

        let mut map = HashMap::new();
        for (i, t) in sanitized.iter().enumerate() {
            map.insert(t.clone(), counts.get(i).copied().unwrap_or(0));
        }
        Ok(map)
    }

    /// Return the total number of jobs across the provided types.
    pub async fn get_job_count_by_types(&self, types: &[&str]) -> Result<u64, Error> {
        let map = self.get_job_counts_by_types(types).await?;
        Ok(map.values().sum())
    }

    /// Return job counts by state, invoking `recorder` once per `(state, count)`.
    ///
    /// Mirrors Node.js `Queue.recordJobCountsMetric`, which records gauge
    /// metrics when telemetry is configured. The Rust port has no built-in
    /// telemetry subsystem, so the optional `recorder` closure is the
    /// integration point: pass `None` to simply retrieve the counts, or supply
    /// a closure to forward each state's count to your metrics backend.
    pub async fn record_job_counts_metric(
        &self,
        types: &[&str],
        recorder: Option<JobCountRecorder<'_>>,
    ) -> Result<HashMap<String, u64>, Error> {
        let counts = self.get_job_counts_by_types(types).await?;
        if let Some(record) = recorder {
            for (state, count) in &counts {
                record(state, *count);
            }
        }
        Ok(counts)
    }

    /// Return the number of jobs waiting to be processed: this sums `waiting`,
    /// `paused`, `delayed`, `prioritized` and `waiting-children`.
    pub async fn count(&self) -> Result<u64, Error> {
        self.get_job_count_by_types(&[
            "waiting",
            "paused",
            "delayed",
            "prioritized",
            "waiting-children",
        ])
        .await
    }

    /// Return the number of jobs per priority for the provided priorities.
    ///
    /// Priorities are de-duplicated. The returned map is keyed by priority value.
    pub async fn get_counts_per_priority(
        &self,
        priorities: &[u64],
    ) -> Result<HashMap<u64, u64>, Error> {
        // De-duplicate while preserving order.
        let mut unique: Vec<u64> = Vec::new();
        let mut seen: std::collections::HashSet<u64> = std::collections::HashSet::new();
        for p in priorities {
            if seen.insert(*p) {
                unique.push(*p);
            }
        }

        let requested: Vec<u32> = unique
            .iter()
            .map(|p| u32::try_from(*p).unwrap_or(u32::MAX))
            .collect();
        let counts = self.backend.get_counts_per_priority(&requested).await?;

        let mut map = HashMap::new();
        for (i, p) in unique.iter().enumerate() {
            map.insert(*p, counts.get(i).copied().unwrap_or(0));
        }
        Ok(map)
    }

    /// Return the number of jobs in the `completed` state.
    pub async fn get_completed_count(&self) -> Result<u64, Error> {
        self.get_job_count_by_types(&["completed"]).await
    }

    /// Return the number of jobs in the `failed` state.
    pub async fn get_failed_count(&self) -> Result<u64, Error> {
        self.get_job_count_by_types(&["failed"]).await
    }

    /// Return the number of jobs in the `delayed` state.
    pub async fn get_delayed_count(&self) -> Result<u64, Error> {
        self.get_job_count_by_types(&["delayed"]).await
    }

    /// Return the number of jobs in the `active` state.
    pub async fn get_active_count(&self) -> Result<u64, Error> {
        self.get_job_count_by_types(&["active"]).await
    }

    /// Return the number of jobs in the `prioritized` state.
    pub async fn get_prioritized_count(&self) -> Result<u64, Error> {
        self.get_job_count_by_types(&["prioritized"]).await
    }

    /// Return the number of jobs in the `waiting` (and `paused`) state.
    pub async fn get_waiting_count(&self) -> Result<u64, Error> {
        self.get_job_count_by_types(&["waiting"]).await
    }

    /// Return the number of jobs in the `waiting-children` state.
    pub async fn get_waiting_children_count(&self) -> Result<u64, Error> {
        self.get_job_count_by_types(&["waiting-children"]).await
    }

    /// Return the list of workers currently connected to this queue.
    ///
    /// Workers register themselves by naming their blocking connection; this
    /// method reads the connection list of the backend (`CLIENT LIST` on Redis)
    /// and returns the parsed info maps for clients whose name matches this
    /// queue. Each map's `name` field is set to the queue name and the original
    /// client name is preserved in `rawname` (mirroring Node.js
    /// `Queue.getWorkers`).
    ///
    /// On a Redis Cluster, `CLIENT LIST` is run on every primary node and the
    /// node reporting the most workers is used, since each worker names its
    /// connection on every node.
    ///
    /// Note: some managed Redis providers (e.g. GCP Memorystore) do not support
    /// `CLIENT SETNAME`/`CLIENT LIST`, in which case this returns an empty list.
    pub async fn get_workers(&self) -> Result<Vec<HashMap<String, String>>, Error> {
        let lists = match self.backend.get_client_list().await {
            Ok(lists) => lists,
            Err(err) => {
                debug!(error = %err, "client list unavailable; returning empty worker list");
                return Ok(Vec::new());
            }
        };

        let unnamed = self.backend.client_name("");
        let named_prefix = self.backend.client_name(":w:");
        Ok(lists
            .iter()
            .map(|list| parse_client_list(list, &self.name, &unnamed, &named_prefix))
            .max_by_key(Vec::len)
            .unwrap_or_default())
    }

    /// Return the number of workers currently connected to this queue.
    pub async fn get_workers_count(&self) -> Result<usize, Error> {
        Ok(self.get_workers().await?.len())
    }

    /// Return the queue's public metadata (read from the queue metadata).
    ///
    /// Well-known numeric/boolean fields (`concurrency`, `max`, `duration`,
    /// `opts.maxLenEvents`, `paused`) are parsed into typed fields; any other
    /// entries are preserved in [`QueueMeta::other`]. Mirrors Node.js
    /// `Queue.getMeta`.
    pub async fn get_meta(&self) -> Result<QueueMeta, Error> {
        let config = self.backend.get_queue_meta().await?;

        let mut meta = QueueMeta::default();
        for (key, value) in config {
            match key.as_str() {
                "concurrency" => meta.concurrency = value.parse().ok(),
                "max" => meta.max = value.parse().ok(),
                "duration" => meta.duration = value.parse().ok(),
                "opts.maxLenEvents" => meta.max_len_events = value.parse().ok(),
                "paused" => meta.paused = value == "1",
                _ => {
                    meta.other.insert(key, value);
                }
            }
        }

        Ok(meta)
    }

    /// Return the library version string stored in the queue metadata.
    ///
    /// The Rust port records `bullmq-official:<version>` under the `library` field
    /// when the queue is created. Returns `None` if the field is unset.
    pub async fn get_version(&self) -> Result<Option<String>, Error> {
        self.backend.get_queue_meta_field("library").await
    }

    /// Return `true` when the number of active jobs has reached the queue's
    /// global concurrency limit. Returns `false` when no global concurrency is
    /// configured. Mirrors Node.js `Queue.isMaxed`.
    pub async fn is_maxed(&self) -> Result<bool, Error> {
        self.backend.is_maxed().await
    }

    /// Export the queue's job counts and totals in the Prometheus text
    /// exposition format.
    ///
    /// Emits a `bullmq_job_count` gauge per job state plus
    /// `bullmq_job_completed_total` / `bullmq_job_failed_total` counters sourced
    /// from the time-series metrics. `global_labels` are appended (in order) as
    /// extra labels on every series; pass `&[]` for none. Mirrors Node.js
    /// `Queue.exportPrometheusMetrics`.
    pub async fn export_prometheus_metrics(
        &self,
        global_labels: &[(&str, &str)],
    ) -> Result<String, Error> {
        let counts = self.get_job_counts().await?;
        let mut metrics: Vec<String> = Vec::new();

        metrics.push("# HELP bullmq_job_count Number of jobs in the queue by state".to_string());
        metrics.push("# TYPE bullmq_job_count gauge".to_string());

        let escaped_queue = escape_prometheus_label_value(&self.name);
        let variables: String = global_labels
            .iter()
            .map(|(k, v)| format!(", {}=\"{}\"", k, escape_prometheus_label_value(v)))
            .collect();

        let states: [(&str, u64); 8] = [
            ("active", counts.active),
            ("completed", counts.completed),
            ("delayed", counts.delayed),
            ("failed", counts.failed),
            ("paused", counts.paused),
            ("prioritized", counts.prioritized),
            ("waiting", counts.waiting),
            ("waiting-children", counts.waiting_children),
        ];
        for (state, count) in states {
            metrics.push(format!(
                "bullmq_job_count{{queue=\"{escaped_queue}\", state=\"{state}\"{variables}}} {count}"
            ));
        }

        let completed_metrics = self.get_metrics("completed", 0, -1).await?;
        let failed_metrics = self.get_metrics("failed", 0, -1).await?;

        metrics
            .push("# HELP bullmq_job_completed_total Total number of completed jobs".to_string());
        metrics.push("# TYPE bullmq_job_completed_total counter".to_string());
        metrics.push(format!(
            "bullmq_job_completed_total{{queue=\"{escaped_queue}\"{variables}}} {}",
            completed_metrics.meta.count
        ));

        metrics.push("# HELP bullmq_job_failed_total Total number of failed jobs".to_string());
        metrics.push("# TYPE bullmq_job_failed_total counter".to_string());
        metrics.push(format!(
            "bullmq_job_failed_total{{queue=\"{escaped_queue}\"{variables}}} {}",
            failed_metrics.meta.count
        ));

        Ok(metrics.join("\n"))
    }

    /// Return the time-series metrics for the queue.
    ///
    /// `metric_type` must be `"completed"` or `"failed"`. Metrics are recorded
    /// per minute by workers configured with the `metrics` option. `start`/`end`
    /// are zero-based indices into the data points where `0` is the newest.
    pub async fn get_metrics(
        &self,
        metric_type: &str,
        start: i64,
        end: i64,
    ) -> Result<crate::types::Metrics, Error> {
        // Node.js restricts the metric type to `completed`/`failed` at the type
        // level; in Rust we validate at runtime so an invalid name returns an
        // error instead of silently reading non-existent data and returning
        // empty metrics.
        let state = match metric_type {
            "completed" => JobState::Completed,
            "failed" => JobState::Failed,
            _ => {
                return Err(Error::InvalidConfig(format!(
                    "metric type must be \"completed\" or \"failed\", got \"{}\"",
                    metric_type
                )))
            }
        };
        self.backend.get_metrics(state, start, end).await
    }

    /// Return dependencies of a parent job with pagination.
    ///
    /// Mirrors Node.js `Queue.getDependencies(parentId, type, start, end)`:
    ///
    /// - `dependency_type`: `"pending"` (children still pending) or
    ///   `"processed"` (children that completed)
    /// - `start` / `end`: zero-based inclusive range (`-1` means all)
    ///
    /// Returns dependency items, fetched child jobs and total number of
    /// dependency entries.
    pub async fn get_dependencies(
        &self,
        parent_id: &str,
        dependency_type: &str,
        start: i64,
        end: i64,
    ) -> Result<QueueDependencies, Error> {
        let processed = match dependency_type {
            "processed" => true,
            "pending" => false,
            other => {
                return Err(Error::InvalidConfig(format!(
                    "invalid dependency type: {other} (expected 'processed' or 'pending')"
                )))
            }
        };

        let counts = self.backend.get_dependency_counts(parent_id).await?;
        let total = if processed {
            counts.processed
        } else {
            counts.unprocessed
        };

        let skip = usize::try_from(start.max(0)).unwrap_or(usize::MAX);
        let page_size = if end >= 0 {
            if end < start {
                0
            } else {
                usize::try_from(end.saturating_sub(start).saturating_add(1)).unwrap_or(usize::MAX)
            }
        } else {
            usize::MAX
        };
        let wanted = skip.saturating_add(page_size);

        // Scan the collection page by page until the requested window is
        // covered. Each page is sorted so the window is stable across calls.
        let mut entries: Vec<(String, Option<String>)> = Vec::new();
        let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();
        let mut cursor = 0;
        while page_size > 0 && entries.len() < wanted {
            let page = DependencyPage {
                cursor,
                count: DEPENDENCY_PAGE_SIZE,
            };
            let opts = if processed {
                DependenciesOptions {
                    processed: Some(page),
                    ..Default::default()
                }
            } else {
                DependenciesOptions {
                    unprocessed: Some(page),
                    ..Default::default()
                }
            };
            let deps = self
                .backend
                .get_dependencies(parent_id, Some(&opts))
                .await?;

            let mut batch: Vec<(String, Option<String>)> = if processed {
                deps.processed
                    .unwrap_or_default()
                    .into_iter()
                    .map(|(key, value)| (key, Some(value)))
                    .collect()
            } else {
                deps.unprocessed
                    .unwrap_or_default()
                    .into_iter()
                    .map(|key| (key, None))
                    .collect()
            };
            batch.sort();
            for entry in batch {
                if seen.insert(entry.0.clone()) {
                    entries.push(entry);
                }
            }

            cursor = if processed {
                deps.next_processed_cursor
            } else {
                deps.next_unprocessed_cursor
            };
            if cursor == 0 {
                break;
            }
        }

        let own_qualified_name = self.backend.qualified_name();
        let mut items = Vec::new();
        let mut children: Vec<(String, String)> = Vec::new();
        for (key, value) in entries.into_iter().skip(skip).take(page_size) {
            let item = match value {
                Some(raw) => match serde_json::from_str::<serde_json::Value>(&raw) {
                    Ok(v) => DependencyItem {
                        id: key.clone(),
                        v: Some(v),
                        err: None,
                    },
                    Err(err) => DependencyItem {
                        id: key.clone(),
                        v: None,
                        err: Some(err.to_string()),
                    },
                },
                None => DependencyItem {
                    id: key.clone(),
                    v: None,
                    err: None,
                },
            };
            items.push(item);

            let Some((child_queue, child_id)) = split_child_key(&own_qualified_name, &key) else {
                continue;
            };
            children.push((child_queue, child_id));
        }

        // Hydrate the children concurrently, in order, rather than awaiting one
        // datastore round trip per child.
        let hydrated: Vec<Result<Job, Error>> = futures::stream::iter(children)
            .map(|(child_queue, child_id)| async move {
                let child_backend = self.backend.for_queue(&child_queue)?;
                // A completed child may already have been deleted by
                // `removeOnComplete` while its key and return value remain in
                // the parent's processed collection. Keep the entry and build a
                // default job from the key to preserve the one-job-per-item
                // ordering used by the Node.js implementation.
                let record = child_backend
                    .get_job(&child_id)
                    .await?
                    .unwrap_or_else(|| JobRecord::from_redis_hash(&child_id, &HashMap::new()));
                let mut job = Job::from_record(record);
                job.set_context(self.make_script_context_for(child_backend));
                Ok(job)
            })
            .buffered(DEPENDENCY_HYDRATION_CONCURRENCY)
            .collect()
            .await;
        let jobs = hydrated.into_iter().collect::<Result<Vec<Job>, Error>>()?;

        Ok(QueueDependencies { items, jobs, total })
    }

    /// Get return values of all completed children of a parent job.
    pub async fn get_children_values(
        &self,
        job_id: &str,
    ) -> Result<HashMap<String, serde_json::Value>, Error> {
        let values = self.backend.get_processed_children_values(job_id).await?;
        Ok(parse_json_values(values))
    }

    /// Get failure values of children that failed with ignoreDependencyOnFailure.
    pub async fn get_failed_children_values(
        &self,
        job_id: &str,
    ) -> Result<HashMap<String, String>, Error> {
        self.backend.get_ignored_children_failures(job_id).await
    }

    /// Get counts of dependencies for a parent job.
    pub async fn get_dependencies_count(&self, job_id: &str) -> Result<DependenciesCount, Error> {
        self.backend.get_dependency_counts(job_id).await
    }

    /// Get unprocessed dependencies (children still pending).
    pub async fn get_unprocessed_dependencies(&self, job_id: &str) -> Result<Vec<String>, Error> {
        collect_unprocessed_dependencies(self.backend.as_ref(), job_id).await
    }

    /// Remove a child's dependency from its parent.
    ///
    /// `job_id` - the child job ID
    /// `parent_key` - the fully qualified parent key (`prefix:queue:parentId` on Redis)
    ///
    /// Returns `true` if the dependency was broken, `false` otherwise.
    pub async fn remove_child_dependency(
        &self,
        job_id: &str,
        parent_key: &str,
    ) -> Result<bool, Error> {
        self.backend
            .remove_child_dependency(job_id, parent_key)
            .await
    }

    /// Get the state of a specific job.
    pub async fn get_job_state(&self, job_id: &str) -> Result<JobState, Error> {
        self.backend.get_state(job_id).await
    }

    /// Remove a job by its ID, together with all of its dependencies.
    ///
    /// This mirrors the semantics of the Node.js `Queue#remove`, where the
    /// numeric result `1`/`0` is represented here as a `bool`:
    ///
    /// - `Ok(true)` — the job was removed. This is also returned when the job
    ///   no longer exists (for example, it never existed or was already
    ///   auto-removed when it finished), because there is nothing left to
    ///   remove.
    /// - `Ok(false)` — the job could not be removed because it, or one of its
    ///   dependencies, is locked (typically because it is being processed by a
    ///   worker). This is a normal outcome, not an error.
    /// - `Err(_)` — the removal could not be attempted, for example because the
    ///   job belongs to a job scheduler (which must be removed via
    ///   [`Queue::remove_job_scheduler`]), or because of an underlying
    ///   backend failure.
    pub async fn remove(&self, job_id: &str) -> Result<bool, Error> {
        self.backend.remove(job_id, true).await
    }

    /// Remove a job without removing its children.
    ///
    /// Children remain in their queues and lose their parent reference. The
    /// return value follows the same semantics as [`Queue::remove`].
    pub async fn remove_without_children(&self, job_id: &str) -> Result<bool, Error> {
        self.backend.remove(job_id, false).await
    }

    /// Remove all unprocessed children of a job.
    ///
    /// This removes children that are still pending (not yet completed/failed).
    /// Active children are skipped.
    pub async fn remove_unprocessed_children(&self, job_id: &str) -> Result<(), Error> {
        self.backend.remove_unprocessed_children(job_id).await
    }

    /// Clean jobs from a specific state (completed, failed, etc.).
    ///
    /// `grace` - Only remove jobs older than this many milliseconds.
    /// `limit` - Maximum number of jobs to remove (0 = unlimited).
    /// `state` - Which state to clean ("completed", "failed", "wait", "active", "delayed", "prioritized"; "paused" on Redis only).
    ///
    /// Returns the IDs of removed jobs.
    pub async fn clean(&self, grace: u64, limit: u32, state: &str) -> Result<Vec<String>, Error> {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis() as u64;
        let timestamp = now.saturating_sub(grace);

        // Normalize "waiting" to "wait"
        let job_state = match if state == "waiting" { "wait" } else { state } {
            "completed" => JobState::Completed,
            "failed" => JobState::Failed,
            "wait" => JobState::Waiting,
            "active" => JobState::Active,
            "delayed" => JobState::Delayed,
            "prioritized" => JobState::Prioritized,
            // The paused list has no portable meaning: Redis only.
            "paused" => {
                return match self.redis() {
                    Some(redis) => {
                        redis
                            .clean_jobs_by_name("paused", timestamp, limit as u64)
                            .await
                    }
                    None => Err(Error::InvalidConfig(
                        "cleaning the paused state is only supported by the Redis backend"
                            .to_string(),
                    )),
                };
            }
            _ => return Err(Error::InvalidConfig(format!("invalid state: {}", state))),
        };

        self.backend
            .clean_jobs(job_state, timestamp, limit as u64)
            .await
    }

    /// Drain the queue (remove all waiting and delayed jobs).
    pub async fn drain(&self, delayed: bool) -> Result<(), Error> {
        self.backend.drain(delayed).await?;
        debug!(delayed, "queue drained");
        Ok(())
    }

    /// Retry all failed (or completed) jobs, moving them back to wait.
    ///
    /// - `state`: "failed" or "completed" (default: "failed")
    /// - `count`: max jobs to move per batch (default: 1000)
    /// - `timestamp`: only retry jobs finished before this timestamp in ms (default: now)
    pub async fn retry_jobs(
        &self,
        state: &str,
        count: u32,
        timestamp: Option<u64>,
    ) -> Result<(), Error> {
        let job_state = match state {
            "failed" => JobState::Failed,
            "completed" => JobState::Completed,
            other => {
                return Err(Error::InvalidConfig(format!(
                    "only completed or failed jobs can be retried, got {other}"
                )))
            }
        };
        let ts = timestamp.unwrap_or_else(|| {
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_millis() as u64
        });

        while self
            .backend
            .retry_finished_jobs(job_state, count as u64, ts)
            .await?
            > 0
        {}

        debug!(state, "retry_jobs completed");
        Ok(())
    }

    /// Promote all delayed jobs to waiting.
    ///
    /// - `count`: max jobs to promote per batch (default: 1000)
    pub async fn promote_jobs(&self, count: u32) -> Result<(), Error> {
        while self.backend.promote_jobs(count as u64).await? > 0 {}

        debug!("promote_jobs completed");
        Ok(())
    }

    /// Override the rate limit to be active for the next jobs.
    ///
    /// Rate limits the whole queue for the given TTL, preventing any new jobs
    /// from being processed until it expires.
    pub async fn rate_limit(&self, expire_time_ms: u64) -> Result<(), Error> {
        self.backend.set_rate_limit(expire_time_ms).await
    }

    /// Remove the rate limit, allowing processing to resume immediately.
    pub async fn remove_rate_limit_key(&self) -> Result<bool, Error> {
        self.backend.remove_rate_limit().await
    }

    /// Set global concurrency limit (stored in the queue metadata).
    /// Limits the total number of active jobs across all workers for this queue.
    pub async fn set_global_concurrency(&self, concurrency: u64) -> Result<(), Error> {
        self.backend
            .set_queue_meta(&[("concurrency".to_string(), concurrency.to_string())])
            .await
    }

    /// Remove global concurrency limit from the queue metadata.
    pub async fn remove_global_concurrency(&self) -> Result<(), Error> {
        self.backend
            .remove_queue_meta_fields(&["concurrency"])
            .await
    }

    /// Set global rate limit (stored in the queue metadata).
    pub async fn set_global_rate_limit(&self, max: u64, duration: u64) -> Result<(), Error> {
        self.backend
            .set_queue_meta(&[
                ("max".to_string(), max.to_string()),
                ("duration".to_string(), duration.to_string()),
            ])
            .await
    }

    /// Remove global rate limit values from the queue metadata.
    pub async fn remove_global_rate_limit(&self) -> Result<(), Error> {
        self.backend
            .remove_queue_meta_fields(&["max", "duration"])
            .await
    }

    /// Return the time-to-live (in ms) for the rate-limited key.
    ///
    /// `max_jobs` is the maximum number of jobs considered in the rate-limit
    /// state. When `None`, the remaining TTL is returned without checking
    /// whether the max is exceeded. Returns `0` when not rate limited and
    /// `-2`/`-1` mirror Redis `PTTL` semantics (no key / no expiry).
    pub async fn get_rate_limit_ttl(&self, max_jobs: Option<u64>) -> Result<i64, Error> {
        self.backend.get_rate_limit_ttl(max_jobs.unwrap_or(0)).await
    }

    /// Return the global concurrency value, or `None` when not set.
    pub async fn get_global_concurrency(&self) -> Result<Option<u64>, Error> {
        let value = self.backend.get_queue_meta_field("concurrency").await?;
        Ok(value.and_then(|v| v.parse::<u64>().ok()))
    }

    /// Return the global rate limit as `(max, duration)`, or `None` when not set.
    pub async fn get_global_rate_limit(&self) -> Result<Option<(u64, u64)>, Error> {
        let meta = self.backend.get_queue_meta().await?;
        let max = meta.get("max").and_then(|v| v.parse::<u64>().ok());
        let duration = meta.get("duration").and_then(|v| v.parse::<u64>().ok());

        match (max, duration) {
            (Some(m), Some(d)) => Ok(Some((m, d))),
            _ => Ok(None),
        }
    }

    /// Remove a deduplication key if the stored job ID matches the given one.
    ///
    /// The check and the removal are atomic.
    pub async fn remove_deduplication_key(
        &self,
        deduplication_id: &str,
        job_id: &str,
    ) -> Result<bool, Error> {
        self.backend
            .remove_deduplication_key(deduplication_id, job_id)
            .await
    }

    /// Get the job ID stored for a given deduplication ID.
    ///
    /// Returns `None` if no deduplication key exists.
    pub async fn get_deduplication_job_id(
        &self,
        deduplication_id: &str,
    ) -> Result<Option<String>, Error> {
        self.backend
            .get_deduplication_job_id(deduplication_id)
            .await
    }

    /// Get the job ID that started a debounced state.
    ///
    /// **Deprecated:** use [`Queue::get_deduplication_job_id`] instead. Provided
    /// for parity with the legacy Node.js `Queue.getDebounceJobId`.
    pub async fn get_debounce_job_id(&self, id: &str) -> Result<Option<String>, Error> {
        self.get_deduplication_job_id(id).await
    }

    /// Remove a debounce key unconditionally, returning the number of keys
    /// deleted (`0` or `1`).
    ///
    /// **Deprecated:** use [`Queue::remove_deduplication_key`] instead. Provided
    /// for parity with the legacy Node.js `Queue.removeDebounceKey`. Unlike the
    /// deduplication variant, this removes the key without checking the stored
    /// job ID.
    pub async fn remove_debounce_key(&self, id: &str) -> Result<u64, Error> {
        Ok(u64::from(self.backend.delete_deduplication_key(id).await?))
    }

    /// Get logs for a specific job.
    ///
    /// Returns the log entries and total count.
    pub async fn get_job_logs(
        &self,
        job_id: &str,
        start: isize,
        end: isize,
        asc: bool,
    ) -> Result<(Vec<String>, usize), Error> {
        let (start, end) = (start as i64, end as i64);
        if asc {
            let (logs, count) = self.backend.get_job_logs(job_id, start, end).await?;
            return Ok((logs, count as usize));
        }

        // Newest first: map the requested positions, counted from the last row,
        // onto positions counted from the first row.
        let (_, count) = self.backend.get_job_logs(job_id, 0, 0).await?;
        let total = count as i64;
        let from_start = |position: i64| {
            if position < 0 {
                total + position
            } else {
                position
            }
        };
        let first = total - 1 - from_start(end);
        let last = total - 1 - from_start(start);
        if total == 0 || last < 0 || first > last {
            return Ok((Vec::new(), count as usize));
        }

        let (mut logs, count) = self
            .backend
            .get_job_logs(job_id, first.max(0), last.min(total - 1))
            .await?;
        logs.reverse();
        Ok((logs, count as usize))
    }

    /// Trim the event stream to approximately `max_length` entries.
    pub async fn trim_events(&self, max_length: usize) -> Result<usize, Error> {
        Ok(self.backend.trim_events(max_length as u64).await? as usize)
    }

    /// Update a job's progress by id, without loading the job first.
    ///
    /// Mirrors Node.js `Queue.updateJobProgress`: sets the job's `progress` field
    /// and emits a `progress` event on the queue's event stream.
    pub async fn update_job_progress(
        &self,
        job_id: &str,
        progress: crate::types::JobProgress,
    ) -> Result<(), Error> {
        self.backend.update_progress(job_id, &progress).await
    }

    /// Obliterate the queue (remove all of its jobs and metadata).
    ///
    /// When `force` is true, automatically pauses the queue first.
    pub async fn obliterate(&self, force: bool, count: usize) -> Result<(), Error> {
        // The queue must be paused first.
        if force {
            let _ = self.pause().await;
        }

        // The backend removes up to `count` jobs per call and reports whether
        // more remain.
        while self.backend.obliterate(force, count as u64).await? > 0 {}

        debug!(force, "queue obliterated");
        Ok(())
    }

    // ── Job Scheduler Methods ────────────────────────────────────────────

    /// Create or update a job scheduler.
    ///
    /// Creates a scheduled repeating job that will run on a cron pattern or at
    /// fixed intervals. The scheduler is persisted by the backend and will create
    /// the next delayed job automatically after each execution.
    ///
    /// # Arguments
    /// - `job_scheduler_id` — Unique ID for this scheduler.
    /// - `repeat_opts` — Schedule configuration (cron pattern or every-ms).
    /// - `job_name` — Name for the created jobs (defaults to scheduler ID).
    /// - `job_data` — JSON data for the created jobs.
    /// - `job_opts` — Options for the created jobs (attempts, backoff, etc.).
    pub async fn upsert_job_scheduler(
        &self,
        job_scheduler_id: &str,
        repeat_opts: crate::job_scheduler::RepeatOptions,
        job_name: Option<&str>,
        job_data: Option<serde_json::Value>,
        job_opts: Option<JobOptions>,
    ) -> Result<Option<Job>, Error> {
        use crate::job_scheduler::next_cron_millis;

        // Validation
        if repeat_opts.pattern.is_some() && repeat_opts.every.is_some() {
            return Err(Error::InvalidConfig(
                "Both .pattern and .every options are defined; only one may be used".to_string(),
            ));
        }
        if repeat_opts.pattern.is_none() && repeat_opts.every.is_none() {
            return Err(Error::InvalidConfig(
                "Either .pattern or .every option must be defined".to_string(),
            ));
        }
        if repeat_opts.immediately == Some(true) && repeat_opts.start_date.is_some() {
            return Err(Error::InvalidConfig(
                "Both .immediately and .startDate options are defined; only one may be used"
                    .to_string(),
            ));
        }

        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis() as u64;

        // Validate end date
        if let Some(end_date) = repeat_opts.end_date {
            if end_date < now {
                return Err(Error::InvalidConfig(
                    "End date must be greater than current timestamp".to_string(),
                ));
            }
        }

        // Compute iteration count
        let iteration_count = repeat_opts.count.unwrap_or(0) + 1;
        if let Some(limit) = repeat_opts.limit {
            if iteration_count > limit {
                return Ok(None);
            }
        }

        // Compute nextMillis for cron patterns
        let next_millis: Option<u64> = if let Some(ref pattern) = repeat_opts.pattern {
            if repeat_opts.immediately == Some(true) {
                Some(now)
            } else {
                next_cron_millis(
                    pattern,
                    now,
                    repeat_opts.tz.as_deref(),
                    repeat_opts.start_date,
                )?
            }
        } else {
            // For `every`, nextMillis is not computed here — the backend handles it
            None
        };

        // We need either nextMillis or every to proceed
        if next_millis.is_none() && repeat_opts.every.is_none() {
            return Ok(None);
        }

        let effective_name = job_name.unwrap_or(job_scheduler_id);
        let effective_data = job_data.unwrap_or(serde_json::json!({}));
        let effective_opts = job_opts.unwrap_or_default();

        let offset = if repeat_opts.every.is_some() {
            repeat_opts.offset
        } else {
            None
        };
        let effective_offset = offset.unwrap_or(0);
        let next = next_millis.unwrap_or(0);

        // The job of the first iteration: the retention options propagate to
        // every iteration, together with the repeat options.
        let first_job_opts = JobOptions {
            delay: Some((next + effective_offset).saturating_sub(now)),
            timestamp: Some(now),
            job_id: Some(format!("repeat:{}:{}", job_scheduler_id, next)),
            repeat_job_key: Some(job_scheduler_id.to_string()),
            repeat: Some(RepeatJobOptions {
                pattern: repeat_opts.pattern.clone(),
                every: repeat_opts.every,
                count: Some(iteration_count),
                offset: Some(effective_offset).filter(|offset| *offset > 0),
                start_date: repeat_opts.start_date,
                end_date: repeat_opts.end_date,
                tz: repeat_opts.tz.clone(),
                limit: repeat_opts.limit,
            }),
            ..effective_opts.clone()
        };

        let scheduler = NewJobScheduler {
            id: job_scheduler_id.to_string(),
            next_millis: next,
            name: effective_name.to_string(),
            pattern: repeat_opts.pattern.clone(),
            every: repeat_opts.every,
            tz: repeat_opts.tz.clone(),
            limit: repeat_opts.limit,
            offset: repeat_opts.offset,
            start_date: repeat_opts.start_date,
            end_date: repeat_opts.end_date,
            template_data: Some(effective_data.clone()),
            template_opts: Some(effective_opts.clone()),
            job_opts: first_job_opts,
            producer_id: None,
        };

        let (job_id, _delay) = self.backend.add_job_scheduler(&scheduler).await?;

        let mut job = Job::new(effective_name, effective_data, Some(effective_opts));
        job.set_id(job_id);
        job.set_context(self.make_script_context());
        Ok(Some(job))
    }

    /// Get a job scheduler by its ID.
    pub async fn get_job_scheduler(
        &self,
        job_scheduler_id: &str,
    ) -> Result<Option<crate::job_scheduler::JobSchedulerJson>, Error> {
        self.backend.get_job_scheduler(job_scheduler_id).await
    }

    /// Get a paginated list of job schedulers.
    ///
    /// Returns schedulers ordered by next execution time.
    pub async fn get_job_schedulers(
        &self,
        start: isize,
        end: isize,
        asc: bool,
    ) -> Result<Vec<crate::job_scheduler::JobSchedulerJson>, Error> {
        let ranked = self
            .backend
            .get_job_schedulers_range(start as i64, end as i64, asc)
            .await?;

        let mut schedulers = Vec::with_capacity(ranked.len());
        for scheduler in ranked {
            if let Some(found) = self.backend.get_job_scheduler(&scheduler.id).await? {
                schedulers.push(found);
            }
        }

        Ok(schedulers)
    }

    /// Get the total number of job schedulers.
    pub async fn get_job_schedulers_count(&self) -> Result<u64, Error> {
        self.backend.get_job_schedulers_count().await
    }

    /// Remove a job scheduler by its ID.
    ///
    /// Also removes the next scheduled delayed job if one exists.
    /// Returns `true` if the scheduler was found and removed.
    pub async fn remove_job_scheduler(&self, job_scheduler_id: &str) -> Result<bool, Error> {
        self.backend.remove_job_scheduler(job_scheduler_id).await
    }

    /// Close the queue's backend.
    ///
    /// Connections owned by the backend are released; a connection supplied
    /// with [`Queue::with_connection`] is left open. A backend supplied with
    /// [`Queue::with_backend`] is closed too, so other components sharing it
    /// stop working.
    pub async fn close(&self) {
        let _ = self.backend.close().await;
    }
}

/// Split the key of a child job into the reference of its queue and its job id.
///
/// A child is identified by `{qualified_name}:{id}`, where the qualified name
/// has as many `:`-separated segments as the one of the parent's queue
/// (`{prefix}:{queue}` on Redis, the bare queue name on PostgreSQL). Prefixes
/// and queue names never contain `:`, so everything after those segments is the
/// job id, however many `:` it contains.
pub(crate) fn split_child_key(own_qualified_name: &str, key: &str) -> Option<(String, String)> {
    match own_qualified_name.matches(':').count() {
        0 => {
            let (queue, job_id) = key.split_once(':')?;
            if queue.is_empty() || job_id.is_empty() {
                return None;
            }
            Some((queue.to_string(), job_id.to_string()))
        }
        1 => {
            let split = split_qualified_job_key(key)?;
            Some((
                format!("{}:{}", split.prefix, split.queue_name),
                split.job_id,
            ))
        }
        _ => None,
    }
}

/// Fluent builder returned by [`Queue::add`].
///
/// `AddJob` implements [`IntoFuture`], so awaiting it adds the job with the
/// accumulated options. Setters are infallible and chainable; any invalid
/// configuration (or a data serialization failure) is reported when the builder
/// is awaited.
#[must_use = "an AddJob does nothing until awaited"]
pub struct AddJob<'a> {
    queue: &'a Queue,
    name: String,
    data: Result<serde_json::Value, Error>,
    opts: JobOptions,
}

impl<'a> AddJob<'a> {
    fn new<T: Serialize>(queue: &'a Queue, name: &str, data: T) -> Self {
        Self {
            queue,
            name: name.to_string(),
            data: serde_json::to_value(data).map_err(Error::from),
            opts: JobOptions::default(),
        }
    }

    /// Use `opts` as the base options, replacing anything set so far.
    ///
    /// Useful for reusing a prepared [`JobOptions`]; subsequent setters still
    /// override individual fields.
    pub fn options(mut self, opts: JobOptions) -> Self {
        self.opts = opts;
        self
    }

    /// Delay before the job becomes available for processing.
    pub fn delay(mut self, delay: Duration) -> Self {
        self.opts.delay = Some(duration_as_millis(delay));
        self
    }

    /// Job priority. Lower values are processed first; unset (or `0`) means the
    /// job is not prioritized and follows normal FIFO/LIFO ordering.
    pub fn priority(mut self, priority: u32) -> Self {
        self.opts.priority = Some(priority);
        self
    }

    /// Total number of attempts before the job permanently fails.
    pub fn attempts(mut self, attempts: u32) -> Self {
        self.opts.attempts = Some(attempts);
        self
    }

    /// Backoff strategy applied between retries.
    pub fn backoff(mut self, backoff: BackoffStrategy) -> Self {
        self.opts.backoff = Some(backoff);
        self
    }

    /// Add the job to the back of the queue (last-in-first-out ordering).
    pub fn lifo(mut self) -> Self {
        self.opts.lifo = Some(true);
        self
    }

    /// Use a custom, unique job id instead of an auto-generated one.
    pub fn job_id(mut self, id: impl Into<String>) -> Self {
        self.opts.job_id = Some(id.into());
        self
    }

    /// Completed-job retention policy.
    pub fn remove_on_complete(mut self, policy: RemoveOnFinish) -> Self {
        self.opts.remove_on_complete = Some(policy);
        self
    }

    /// Failed-job retention policy.
    pub fn remove_on_fail(mut self, policy: RemoveOnFinish) -> Self {
        self.opts.remove_on_fail = Some(policy);
        self
    }

    /// Maximum number of log entries to retain for the job.
    pub fn keep_logs(mut self, count: u32) -> Self {
        self.opts.keep_logs = Some(count);
        self
    }

    /// Attach this job to a parent job (flow / dependency chains).
    pub fn parent(mut self, parent: ParentOptions) -> Self {
        self.opts.parent = Some(parent);
        self
    }

    /// Deduplicate the job using the given options.
    pub fn deduplication(mut self, deduplication: DeduplicationOptions) -> Self {
        self.opts.deduplication = Some(deduplication);
        self
    }

    /// Reject the job if its serialized payload exceeds `bytes` UTF-8 bytes.
    pub fn size_limit(mut self, bytes: usize) -> Self {
        self.opts.size_limit = Some(bytes);
        self
    }
}

impl<'a> IntoFuture for AddJob<'a> {
    type Output = Result<Job, Error>;
    type IntoFuture = Pin<Box<dyn Future<Output = Self::Output> + Send + 'a>>;

    fn into_future(self) -> Self::IntoFuture {
        Box::pin(async move {
            let data = self.data?;
            self.queue
                .add_internal(&self.name, data, Some(self.opts))
                .await
        })
    }
}

/// A single job definition for [`Queue::add_bulk`].
///
/// Construct with [`BulkJob::new`] (or [`BulkJob::with_options`]) and, if
/// needed, attach options fluently or via [`BulkJob::options`]. `data` may be
/// any [`Serialize`] type; it is serialized internally and any failure surfaces
/// when the batch is added.
///
/// ```no_run
/// # async fn demo(queue: bullmq::Queue) -> bullmq::Result<()> {
/// use std::time::Duration;
/// use bullmq::BulkJob;
///
/// queue
///     .add_bulk(vec![
///         BulkJob::new("email", serde_json::json!({ "to": "a@example.com" })),
///         BulkJob::new("email", serde_json::json!({ "to": "b@example.com" }))
///             .delay(Duration::from_secs(60))
///             .priority(5),
///     ])
///     .await?;
/// # Ok(()) }
/// ```
#[must_use = "a BulkJob must be passed to Queue::add_bulk to have any effect"]
pub struct BulkJob {
    name: String,
    data: Result<serde_json::Value, Error>,
    opts: JobOptions,
}

impl BulkJob {
    /// Create a bulk job entry with default options.
    pub fn new<T: Serialize>(name: impl Into<String>, data: T) -> Self {
        Self {
            name: name.into(),
            data: serde_json::to_value(data).map_err(Error::from),
            opts: JobOptions::default(),
        }
    }

    /// Create a bulk job entry with explicit options.
    pub fn with_options<T: Serialize>(name: impl Into<String>, data: T, opts: JobOptions) -> Self {
        Self {
            name: name.into(),
            data: serde_json::to_value(data).map_err(Error::from),
            opts,
        }
    }

    /// Use `opts` as the options, replacing anything set so far.
    pub fn options(mut self, opts: JobOptions) -> Self {
        self.opts = opts;
        self
    }

    /// Delay before the job becomes available for processing.
    pub fn delay(mut self, delay: Duration) -> Self {
        self.opts = std::mem::take(&mut self.opts).delay(delay);
        self
    }

    /// Job priority. Lower values are processed first; unset (or `0`) means the
    /// job is not prioritized.
    pub fn priority(mut self, priority: u32) -> Self {
        self.opts = std::mem::take(&mut self.opts).priority(priority);
        self
    }

    /// Total number of attempts before the job permanently fails.
    pub fn attempts(mut self, attempts: u32) -> Self {
        self.opts = std::mem::take(&mut self.opts).attempts(attempts);
        self
    }

    /// Backoff strategy applied between retries.
    pub fn backoff(mut self, backoff: BackoffStrategy) -> Self {
        self.opts = std::mem::take(&mut self.opts).backoff(backoff);
        self
    }

    /// Add the job to the back of the queue (last-in-first-out ordering).
    pub fn lifo(mut self) -> Self {
        self.opts = std::mem::take(&mut self.opts).lifo();
        self
    }

    /// Use a custom, unique job id instead of an auto-generated one.
    pub fn job_id(mut self, id: impl Into<String>) -> Self {
        self.opts = std::mem::take(&mut self.opts).job_id(id);
        self
    }

    /// Attach this job to a parent job (flow / dependency chains).
    pub fn parent(mut self, parent: ParentOptions) -> Self {
        self.opts = std::mem::take(&mut self.opts).parent(parent);
        self
    }

    /// Deduplicate the job using the given options.
    pub fn deduplication(mut self, deduplication: DeduplicationOptions) -> Self {
        self.opts = std::mem::take(&mut self.opts).deduplication(deduplication);
        self
    }

    /// Reject the job if its serialized payload exceeds `bytes` UTF-8 bytes.
    pub fn size_limit(mut self, bytes: usize) -> Self {
        self.opts = std::mem::take(&mut self.opts).size_limit(bytes);
        self
    }
}

/// Convert a [`Duration`] to whole milliseconds, saturating at [`u64::MAX`].
fn duration_as_millis(duration: Duration) -> u64 {
    u64::try_from(duration.as_millis()).unwrap_or(u64::MAX)
}

/// A `<prefix>:<queueName>:<jobId>` split of a qualified job key.
#[derive(Debug, Clone, PartialEq, Eq)]
struct SplitJobKey {
    prefix: String,
    queue_name: String,
    job_id: String,
}

impl SplitJobKey {
    /// Build a split, rejecting the empty prefixes, queue names and job ids
    /// that a malformed key produces.
    fn new(prefix: &str, queue_name: &str, job_id: &str) -> Option<Self> {
        if prefix.is_empty() || queue_name.is_empty() || job_id.is_empty() {
            return None;
        }
        Some(Self {
            prefix: prefix.to_string(),
            queue_name: queue_name.to_string(),
            job_id: job_id.to_string(),
        })
    }
}

/// Split a qualified job key into `{prefix}:{queueName}:{jobId}`.
///
/// Prefixes and queue names are validated to be non-empty and free of `:`
/// (see `validate_prefix` and `validate_queue_name`), so the first two
/// separators delimit them and everything that follows is the job id — however
/// many `:` it contains, as legacy repeatable ids do. This holds for children
/// stored under a prefix other than the parent queue's, since the boundary is
/// derived from the key alone rather than from the parent's prefix.
fn split_qualified_job_key(key: &str) -> Option<SplitJobKey> {
    let (prefix, rest) = key.split_once(':')?;
    let (queue_name, job_id) = rest.split_once(':')?;
    SplitJobKey::new(prefix, queue_name, job_id)
}

/// Escape a Prometheus label value (`\`, `"`, and newlines).
///
/// Mirrors Node.js `escapePrometheusLabelValue`.
fn escape_prometheus_label_value(value: &str) -> String {
    value
        .replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('\n', "\\n")
}

/// Stands for a space in a client name inside a `CLIENT LIST` line. Redis
/// client names never hold spaces, and PostgreSQL replaces control characters in
/// an `application_name`, so no real name carries it.
pub(crate) const SPACE_IN_NAME: char = '\u{1}';

fn escape_client_name_spaces(name: &str) -> String {
    name.replace(' ', &SPACE_IN_NAME.to_string())
}

/// Parse the output of Redis `CLIENT LIST` and return the info maps for clients
/// belonging to this queue.
/// Mirrors Node.js `QueueGetters.parseClientList`: each line is a space-
/// separated set of `key=value` pairs. A client matches when its `name` equals
/// `unnamed` (an unnamed worker) or starts with `named_prefix` (a named worker,
/// `{clientName}:w:`). For matches, `name` is replaced with the queue name and
/// the raw client name is kept under `rawname`.
fn parse_client_list(
    list: &str,
    queue_name: &str,
    unnamed: &str,
    named_prefix: &str,
) -> Vec<HashMap<String, String>> {
    let mut clients = Vec::new();
    // A backend whose client names can hold spaces (PostgreSQL) reports each
    // one as `SPACE_IN_NAME`, so it survives the split on spaces below.
    let unnamed = escape_client_name_spaces(unnamed);
    let named_prefix = escape_client_name_spaces(named_prefix);

    for line in list.split(['\r', '\n']).filter(|l| !l.is_empty()) {
        let mut client: HashMap<String, String> = HashMap::new();
        for key_value in line.split(' ') {
            if let Some(idx) = key_value.find('=') {
                let key = &key_value[..idx];
                let value = &key_value[idx + 1..];
                client.insert(key.to_string(), value.to_string());
            }
        }

        let name = client.get("name").cloned().unwrap_or_default();
        if !name.is_empty() && (name == unnamed || name.starts_with(&named_prefix)) {
            client.insert("name".to_string(), queue_name.to_string());
            client.insert("rawname".to_string(), name.replace(SPACE_IN_NAME, " "));
            clients.push(client);
        }
    }

    clients
}

#[cfg(test)]
mod client_list_tests {
    use super::parse_client_list;

    #[test]
    fn matches_unnamed_and_named_workers() {
        let unnamed = "bull:dGVzdA==";
        let named_prefix = "bull:dGVzdA==:w:";
        let list = format!(
            "id=1 addr=127.0.0.1:1 name={unnamed} age=5\n\
             id=2 addr=127.0.0.1:2 name={named_prefix}alpha age=3\n\
             id=3 addr=127.0.0.1:3 name=bull:b3RoZXI= age=1\n\
             id=4 addr=127.0.0.1:4 name= age=1\n"
        );

        let clients = parse_client_list(&list, "test", unnamed, named_prefix);
        assert_eq!(clients.len(), 2);
        assert_eq!(clients[0].get("name"), Some(&"test".to_string()));
        assert_eq!(clients[0].get("rawname"), Some(&unnamed.to_string()));
        assert_eq!(
            clients[1].get("rawname"),
            Some(&format!("{named_prefix}alpha"))
        );
        assert_eq!(clients[1].get("name"), Some(&"test".to_string()));
    }

    #[test]
    fn matches_names_with_spaces() {
        let sp = super::SPACE_IN_NAME;
        let list = format!("name=email{sp}jobs:w:alpha\nname=email:w:beta\n");
        let clients = parse_client_list(&list, "email jobs", "email jobs", "email jobs:w:");
        assert_eq!(clients.len(), 1);
        assert_eq!(
            clients[0].get("rawname"),
            Some(&"email jobs:w:alpha".to_string())
        );
        assert_eq!(clients[0].get("name"), Some(&"email jobs".to_string()));

        let clients = parse_client_list(&list, "email", "email", "email:w:");
        assert_eq!(clients.len(), 1);
        assert_eq!(clients[0].get("rawname"), Some(&"email:w:beta".to_string()));
    }

    #[test]
    fn returns_empty_when_no_match() {
        let list = "id=1 addr=127.0.0.1:1 name=other age=5\n";
        let clients = parse_client_list(list, "test", "bull:dGVzdA==", "bull:dGVzdA==:w:");
        assert!(clients.is_empty());
    }
}

#[cfg(test)]
mod prometheus_tests {
    use super::escape_prometheus_label_value;

    #[test]
    fn escapes_special_characters() {
        assert_eq!(escape_prometheus_label_value("plain"), "plain");
        assert_eq!(escape_prometheus_label_value("a\\b"), "a\\\\b");
        assert_eq!(escape_prometheus_label_value("a\"b"), "a\\\"b");
        assert_eq!(escape_prometheus_label_value("a\nb"), "a\\nb");
    }
}

#[cfg(test)]
mod dependency_key_tests {
    use super::{split_child_key, split_qualified_job_key, SplitJobKey};

    fn split(prefix: &str, queue_name: &str, job_id: &str) -> Option<SplitJobKey> {
        SplitJobKey::new(prefix, queue_name, job_id)
    }

    #[test]
    fn splits_plain_keys() {
        assert_eq!(
            split_qualified_job_key("bull:queue:1"),
            split("bull", "queue", "1")
        );
    }

    #[test]
    fn preserves_colons_in_custom_job_ids() {
        // Prefixes and queue names cannot contain `:`, so everything after the
        // second separator belongs to the id — no stored `opts.jobId` or Redis
        // probe is needed to find the boundary.
        assert_eq!(
            split_qualified_job_key("bull:queue:repeat:sched:1700000000000"),
            split("bull", "queue", "repeat:sched:1700000000000")
        );
        assert_eq!(
            split_qualified_job_key("bull:queue:a:b:c:d"),
            split("bull", "queue", "a:b:c:d")
        );
    }

    #[test]
    fn splits_children_stored_under_a_foreign_prefix() {
        // The boundary comes from the key itself, so a child living under a
        // prefix other than the parent queue's resolves correctly, colon id or
        // not.
        assert_eq!(
            split_qualified_job_key("tenant:child:1"),
            split("tenant", "child", "1")
        );
        assert_eq!(
            split_qualified_job_key("tenant:child:repeat:sched:1"),
            split("tenant", "child", "repeat:sched:1")
        );
    }

    #[test]
    fn rejects_keys_without_a_prefix_queue_name_or_job_id() {
        assert_eq!(split_qualified_job_key(":queue:1"), None);
        assert_eq!(split_qualified_job_key("bull::1"), None);
        assert_eq!(split_qualified_job_key("bull:queue:"), None);
        assert_eq!(split_qualified_job_key("queue:1"), None);
    }

    #[test]
    fn child_keys_follow_the_shape_of_the_qualified_queue_name() {
        // Redis: `{prefix}:{queue}:{id}`, whatever the prefix of the child.
        assert_eq!(
            split_child_key("bull:parent", "tenant:child:repeat:sched:1"),
            Some(("tenant:child".to_string(), "repeat:sched:1".to_string()))
        );
        // PostgreSQL: `{queue}:{id}`.
        assert_eq!(
            split_child_key("parent", "child:42"),
            Some(("child".to_string(), "42".to_string()))
        );
        assert_eq!(split_child_key("parent", "child:"), None);
        assert_eq!(split_child_key("bull:parent", "child:1"), None);
    }
}
