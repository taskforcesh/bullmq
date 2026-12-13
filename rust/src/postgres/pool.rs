//! The connection pool shared by the backends built from one factory.

use std::str::FromStr;
use std::sync::Mutex;
use std::time::Duration;

use sqlx::postgres::{PgConnectOptions, PgPoolOptions};
use sqlx::{Executor, PgPool};

use crate::error::Error;

use super::options::PostgresOptions;

/// Whether `schema` is a plain identifier: letters, digits, underscores and
/// `$`, starting with a letter or underscore, at most 63 characters.
pub(crate) fn is_valid_schema(schema: &str) -> bool {
    let mut chars = schema.chars();
    let first_ok = matches!(chars.next(), Some(c) if c.is_ascii_alphabetic() || c == '_');
    first_ok
        && schema.len() <= 63
        && chars.all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '$')
}

/// `schema` quoted as an identifier. It must have been validated with
/// [`is_valid_schema`].
pub(crate) fn quote_ident(schema: &str) -> String {
    format!("\"{schema}\"")
}

/// How the pool is obtained.
enum Source {
    /// A caller-supplied pool, never closed by BullMQ.
    External(PgPool),
    /// A pool built from a URL, shared by the backends using it and closed
    /// when the last one is closed.
    Owned {
        connect: Box<PgConnectOptions>,
        max_connections: u32,
        acquire_timeout: Duration,
        idle_timeout: Option<Duration>,
        state: Mutex<OwnedState>,
    },
}

#[derive(Default)]
struct OwnedState {
    pool: Option<PgPool>,
    users: usize,
}

/// What the backends of a factory share: the schema, the pool and the
/// settings.
pub(crate) struct Hub {
    pub(crate) schema: String,
    pub(crate) skip_migrations: bool,
    pub(crate) skip_version_check: bool,
    source: Source,
    /// Whether this process migrated (or found migrated) the schema.
    pub(crate) migrated: tokio::sync::Mutex<bool>,
}

impl Hub {
    /// Validates `options` and prepares the pool source. It does not connect.
    pub(crate) fn new(options: &PostgresOptions) -> Result<Self, Error> {
        if !is_valid_schema(&options.schema) {
            return Err(Error::InvalidConfig(format!(
                "invalid PostgreSQL schema name {:?}: use a plain identifier of letters, \
                 digits, underscores or $, starting with a letter or underscore, at most 63 \
                 characters",
                options.schema
            )));
        }
        let source = match (&options.pool, &options.url) {
            (Some(pool), _) => Source::External(pool.clone()),
            (None, Some(url)) => {
                if options.max_connections == 0 {
                    return Err(Error::InvalidConfig(
                        "PostgreSQL max_connections must be at least 1".to_string(),
                    ));
                }
                let connect = PgConnectOptions::from_str(url).map_err(|e| {
                    Error::InvalidConfig(format!("invalid PostgreSQL connection URL: {e}"))
                })?;
                Source::Owned {
                    connect: Box::new(connect),
                    max_connections: options.max_connections,
                    acquire_timeout: options.acquire_timeout,
                    idle_timeout: options.idle_timeout,
                    state: Mutex::new(OwnedState::default()),
                }
            }
            (None, None) => {
                return Err(Error::InvalidConfig(
                    "a PostgreSQL connection URL or pool is required".to_string(),
                ))
            }
        };
        Ok(Self {
            schema: options.schema.clone(),
            skip_migrations: options.skip_migrations,
            skip_version_check: options.skip_version_check,
            source,
            migrated: tokio::sync::Mutex::new(false),
        })
    }

    /// Whether the pool was supplied by the caller.
    pub(crate) fn is_external(&self) -> bool {
        matches!(self.source, Source::External(_))
    }

    /// Registers one more user of the pool and returns it. An owned pool is
    /// created on first use; connections are opened on demand. Must be called
    /// within a Tokio runtime.
    pub(crate) fn acquire(&self) -> PgPool {
        match &self.source {
            Source::External(pool) => pool.clone(),
            Source::Owned {
                connect,
                max_connections,
                acquire_timeout,
                idle_timeout,
                state,
            } => {
                let mut state = state.lock().unwrap_or_else(|e| e.into_inner());
                state.users += 1;
                if let Some(pool) = &state.pool {
                    return pool.clone();
                }
                // Every pooled session resolves the unqualified names of the
                // shared SQL in the schema. The value is quoted to match the
                // case-preserving CREATE SCHEMA of the migrations.
                let set_path = format!("SET search_path TO {}", quote_ident(&self.schema));
                let pool = PgPoolOptions::new()
                    .max_connections(*max_connections)
                    .min_connections(0)
                    .acquire_timeout(*acquire_timeout)
                    .idle_timeout(*idle_timeout)
                    .after_connect(move |conn, _meta| {
                        let set_path = set_path.clone();
                        Box::pin(async move {
                            conn.execute(sqlx::raw_sql(&set_path)).await?;
                            Ok(())
                        })
                    })
                    .connect_lazy_with(connect.as_ref().clone());
                state.pool = Some(pool.clone());
                pool
            }
        }
    }

    /// Unregisters a user of the pool. The last user of an owned pool gets it
    /// back to close it.
    pub(crate) fn release(&self) -> Option<PgPool> {
        match &self.source {
            Source::External(_) => None,
            Source::Owned { state, .. } => {
                let mut state = state.lock().unwrap_or_else(|e| e.into_inner());
                state.users = state.users.saturating_sub(1);
                if state.users == 0 {
                    state.pool.take()
                } else {
                    None
                }
            }
        }
    }

    /// The connection settings for the dedicated `LISTEN` connections, opened
    /// outside the pool.
    pub(crate) fn connect_options(&self, pool: &PgPool) -> PgConnectOptions {
        match &self.source {
            Source::External(_) => pool.connect_options().as_ref().clone(),
            Source::Owned { connect, .. } => connect.as_ref().clone(),
        }
    }
}

/// A one-connection pool without timeouts for a `LISTEN` connection, which
/// the listener uses to re-establish it.
pub(crate) fn listen_pool(connect: PgConnectOptions) -> PgPool {
    PgPoolOptions::new()
        .max_connections(1)
        .min_connections(0)
        .max_lifetime(None)
        .idle_timeout(None)
        .acquire_timeout(Duration::from_secs(10))
        .connect_lazy_with(connect)
}

/// Closes `pool`, giving up after a few seconds so a stuck connection cannot
/// block a close forever.
pub(crate) async fn close_pool(pool: &PgPool) {
    let _ = tokio::time::timeout(Duration::from_secs(5), pool.close()).await;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn schema_names_are_validated() {
        assert!(is_valid_schema("bullmq"));
        assert!(is_valid_schema("_a1$"));
        assert!(is_valid_schema("MixedCase"));
        assert!(!is_valid_schema(""));
        assert!(!is_valid_schema("1abc"));
        assert!(!is_valid_schema("a-b"));
        assert!(!is_valid_schema("a\"b"));
        assert!(!is_valid_schema(&"a".repeat(64)));
        assert!(is_valid_schema(&"a".repeat(63)));
    }

    #[test]
    fn hub_requires_a_url_or_a_pool() {
        assert!(matches!(
            Hub::new(&PostgresOptions::default()),
            Err(Error::InvalidConfig(_))
        ));
        assert!(matches!(
            Hub::new(&PostgresOptions::new("not a url").schema("ok")),
            Err(Error::InvalidConfig(_))
        ));
        assert!(matches!(
            Hub::new(&PostgresOptions::new("postgres://localhost/db").schema("bad-name")),
            Err(Error::InvalidConfig(_))
        ));
        assert!(Hub::new(&PostgresOptions::new("postgres://localhost/db")).is_ok());
    }
}
