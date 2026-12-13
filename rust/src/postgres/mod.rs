//! PostgreSQL backend (cargo feature `postgres`).
//!
//! [`PostgresBackend`] stores queues in PostgreSQL tables and drives every
//! state transition through the SQL shared by all BullMQ language ports (the
//! migrations and commands of `src/postgres` in the repository, embedded at
//! build time), so Rust producers and workers interoperate with the Node.js,
//! Python, Elixir, Go and .NET ports on the same schema.
//!
//! ```no_run
//! use bullmq::postgres::{PostgresBackend, PostgresOptions};
//!
//! # async fn run() -> Result<(), bullmq::Error> {
//! let factory = PostgresBackend::factory(PostgresOptions::new(
//!     "postgres://user:pass@localhost:5432/app",
//! ));
//! let backend = factory.create("emails", Default::default()).await?;
//! backend.wait_until_ready().await?;
//! # Ok(())
//! # }
//! ```
//!
//! The schema (default `bullmq`) namespaces every queue, as the key prefix
//! does on Redis. It is created and migrated on first use, with the migration
//! ledger every runtime shares, unless the ledger is up to date or
//! [`PostgresOptions::skip_migrations`] is set; [`migrate`] migrates it as a
//! deployment step. Queries run on a [`sqlx::PgPool`] shared by the backends of
//! a factory; workers and queue events listeners also hold a dedicated
//! connection for `LISTEN`.
//!
//! The SQL files under `src/postgres/{migrations,commands}` are copies of the
//! shared ones and are not edited here.

mod backend;
mod client_name;
mod errors;
mod factory;
mod listener;
mod migrate;
mod options;
mod pool;
mod record;
mod sql;

pub use backend::PostgresBackend;
pub use factory::PostgresBackendFactory;
pub use migrate::migrate;
pub use options::{PostgresOptions, DEFAULT_MAX_CONNECTIONS, DEFAULT_SCHEMA};
