use std::fmt;
use std::time::Duration;

use sqlx::PgPool;

/// The schema used when [`PostgresOptions::schema`] is not changed.
pub const DEFAULT_SCHEMA: &str = "bullmq";

/// The default maximum number of pooled connections used for queries.
///
/// The pool is shared by every backend built from the same
/// [`PostgresBackendFactory`](super::PostgresBackendFactory); past about 20
/// connections extra sessions mostly add lock contention on the hot rows of a
/// queue.
pub const DEFAULT_MAX_CONNECTIONS: u32 = 20;

/// Configures the PostgreSQL backend.
///
/// Build it with [`PostgresOptions::new`] (a connection URL) or
/// [`PostgresOptions::with_pool`] (an existing [`sqlx::PgPool`]) and adjust it
/// with the chainable setters.
///
/// ```no_run
/// use bullmq::postgres::PostgresOptions;
///
/// let options = PostgresOptions::new("postgres://user:pass@localhost:5432/app")
///     .schema("jobs")
///     .max_connections(10);
/// # let _ = options;
/// ```
#[derive(Clone)]
pub struct PostgresOptions {
    /// PostgreSQL connection URL (`postgres://user:pass@host:5432/db`). It is
    /// required unless [`pool`](Self::pool) is set. The pool built from it is
    /// owned by the backends: it is closed once the last one is closed.
    pub url: Option<String>,
    /// A caller-supplied pool, used as is and never closed by BullMQ. Its
    /// connections must already use [`schema`](Self::schema) as their
    /// `search_path` (for example with
    /// `PgPoolOptions::after_connect(|conn, _| ... SET search_path ...)`),
    /// since BullMQ does not change the session state of connections it does
    /// not own. [`max_connections`](Self::max_connections) and the timeouts do
    /// not apply to it. Dedicated `LISTEN` connections are opened with its
    /// connection settings, outside the pool.
    pub pool: Option<PgPool>,
    /// Schema that namespaces every queue, as the key prefix does on Redis.
    /// Defaults to `"bullmq"`. It must be a plain identifier: letters, digits,
    /// underscores and `$`, starting with a letter or underscore, at most 63
    /// characters.
    pub schema: String,
    /// Stops the backends from migrating the schema: it must already be up to
    /// date, migrated with [`migrate`](super::migrate) or by another runtime,
    /// or the first operation fails. The backends then only read the migration
    /// ledger, which suits a role that does not own the schema.
    pub skip_migrations: bool,
    /// Skips the check that the server runs PostgreSQL 13 or newer.
    pub skip_version_check: bool,
    /// Maximum number of pooled connections used for queries. Defaults to
    /// [`DEFAULT_MAX_CONNECTIONS`]. Does not apply to a caller-supplied pool.
    pub max_connections: u32,
    /// How long an operation waits for a free pooled connection. Defaults to
    /// 30 seconds. Does not apply to a caller-supplied pool.
    pub acquire_timeout: Duration,
    /// How long a pooled connection may stay idle before it is closed.
    /// Defaults to 10 minutes. Does not apply to a caller-supplied pool.
    pub idle_timeout: Option<Duration>,
}

impl Default for PostgresOptions {
    fn default() -> Self {
        Self {
            url: None,
            pool: None,
            schema: DEFAULT_SCHEMA.to_string(),
            skip_migrations: false,
            skip_version_check: false,
            max_connections: DEFAULT_MAX_CONNECTIONS,
            acquire_timeout: Duration::from_secs(30),
            idle_timeout: Some(Duration::from_secs(600)),
        }
    }
}

impl fmt::Debug for PostgresOptions {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("PostgresOptions")
            .field("url", &self.url.as_ref().map(|_| "***"))
            .field("pool", &self.pool.as_ref().map(|_| "PgPool"))
            .field("schema", &self.schema)
            .field("skip_migrations", &self.skip_migrations)
            .field("skip_version_check", &self.skip_version_check)
            .field("max_connections", &self.max_connections)
            .field("acquire_timeout", &self.acquire_timeout)
            .field("idle_timeout", &self.idle_timeout)
            .finish()
    }
}

impl PostgresOptions {
    /// Options that connect to `url`.
    pub fn new(url: impl Into<String>) -> Self {
        Self {
            url: Some(url.into()),
            ..Self::default()
        }
    }

    /// Options that use an existing pool. See [`pool`](Self::pool) for the
    /// requirements on its connections.
    pub fn with_pool(pool: PgPool) -> Self {
        Self {
            pool: Some(pool),
            ..Self::default()
        }
    }

    /// Sets the schema that namespaces the queues.
    pub fn schema(mut self, schema: impl Into<String>) -> Self {
        self.schema = schema.into();
        self
    }

    /// Stops the backends from migrating the schema.
    pub fn skip_migrations(mut self, skip: bool) -> Self {
        self.skip_migrations = skip;
        self
    }

    /// Skips the PostgreSQL 13+ server version check.
    pub fn skip_version_check(mut self, skip: bool) -> Self {
        self.skip_version_check = skip;
        self
    }

    /// Sets the maximum number of pooled query connections.
    pub fn max_connections(mut self, max: u32) -> Self {
        self.max_connections = max;
        self
    }

    /// Sets how long an operation waits for a free pooled connection.
    pub fn acquire_timeout(mut self, timeout: Duration) -> Self {
        self.acquire_timeout = timeout;
        self
    }

    /// Sets how long a pooled connection may stay idle before it is closed.
    pub fn idle_timeout(mut self, timeout: Option<Duration>) -> Self {
        self.idle_timeout = timeout;
        self
    }
}
