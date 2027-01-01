//! Schema migrations, applied exactly as the other BullMQ runtimes do so that
//! they coexist on the same schema: in one transaction, serialized per schema
//! by an advisory lock, and recorded in the shared `migration` ledger.

use futures::future::{BoxFuture, FutureExt};
use sqlx::{Executor, PgPool, Row};

use crate::error::Error;

use super::errors::{
    backend_error, is_undefined_column, is_undefined_schema, is_undefined_table, map_sqlx,
};
use super::options::PostgresOptions;
use super::pool::{close_pool, quote_ident, Hub};
use super::sql::MIGRATIONS;

/// First key of the transaction-scoped advisory lock that serializes
/// migrations across processes and runtimes. It spells `BULL`; every runtime
/// uses the same key, with `hashtext(schema)` as the second one.
const MIGRATION_LOCK_KEY: i32 = 0x4255_4C4C;

/// The BullMQ major version of the shared schema this crate implements (the
/// Node.js `BULLMQ_MAJOR_VERSION`, not this crate's version). It is recorded
/// as `min_client_version` for every migration applied here, and a schema
/// requiring a newer major is refused.
const BULLMQ_MAJOR_VERSION: i32 = 6;

/// The oldest supported PostgreSQL major version.
const MINIMUM_SERVER_MAJOR: i32 = 13;

/// The ledger of .NET releases that predate the shared one. Its rows are
/// adopted so those schemas are not migrated again.
const LEGACY_LEDGER_TABLE: &str = "bullmq_migration";

/// The error returned when the ledger of the schema requires a newer BullMQ
/// major version than this crate implements.
fn schema_version_error(schema: &str, required: i32) -> Error {
    Error::InvalidConfig(format!(
        "PostgreSQL schema {schema:?} requires BullMQ major version {required} or newer, \
         but this client implements major version {BULLMQ_MAJOR_VERSION}; upgrade the \
         client to use this schema"
    ))
}

/// The server's major version.
pub(crate) async fn server_major(pool: &PgPool) -> Result<i32, Error> {
    let version: String = sqlx::query_scalar("SELECT current_setting('server_version_num')")
        .fetch_one(pool)
        .await
        .map_err(map_sqlx)?;
    let num = version.parse::<i32>().map_err(|_| {
        backend_error(format!(
            "unexpected PostgreSQL server_version_num {version:?}"
        ))
    })?;
    Ok(num / 10_000)
}

/// Brings the schema of `options` up to date, as the backends do on first use
/// unless [`PostgresOptions::skip_migrations`] is set. Run it as a deployment
/// step, with a role that may create the schema and own its objects, so that
/// the application can use a role with less privilege and
/// `skip_migrations`.
///
/// It is idempotent and safe to run concurrently, from several processes and
/// runtimes: an advisory lock serializes the migrations, and no DDL runs once
/// the ledger is up to date.
pub async fn migrate(options: &PostgresOptions) -> Result<(), Error> {
    let mut options = options.clone();
    options.skip_migrations = false;
    let hub = Hub::new(&options)?;
    let pool = hub.acquire();
    let result = hub.prepare(&pool).await;
    if let Some(pool) = hub.release() {
        close_pool(&pool).await;
    }
    result
}

impl Hub {
    /// Prepares the schema before the first operation of a backend: migrates it
    /// once per process, and checks it for every new backend, since another
    /// runtime may have changed it since, requiring a newer client or dropping
    /// it altogether (it is migrated again then).
    pub(crate) async fn prepare(&self, pool: &PgPool) -> Result<(), Error> {
        let mut done = self.migrated.lock().await;
        if *done {
            match check_compatible(pool, &self.schema).await {
                Ok(()) => {}
                Err(CheckError::Sqlx(e)) if is_undefined_table(&e) => *done = false,
                Err(CheckError::Sqlx(e)) => return Err(map_sqlx(e)),
                Err(CheckError::Version(e)) => return Err(e),
            }
        }
        if !*done {
            self.migrate(pool).await?;
            *done = true;
        }
        if self.is_external() {
            check_search_path(pool, &self.schema).await?;
        }
        Ok(())
    }

    /// Brings the schema up to the latest bundled migration. It first reads the
    /// ledger and runs no DDL when it is up to date, so a role that does not
    /// own the schema can start.
    async fn migrate(&self, pool: &PgPool) -> Result<(), Error> {
        if !self.skip_version_check {
            let major = server_major(pool).await?;
            if major < MINIMUM_SERVER_MAJOR {
                return Err(Error::InvalidConfig(format!(
                    "the PostgreSQL backend requires server version {MINIMUM_SERVER_MAJOR} or \
                     newer, but the server reports major version {major}; set \
                     skip_version_check to bypass this check at your own risk"
                )));
            }
        }
        let latest = MIGRATIONS.last().map(|m| m.version).unwrap_or(0);
        if ledger_up_to_date(pool, &self.schema, latest).await? {
            return Ok(());
        }
        if self.skip_migrations {
            return Err(Error::InvalidConfig(format!(
                "the PostgreSQL schema {:?} is not migrated to version {latest}, and \
                 skip_migrations is set: run bullmq::postgres::migrate first",
                self.schema
            )));
        }
        apply_migrations(pool, &self.schema).await
    }
}

/// Why [`check_compatible`] failed.
enum CheckError {
    Sqlx(sqlx::Error),
    Version(Error),
}

/// Reads the highest `min_client_version` of the ledger.
async fn check_compatible(pool: &PgPool, schema: &str) -> Result<(), CheckError> {
    let sql = format!(
        "SELECT COALESCE(MAX(min_client_version), $1)::int FROM {}.migration",
        quote_ident(schema)
    );
    let required: i32 = sqlx::query_scalar(&sql)
        .bind(BULLMQ_MAJOR_VERSION)
        .fetch_one(pool)
        .await
        .map_err(CheckError::Sqlx)?;
    if required > BULLMQ_MAJOR_VERSION {
        return Err(CheckError::Version(schema_version_error(schema, required)));
    }
    Ok(())
}

/// Verifies that a caller-supplied pool resolves names in the schema.
async fn check_search_path(pool: &PgPool, schema: &str) -> Result<(), Error> {
    let current: Option<String> = sqlx::query_scalar("SELECT current_schema()")
        .fetch_one(pool)
        .await
        .map_err(map_sqlx)?;
    if current.as_deref() != Some(schema) {
        let got = current.map_or_else(|| "none".to_string(), |c| format!("{c:?}"));
        return Err(Error::InvalidConfig(format!(
            "the caller-supplied PostgreSQL pool must use the schema {schema:?} as its \
             search_path (its current schema is {got}), for example with \
             PgPoolOptions::after_connect running SET search_path"
        )));
    }
    Ok(())
}

/// Reads the ledger, without DDL, and reports whether it records every
/// migration up to `latest`, with no ledger upgrade pending. It fails when the
/// schema requires a newer client, and reports `false` when the schema or the
/// ledger does not exist yet.
async fn ledger_up_to_date(pool: &PgPool, schema: &str, latest: i32) -> Result<bool, Error> {
    let sql = format!(
        "SELECT COALESCE(MAX(version), 0)::int, COALESCE(MAX(min_client_version), $1)::int, \
         COALESCE(bool_or(min_client_version IS NULL), false) FROM {}.migration",
        quote_ident(schema)
    );
    let row = match sqlx::query(&sql)
        .bind(BULLMQ_MAJOR_VERSION)
        .fetch_one(pool)
        .await
    {
        Ok(row) => row,
        Err(e) if is_undefined_table(&e) || is_undefined_column(&e) || is_undefined_schema(&e) => {
            return Ok(false)
        }
        Err(e) => return Err(map_sqlx(e)),
    };
    let current: i32 = row.try_get(0).map_err(map_sqlx)?;
    let required: i32 = row.try_get(1).map_err(map_sqlx)?;
    let pending: bool = row.try_get(2).map_err(map_sqlx)?;
    if required > BULLMQ_MAJOR_VERSION {
        return Err(schema_version_error(schema, required));
    }
    Ok(current >= latest && !pending)
}

/// Applies the bundled migrations the ledger lacks, in one transaction.
///
/// The future is boxed so its `Send` bound is proved here, where the lifetimes
/// of the transaction are concrete.
fn apply_migrations<'a>(pool: &'a PgPool, schema: &'a str) -> BoxFuture<'a, Result<(), Error>> {
    apply_migrations_inner(pool, schema).boxed()
}

async fn apply_migrations_inner(pool: &PgPool, schema: &str) -> Result<(), Error> {
    let quoted = quote_ident(schema);
    let create_schema = format!("CREATE SCHEMA IF NOT EXISTS {quoted}");
    let set_path = format!("SET LOCAL search_path TO {quoted}");
    let mut tx = pool.begin().await.map_err(map_sqlx)?;

    sqlx::query("SELECT pg_advisory_xact_lock($1, hashtext($2))")
        .bind(MIGRATION_LOCK_KEY)
        .bind(schema)
        .execute(&mut *tx)
        .await
        .map_err(map_sqlx)?;
    (&mut *tx)
        .execute(create_schema.as_str())
        .await
        .map_err(map_sqlx)?;
    (&mut *tx)
        .execute(set_path.as_str())
        .await
        .map_err(map_sqlx)?;

    // The shared ledger, with the same DDL as the other runtimes, including
    // their upgrade of a ledger created before `min_client_version` existed.
    for stmt in [
        "CREATE TABLE IF NOT EXISTS migration (\
         version integer PRIMARY KEY, name text NOT NULL, \
         min_client_version integer NOT NULL, \
         applied_at timestamptz NOT NULL DEFAULT now())",
        "ALTER TABLE migration ADD COLUMN IF NOT EXISTS min_client_version integer",
    ] {
        (&mut *tx).execute(stmt).await.map_err(map_sqlx)?;
    }
    sqlx::query("UPDATE migration SET min_client_version = $1 WHERE min_client_version IS NULL")
        .bind(BULLMQ_MAJOR_VERSION)
        .execute(&mut *tx)
        .await
        .map_err(map_sqlx)?;
    (&mut *tx)
        .execute("ALTER TABLE migration ALTER COLUMN min_client_version SET NOT NULL")
        .await
        .map_err(map_sqlx)?;

    // Adopt the rows of a legacy .NET ledger, which is never dropped.
    let legacy_name = format!("{quoted}.{LEGACY_LEDGER_TABLE}");
    let has_legacy: bool = sqlx::query_scalar("SELECT to_regclass($1) IS NOT NULL")
        .bind(legacy_name)
        .fetch_one(&mut *tx)
        .await
        .map_err(map_sqlx)?;
    if has_legacy {
        // The legacy ledger records no client version, so a version this build
        // does not bundle means a newer runtime changed the schema: refuse it
        // rather than adopt it as applied.
        let latest = MIGRATIONS.last().map(|m| m.version).unwrap_or(0);
        let newest = format!("SELECT COALESCE(MAX(version), 0)::int FROM {LEGACY_LEDGER_TABLE}");
        let legacy_max: i32 = sqlx::query_scalar(&newest)
            .fetch_one(&mut *tx)
            .await
            .map_err(map_sqlx)?;
        if legacy_max > latest {
            return Err(Error::InvalidConfig(format!(
                "PostgreSQL schema {schema:?} has legacy migration version {legacy_max}, but \
                 this client bundles migrations up to version {latest}; upgrade the client \
                 to use this schema"
            )));
        }
        let adopt = format!(
            "INSERT INTO migration (version, name, min_client_version, applied_at) \
             SELECT version, name, $1, applied_at FROM {LEGACY_LEDGER_TABLE} \
             ON CONFLICT (version) DO NOTHING"
        );
        sqlx::query(&adopt)
            .bind(BULLMQ_MAJOR_VERSION)
            .execute(&mut *tx)
            .await
            .map_err(map_sqlx)?;
    }

    let current: i32 = sqlx::query_scalar("SELECT COALESCE(MAX(version), 0)::int FROM migration")
        .fetch_one(&mut *tx)
        .await
        .map_err(map_sqlx)?;
    let required: i32 =
        sqlx::query_scalar("SELECT COALESCE(MAX(min_client_version), $1)::int FROM migration")
            .bind(BULLMQ_MAJOR_VERSION)
            .fetch_one(&mut *tx)
            .await
            .map_err(map_sqlx)?;
    if required > BULLMQ_MAJOR_VERSION {
        return Err(schema_version_error(schema, required));
    }

    for m in MIGRATIONS.iter().filter(|m| m.version > current) {
        (&mut *tx)
            .execute(m.sql)
            .await
            .map_err(|e| backend_error(format!("PostgreSQL migration {} failed: {e}", m.name)))?;
        sqlx::query(
            "INSERT INTO migration (version, name, min_client_version) VALUES ($1, $2, $3)",
        )
        .bind(m.version)
        .bind(m.name)
        .bind(BULLMQ_MAJOR_VERSION)
        .execute(&mut *tx)
        .await
        .map_err(map_sqlx)?;
    }

    if has_legacy {
        // Older .NET instances still read the legacy ledger; record there every
        // migration it lacks so they don't apply them again.
        sqlx::query(&format!(
            "INSERT INTO {LEGACY_LEDGER_TABLE} (version, name, applied_at) \
             SELECT version, name, applied_at FROM migration ON CONFLICT (version) DO NOTHING"
        ))
        .execute(&mut *tx)
        .await
        .map_err(map_sqlx)?;
    }
    tx.commit().await.map_err(map_sqlx)
}
