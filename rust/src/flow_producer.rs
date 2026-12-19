//! FlowProducer — atomically add trees of dependent jobs (flows).
//!
//! A flow is a tree-like structure where children jobs are processed before
//! their parent. When all children complete, the parent becomes processable.

use serde::Serialize;
use std::collections::HashMap;
use std::sync::Arc;
use tracing::{debug, instrument};
use uuid::Uuid;

use crate::backend::{
    Backend, BackendFactory, BackendOptions, DependenciesOptions, DependencyPage, FlowEntry,
    NewJob, SharedBackend,
};
use crate::error::Error;
use crate::job::{Job, ScriptContext};
use crate::keys::{validate_custom_job_id, validate_prefix, validate_queue_name, QueueKeys};
use crate::options::{JobOptions, ParentOptions};
use crate::queue::split_child_key;
use crate::redis_backend::{RedisBackend, RedisBackendFactory};
use crate::redis_connection::RedisConnection;

/// The default key prefix.
const DEFAULT_PREFIX: &str = "bull";

/// The queue name of the backend a flow producer is built with: a flow names its
/// own queues, so the backend only serves as the namespace to reach them from.
const FLOW_PRODUCER_QUEUE: &str = "__flow_producer__";

/// Describes a job to add as part of a flow.
#[derive(Debug, Clone)]
pub struct FlowJob {
    /// Job name.
    pub name: String,
    /// Queue this job belongs to.
    pub queue_name: String,
    /// Job data payload.
    pub data: serde_json::Value,
    /// Job options.
    pub opts: Option<JobOptions>,
    /// Optional prefix override (defaults to FlowProducer's prefix).
    pub prefix: Option<String>,
    /// Child jobs that must complete before this job is processed.
    pub children: Option<Vec<FlowJob>>,
}

impl FlowJob {
    /// Create a flow job named `name` for `queue_name` with the given `data`.
    ///
    /// `data` may be any [`Serialize`] type (your own struct, a
    /// [`serde_json::Value`], …); it is serialized to JSON internally. Use
    /// [`FlowJob::options`] and [`FlowJob::add_child`] to configure it.
    ///
    /// ```
    /// use bullmq::FlowJob;
    ///
    /// let flow = FlowJob::new("parent", "emails", serde_json::json!({}))?
    ///     .add_child(FlowJob::new("child", "images", serde_json::json!({ "id": 1 }))?);
    /// assert_eq!(flow.children.unwrap().len(), 1);
    /// # Ok::<(), bullmq::Error>(())
    /// ```
    pub fn new<T: Serialize>(
        name: impl Into<String>,
        queue_name: impl Into<String>,
        data: T,
    ) -> Result<Self, Error> {
        Ok(Self {
            name: name.into(),
            queue_name: queue_name.into(),
            data: serde_json::to_value(data)?,
            opts: None,
            prefix: None,
            children: None,
        })
    }

    /// Set the job options.
    pub fn options(mut self, opts: JobOptions) -> Self {
        self.opts = Some(opts);
        self
    }

    /// Override the key prefix for this job (defaults to the producer's prefix).
    pub fn prefix(mut self, prefix: impl Into<String>) -> Self {
        self.prefix = Some(prefix.into());
        self
    }

    /// Append a child job that must complete before this job is processed.
    pub fn add_child(mut self, child: FlowJob) -> Self {
        self.children.get_or_insert_with(Vec::new).push(child);
        self
    }

    /// Replace the child jobs.
    pub fn children(mut self, children: Vec<FlowJob>) -> Self {
        self.children = Some(children);
        self
    }
}

/// Options for retrieving a flow tree.
#[derive(Debug, Clone)]
pub struct GetFlowOptions {
    /// Root job queue name.
    pub queue_name: String,
    /// Root job ID.
    pub id: String,
    /// Key prefix (uses FlowProducer's prefix if not provided).
    pub prefix: Option<String>,
    /// Maximum tree depth to traverse (default: 10).
    pub depth: Option<usize>,
    /// Maximum number of children to retrieve per node (default: 20).
    pub max_children: Option<usize>,
}

impl GetFlowOptions {
    /// Create options to fetch the flow rooted at `id` in `queue_name`.
    pub fn new(queue_name: impl Into<String>, id: impl Into<String>) -> Self {
        Self {
            queue_name: queue_name.into(),
            id: id.into(),
            prefix: None,
            depth: None,
            max_children: None,
        }
    }

    /// Override the key prefix (defaults to the producer's prefix).
    pub fn prefix(mut self, prefix: impl Into<String>) -> Self {
        self.prefix = Some(prefix.into());
        self
    }

    /// Maximum tree depth to traverse (default: 10).
    pub fn depth(mut self, depth: usize) -> Self {
        self.depth = Some(depth);
        self
    }

    /// Maximum number of children to retrieve per node (default: 20).
    pub fn max_children(mut self, max_children: usize) -> Self {
        self.max_children = Some(max_children);
        self
    }
}

/// A node in the returned flow tree, containing the job and its children.
#[derive(Debug)]
pub struct JobNode {
    /// The job at this node.
    pub job: Job,
    /// Children nodes (if any).
    pub children: Option<Vec<JobNode>>,
}

/// Per-queue options used when adding a flow.
#[derive(Debug, Clone, Default)]
pub struct FlowQueueOptions {
    /// Default job options applied to every job added to this queue as part of
    /// the flow. Job-level options always take precedence.
    pub default_job_options: Option<JobOptions>,
}

impl FlowQueueOptions {
    /// Create empty per-queue flow options.
    pub fn new() -> Self {
        Self::default()
    }

    /// Set the default job options applied to jobs added to this queue.
    pub fn default_job_options(mut self, options: JobOptions) -> Self {
        self.default_job_options = Some(options);
        self
    }
}

/// Extra options for [`FlowProducer::add_with_opts`] / `add_bulk_with_opts`.
#[derive(Debug, Clone, Default)]
pub struct FlowOptions {
    /// Per-queue options keyed by queue name.
    pub queues_options: HashMap<String, FlowQueueOptions>,
}

impl FlowOptions {
    /// Create empty flow options.
    pub fn new() -> Self {
        Self::default()
    }

    /// Set the per-queue options for `queue_name`.
    pub fn queue(mut self, queue_name: impl Into<String>, options: FlowQueueOptions) -> Self {
        self.queues_options.insert(queue_name.into(), options);
        self
    }
}

/// Options for the FlowProducer.
#[derive(Clone, Default)]
pub struct FlowProducerOptions {
    /// Redis connection configuration. Ignored when [`backend`](Self::backend)
    /// is set.
    pub connection: crate::options::RedisConnectionOptions,
    /// Key prefix (default: "bull"). Ignored when [`backend`](Self::backend) is
    /// set.
    pub prefix: Option<String>,
    /// Builds the [`Backend`] of the flow producer. When `None`
    /// (the default), a Redis backend is built from
    /// [`connection`](Self::connection) and [`prefix`](Self::prefix).
    pub backend: Option<Arc<dyn BackendFactory>>,
}

impl std::fmt::Debug for FlowProducerOptions {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("FlowProducerOptions")
            .field("connection", &self.connection)
            .field("prefix", &self.prefix)
            .field("backend", &self.backend.is_some())
            .finish()
    }
}

impl FlowProducerOptions {
    /// Create default flow producer options.
    pub fn new() -> Self {
        Self::default()
    }

    /// Set the Redis connection configuration.
    pub fn connection(mut self, connection: crate::options::RedisConnectionOptions) -> Self {
        self.connection = connection;
        self
    }

    /// Set the key prefix for all queue keys.
    pub fn prefix(mut self, prefix: impl Into<String>) -> Self {
        self.prefix = Some(prefix.into());
        self
    }

    /// Use a custom [`BackendFactory`] instead of building a Redis backend from
    /// [`connection`](Self::connection) and [`prefix`](Self::prefix).
    pub fn backend(mut self, factory: Arc<dyn BackendFactory>) -> Self {
        self.backend = Some(factory);
        self
    }
}

/// Atomically adds trees of dependent jobs (flows) to queues.
///
/// A flow is a tree structure where children must complete before their parent
/// can be processed. The parent can then access children's results.
///
/// The producer talks to its datastore through a [`Backend`]:
/// Redis by default, or any other one set with [`FlowProducerOptions::backend`]
/// or [`FlowProducer::with_backend`].
#[derive(Clone)]
pub struct FlowProducer {
    backend: SharedBackend,
    prefix: String,
}

impl FlowProducer {
    /// Create a new FlowProducer with default options.
    ///
    /// Uses a default Redis connection (`redis://127.0.0.1:6379`) and the `bull`
    /// key prefix. Use [`FlowProducer::with_options`] to customize.
    pub async fn new() -> Result<Self, Error> {
        Self::with_options(FlowProducerOptions::default()).await
    }

    /// Create a new FlowProducer with explicit options.
    ///
    /// The backend is built by [`FlowProducerOptions::backend`] when set,
    /// otherwise it is a Redis backend built from
    /// [`FlowProducerOptions::connection`] and [`FlowProducerOptions::prefix`].
    pub async fn with_options(opts: FlowProducerOptions) -> Result<Self, Error> {
        let factory: Arc<dyn BackendFactory> = match opts.backend {
            Some(ref factory) => factory.clone(),
            None => {
                let prefix = opts.prefix.as_deref().unwrap_or(DEFAULT_PREFIX);
                validate_prefix(prefix)?;
                Arc::new(RedisBackendFactory::new(opts.connection.clone(), prefix))
            }
        };
        let backend = factory
            .create(FLOW_PRODUCER_QUEUE, BackendOptions::default())
            .await?;
        Ok(Self::with_backend(backend))
    }

    /// Create a FlowProducer with an existing Redis connection.
    pub fn with_connection(conn: RedisConnection, prefix: Option<String>) -> Result<Self, Error> {
        let prefix = prefix.unwrap_or_else(|| DEFAULT_PREFIX.to_string());
        validate_prefix(&prefix)?;
        let keys = QueueKeys::new(FLOW_PRODUCER_QUEUE, Some(&prefix));
        Ok(Self::with_backend(Arc::new(RedisBackend::from_parts(
            conn, keys,
        ))))
    }

    /// Create a FlowProducer on an existing [`Backend`].
    ///
    /// The queues of a flow are reached from this backend with
    /// [`Backend::for_queue`].
    ///
    /// The flow producer takes the backend over: [`FlowProducer::close`]
    /// closes it, which also stops other components that share it.
    pub fn with_backend(backend: SharedBackend) -> Self {
        let prefix = backend
            .as_any()
            .downcast_ref::<RedisBackend>()
            .map(|redis| redis.prefix().to_string())
            .unwrap_or_else(|| DEFAULT_PREFIX.to_string());
        Self { backend, prefix }
    }

    /// The prefix used for keys.
    ///
    /// Only meaningful for a Redis backend; any other backend reports the default
    /// prefix.
    pub fn prefix(&self) -> &str {
        &self.prefix
    }

    /// The [`Backend`] the producer talks to.
    pub fn backend(&self) -> &SharedBackend {
        &self.backend
    }

    /// The underlying Redis connection, for a Redis-backed producer; `None` for
    /// any other backend.
    pub fn try_connection(&self) -> Option<&RedisConnection> {
        self.backend
            .as_any()
            .downcast_ref::<RedisBackend>()
            .map(RedisBackend::connection)
    }

    /// The underlying Redis connection.
    ///
    /// # Panics
    ///
    /// Panics if the producer is not backed by Redis; use
    /// [`try_connection`](Self::try_connection) to check.
    pub fn connection(&self) -> &RedisConnection {
        self.try_connection()
            .expect("connection() is only available on a Redis-backed flow producer")
    }

    /// Atomically add a flow (tree of jobs with parent-child dependencies).
    ///
    /// Children are added to their respective queues and the parent is placed
    /// in `waiting-children` state. When all children complete, the parent
    /// moves to `wait` and becomes processable.
    ///
    /// The returned [`JobNode`] keeps the same tree shape as requested. The
    /// root node ID is updated from the backend when available. Child nodes
    /// preserve their in-memory IDs if the backend does not return a child ID
    /// (for example, when an internal parent is deduplicated and descendants are
    /// skipped). If the root job fails to be added (e.g. a referenced external
    /// parent key is missing), this returns an error.
    #[instrument(skip(self, flow), fields(root_name = %flow.name, root_queue = %flow.queue_name))]
    pub async fn add(&self, flow: FlowJob) -> Result<JobNode, Error> {
        self.add_with_opts(flow, &FlowOptions::default()).await
    }

    /// Atomically add a flow, applying per-queue default job options.
    ///
    /// For every job whose `queue_name` is present in `opts.queues_options`,
    /// the corresponding `default_job_options` are merged in. Options set
    /// explicitly on a job always take precedence over the defaults.
    ///
    /// The returned tree keeps the requested topology and updates the root job
    /// ID from the backend when available. Child nodes may keep their in-memory
    /// IDs in deduplication scenarios where the backend skips descendant
    /// creation. Negative root status codes (e.g. `-5` for a missing parent key)
    /// are returned as errors.
    pub async fn add_with_opts(
        &self,
        mut flow: FlowJob,
        opts: &FlowOptions,
    ) -> Result<JobNode, Error> {
        apply_queue_defaults(&mut flow, opts);
        validate_flow_queue_names(&flow)?;
        validate_deferred_child_deduplication(
            &flow,
            flow.opts
                .as_ref()
                .and_then(|opts| opts.parent.as_ref())
                .is_some(),
        )?;

        let mut entries = Vec::new();
        let mut job_node = self.build_node(&flow, None, &mut entries)?;

        let ids = self.backend.add_flow(&entries).await?;

        // Only the root takes its id from the backend; child IDs intentionally
        // keep the in-memory values to mirror Node.js FlowProducer semantics.
        if let Some(id) = ids.into_iter().next() {
            job_node.job.set_id(id);
        }
        debug!(job_id = %job_node.job.id(), "flow added");

        Ok(job_node)
    }

    /// Atomically add multiple flows.
    ///
    /// Each returned [`JobNode`] keeps the requested topology and updates root
    /// IDs from the backend when available. Child IDs keep in-memory values in
    /// deduplication scenarios where the backend skips descendant creation.
    ///
    /// The bulk add is validated as a whole: if any root job in any flow fails
    /// to be added (e.g. a missing parent key yields a negative status code),
    /// this returns an error instead of a partially populated result.
    #[instrument(skip(self, flows), fields(count = flows.len()))]
    pub async fn add_bulk(&self, flows: Vec<FlowJob>) -> Result<Vec<JobNode>, Error> {
        if flows.is_empty() {
            return Ok(Vec::new());
        }

        for flow in &flows {
            validate_flow_queue_names(flow)?;
            validate_deferred_child_deduplication(
                flow,
                flow.opts
                    .as_ref()
                    .and_then(|opts| opts.parent.as_ref())
                    .is_some(),
            )?;
        }

        let mut entries = Vec::new();
        let mut job_nodes = Vec::with_capacity(flows.len());
        let mut root_positions = Vec::with_capacity(flows.len());
        for flow in &flows {
            root_positions.push(entries.len());
            job_nodes.push(self.build_node(flow, None, &mut entries)?);
        }

        let ids = self.backend.add_flow(&entries).await?;

        for (node, position) in job_nodes.iter_mut().zip(root_positions) {
            if let Some(id) = ids.get(position) {
                node.job.set_id(id.clone());
            }
        }

        Ok(job_nodes)
    }

    /// Atomically add multiple flows, applying per-queue default job options.
    ///
    /// This mirrors [`FlowProducer::add_with_opts`], but for bulk adds.
    pub async fn add_bulk_with_opts(
        &self,
        mut flows: Vec<FlowJob>,
        opts: &FlowOptions,
    ) -> Result<Vec<JobNode>, Error> {
        for flow in &mut flows {
            apply_queue_defaults(flow, opts);
        }
        self.add_bulk(flows).await
    }

    /// Retrieve an existing flow tree from the backend.
    ///
    /// Reconstructs the parent-child tree by loading jobs and their dependencies.
    pub async fn get_flow(&self, opts: GetFlowOptions) -> Result<JobNode, Error> {
        validate_queue_name(&opts.queue_name)?;
        if let Some(prefix) = opts.prefix.as_deref() {
            validate_prefix(prefix)?;
        }
        let depth = opts.depth.unwrap_or(10);
        let max_children = opts.max_children.unwrap_or(20);

        // A key prefix other than the backend's is a Redis notion: it qualifies
        // the queue name.
        let queue_ref = match opts.prefix.as_deref() {
            Some(prefix) => format!("{prefix}:{}", opts.queue_name),
            None => opts.queue_name.clone(),
        };

        self.get_node(queue_ref, opts.id, depth, max_children).await
    }

    /// Recursively load a node from the backend.
    fn get_node(
        &self,
        queue_ref: String,
        job_id: String,
        depth: usize,
        max_children: usize,
    ) -> std::pin::Pin<Box<dyn std::future::Future<Output = Result<JobNode, Error>> + Send + '_>>
    {
        Box::pin(async move {
            let backend = self.backend.for_queue(&queue_ref)?;

            let record = backend
                .get_job(&job_id)
                .await?
                .ok_or_else(|| Error::JobNotFound(job_id.clone()))?;

            let mut job = Job::from_record(record);
            job.set_queue_name(backend.queue_name().to_string());
            job.set_context(self.make_script_context(backend.clone()));

            if depth == 0 {
                return Ok(JobNode {
                    job,
                    children: None,
                });
            }

            let child_keys = collect_child_keys(backend.as_ref(), &job_id, max_children).await?;
            if child_keys.is_empty() {
                return Ok(JobNode {
                    job,
                    children: None,
                });
            }

            let own_qualified_name = backend.qualified_name();
            let mut child_nodes = Vec::with_capacity(child_keys.len());
            for child_key in child_keys {
                if let Some((child_queue, child_id)) =
                    split_child_key(&own_qualified_name, &child_key)
                {
                    match self
                        .get_node(child_queue, child_id, depth - 1, max_children)
                        .await
                    {
                        Ok(node) => child_nodes.push(node),
                        Err(Error::JobNotFound(_)) => {}
                        Err(err) => return Err(err),
                    }
                }
            }

            Ok(JobNode {
                job,
                children: if child_nodes.is_empty() {
                    None
                } else {
                    Some(child_nodes)
                },
            })
        })
    }

    /// Recursively turn a flow node into the entries a backend inserts, in the
    /// order a parent precedes its children, and the node returned to the caller.
    fn build_node(
        &self,
        node: &FlowJob,
        parent: Option<&ParentOptions>,
        entries: &mut Vec<FlowEntry>,
    ) -> Result<JobNode, Error> {
        // A key prefix other than the backend's is a Redis notion: it qualifies
        // the queue name.
        let queue_ref = match node.prefix.as_deref() {
            Some(prefix) => format!("{prefix}:{}", node.queue_name),
            None => node.queue_name.clone(),
        };
        let node_backend = self.backend.for_queue(&queue_ref)?;

        let job_id = node
            .opts
            .as_ref()
            .and_then(|o| o.job_id.clone())
            .unwrap_or_else(|| Uuid::new_v4().to_string());

        let opts = node.opts.clone().unwrap_or_default();
        let mut entry_opts = opts.clone();
        if let Some(parent) = parent {
            entry_opts.parent = Some(parent.clone());
        }

        let mut job = Job::new(&node.name, node.data.clone(), Some(opts));
        job.set_id(job_id.clone());
        job.set_context(self.make_script_context(node_backend.clone()));
        if let Some(parent_opts) = entry_opts.parent.as_ref() {
            let resolved = node_backend.resolve_parent(parent_opts)?;
            job.set_parent(resolved.parent);
            job.set_parent_key(resolved.parent_key);
        }

        let children = node.children.as_deref().filter(|c| !c.is_empty());
        entries.push(FlowEntry {
            queue_name: queue_ref,
            job_id: job_id.clone(),
            job: NewJob {
                name: node.name.clone(),
                data: node.data.clone(),
                opts: JobOptions {
                    timestamp: Some(job.timestamp()),
                    ..entry_opts
                },
            },
            waiting_children: children.is_some(),
            parent_in_flow: parent.is_some(),
        });

        let Some(children) = children else {
            return Ok(JobNode {
                job,
                children: None,
            });
        };

        // The children of a parent name its queue by its qualified name.
        let child_parent = ParentOptions {
            queue: node_backend.qualified_name(),
            id: job_id,
            wait_children: None,
        };
        let child_nodes = children
            .iter()
            .map(|child| self.build_node(child, Some(&child_parent), entries))
            .collect::<Result<Vec<_>, Error>>()?;

        Ok(JobNode {
            job,
            children: Some(child_nodes),
        })
    }

    /// Create a ScriptContext for jobs of the queue of `backend`.
    fn make_script_context(&self, backend: SharedBackend) -> ScriptContext {
        let (progress_tx, _) = tokio::sync::broadcast::channel(1);
        ScriptContext {
            backend,
            progress_tx,
            token: String::new(),
            lock_duration: 0,
        }
    }

    /// Close the flow producer's backend.
    ///
    /// Connections owned by the backend are released; a connection supplied
    /// with [`FlowProducer::with_connection`] is left open. A backend supplied
    /// with [`FlowProducer::with_backend`] is closed too.
    pub async fn close(&self) {
        let _ = self.backend.close().await;
    }
}

/// Collect up to `limit` keys of the children of `job_id` from each of its
/// pending, processed and ignored groups, without loading entire groups into
/// memory for large flows.
async fn collect_child_keys(
    backend: &dyn Backend,
    job_id: &str,
    limit: usize,
) -> Result<Vec<String>, Error> {
    if limit == 0 {
        return Ok(Vec::new());
    }

    #[derive(Clone, Copy)]
    enum Group {
        Unprocessed,
        Processed,
        Ignored,
    }

    let mut all: Vec<String> = Vec::new();
    for group in [Group::Unprocessed, Group::Processed, Group::Ignored] {
        let mut collected: Vec<String> = Vec::with_capacity(limit);
        let mut cursor = 0;
        loop {
            let page = DependencyPage {
                cursor,
                count: limit as u64,
            };
            let opts = match group {
                Group::Unprocessed => DependenciesOptions {
                    unprocessed: Some(page),
                    ..Default::default()
                },
                Group::Processed => DependenciesOptions {
                    processed: Some(page),
                    ..Default::default()
                },
                Group::Ignored => DependenciesOptions {
                    ignored: Some(page),
                    ..Default::default()
                },
            };
            let deps = backend.get_dependencies(job_id, Some(&opts)).await?;

            let (mut keys, next) = match group {
                Group::Unprocessed => (
                    deps.unprocessed.unwrap_or_default(),
                    deps.next_unprocessed_cursor,
                ),
                Group::Processed => (
                    deps.processed.unwrap_or_default().into_keys().collect(),
                    deps.next_processed_cursor,
                ),
                Group::Ignored => (
                    deps.ignored.unwrap_or_default().into_keys().collect(),
                    deps.next_ignored_cursor,
                ),
            };
            // A stable order, whatever the backend returns.
            if !matches!(group, Group::Unprocessed) {
                keys.sort();
            }
            collected.extend(keys);
            cursor = next;

            if cursor == 0 || collected.len() >= limit {
                break;
            }
        }
        collected.truncate(limit);
        all.extend(collected);
    }

    all.truncate(limit);
    Ok(all)
}

/// Recursively merge per-queue `default_job_options` into every node of a flow.
///
/// Job-level options always win; defaults only fill in fields left unset.
fn apply_queue_defaults(flow: &mut FlowJob, opts: &FlowOptions) {
    if let Some(queue_opts) = opts.queues_options.get(&flow.queue_name) {
        if let Some(ref defaults) = queue_opts.default_job_options {
            let mut merged = defaults.clone();
            merge_job_options(&mut merged, flow.opts.take().unwrap_or_default());
            flow.opts = Some(merged);
        }
    }
    if let Some(children) = flow.children.as_mut() {
        for child in children {
            apply_queue_defaults(child, opts);
        }
    }
}

fn validate_flow_queue_names(flow: &FlowJob) -> Result<(), Error> {
    validate_queue_name(&flow.queue_name)?;
    if let Some(prefix) = flow.prefix.as_deref() {
        validate_prefix(prefix)?;
    }
    if let Some(job_id) = flow.opts.as_ref().and_then(|opts| opts.job_id.as_deref()) {
        validate_custom_job_id(job_id)?;
    }
    if let Some(children) = flow.children.as_ref() {
        for child in children {
            validate_flow_queue_names(child)?;
        }
    }
    Ok(())
}

fn validate_deferred_child_deduplication(flow: &FlowJob, has_parent: bool) -> Result<(), Error> {
    if has_parent
        && flow
            .opts
            .as_ref()
            .and_then(|opts| opts.deduplication.as_ref())
            .and_then(|deduplication| deduplication.keep_last_if_active)
            .unwrap_or(false)
    {
        return Err(Error::InvalidConfig(
            "keepLastIfActive deduplication is not supported for flow nodes with a parent"
                .to_string(),
        ));
    }

    if let Some(children) = flow.children.as_ref() {
        for child in children {
            validate_deferred_child_deduplication(child, true)?;
        }
    }

    Ok(())
}

/// Overlay `over` onto `base`: any field set in `over` replaces the value in
/// `base`. Used to give job-level options precedence over queue defaults.
fn merge_job_options(base: &mut JobOptions, over: JobOptions) {
    macro_rules! overlay {
        ($($field:ident),+ $(,)?) => {
            $(
                if over.$field.is_some() {
                    base.$field = over.$field;
                }
            )+
        };
    }
    overlay!(
        delay,
        priority,
        attempts,
        backoff,
        lifo,
        remove_on_complete,
        remove_on_fail,
        keep_logs,
        job_id,
        timestamp,
        stack_trace_limit,
        parent,
        deduplication,
        repeat,
        prev_millis,
        repeat_job_key,
        fail_parent_on_failure,
        ignore_dependency_on_failure,
        remove_dependency_on_failure,
        continue_parent_on_failure,
    );
}

#[cfg(test)]
mod tests {
    use super::{validate_deferred_child_deduplication, FlowJob};
    use crate::options::DeduplicationOptions;
    use crate::options::JobOptions;
    use serde::ser::Error as _;
    use serde::Serialize;

    #[test]
    fn flow_rejects_deferred_deduplication_for_child_nodes() {
        let child = FlowJob::new("child", "queue", serde_json::json!({}))
            .unwrap()
            .options(JobOptions {
                deduplication: Some(DeduplicationOptions {
                    keep_last_if_active: Some(true),
                    ..Default::default()
                }),
                ..Default::default()
            });
        let flow = FlowJob::new("parent", "queue", serde_json::json!({}))
            .unwrap()
            .add_child(child);

        assert!(validate_deferred_child_deduplication(&flow, false).is_err());
    }

    #[test]
    fn flow_allows_deferred_deduplication_without_a_parent() {
        let flow = FlowJob::new("root", "queue", serde_json::json!({}))
            .unwrap()
            .options(JobOptions {
                deduplication: Some(DeduplicationOptions {
                    keep_last_if_active: Some(true),
                    ..Default::default()
                }),
                ..Default::default()
            });

        assert!(validate_deferred_child_deduplication(&flow, false).is_ok());
    }

    #[test]
    fn flow_job_new_returns_serialization_errors() {
        struct FailingSerialize;

        impl Serialize for FailingSerialize {
            fn serialize<S>(&self, _serializer: S) -> Result<S::Ok, S::Error>
            where
                S: serde::Serializer,
            {
                Err(S::Error::custom("boom"))
            }
        }

        let result = super::FlowJob::new("job", "queue", FailingSerialize);
        assert!(result.is_err(), "serialization failures should be returned");
    }
}
