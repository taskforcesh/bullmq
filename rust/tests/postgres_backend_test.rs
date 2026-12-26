#![cfg(feature = "postgres")]
//! Integration tests of the PostgreSQL backend, driven only through the
//! [`Backend`] trait.
//!
//! They need a PostgreSQL server (13+): set `POSTGRES_URL`, which defaults to
//! `postgres://postgres:postgres@127.0.0.1:5432/bullmq_test`. Every test works
//! in its own random schema, which it drops when done.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, Instant};

use bullmq::backend::*;
use bullmq::error::Error;
use bullmq::options::{
    DeduplicationOptions, JobOptions, MetricsOptions, ParentOptions, RateLimiterOptions,
};
use bullmq::postgres::{migrate, PostgresBackend, PostgresBackendFactory, PostgresOptions};
use bullmq::types::{JobProgress, JobState, KeepJobs, RemoveOnFinish, RetryOptions};
use serde_json::{json, Value};
use sqlx::postgres::PgPoolOptions;
use sqlx::{PgPool, Row};
use uuid::Uuid;

fn pg_url() -> String {
    std::env::var("POSTGRES_URL")
        .unwrap_or_else(|_| "postgres://postgres:postgres@127.0.0.1:5432/bullmq_test".to_string())
}

fn short_id() -> String {
    Uuid::new_v4().simple().to_string()[..10].to_string()
}

fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_millis() as u64
}

/// A random schema, a factory for it and an admin pool to inspect it.
struct Harness {
    schema: String,
    factory: Arc<dyn BackendFactory>,
    admin: PgPool,
    created: std::sync::Mutex<Vec<SharedBackend>>,
    finished: std::sync::atomic::AtomicBool,
}

impl Drop for Harness {
    /// Drops the schema of a test that failed before `finish`.
    fn drop(&mut self) {
        if self.finished.load(std::sync::atomic::Ordering::SeqCst) {
            return;
        }
        let schema = self.schema.clone();
        let _ = std::thread::spawn(move || {
            let Ok(rt) = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
            else {
                return;
            };
            rt.block_on(async {
                if let Ok(pool) = PgPoolOptions::new()
                    .max_connections(1)
                    .connect(&pg_url())
                    .await
                {
                    let _ = sqlx::query(&format!("DROP SCHEMA IF EXISTS \"{schema}\" CASCADE"))
                        .execute(&pool)
                        .await;
                    pool.close().await;
                }
            });
        })
        .join();
    }
}

impl Harness {
    async fn new() -> Self {
        Self::with_options(|o| o).await
    }

    async fn with_options(configure: impl FnOnce(PostgresOptions) -> PostgresOptions) -> Self {
        let schema = format!("bmt_{}", short_id());
        let options = configure(
            PostgresOptions::new(pg_url())
                .schema(&schema)
                .max_connections(8),
        );
        let admin = PgPoolOptions::new()
            .max_connections(2)
            .connect(&pg_url())
            .await
            .expect("connect to POSTGRES_URL");
        Self {
            schema,
            factory: PostgresBackend::factory(options),
            admin,
            created: std::sync::Mutex::new(Vec::new()),
            finished: std::sync::atomic::AtomicBool::new(false),
        }
    }

    fn queue_name() -> String {
        format!("q-{}", short_id())
    }

    async fn backend_with(&self, queue: &str, opts: BackendOptions) -> SharedBackend {
        let backend = self
            .factory
            .create(queue, opts)
            .await
            .expect("create backend");
        self.created.lock().unwrap().push(backend.clone());
        backend
    }

    async fn backend(&self, queue: &str) -> SharedBackend {
        self.backend_with(queue, BackendOptions::default()).await
    }

    /// A backend of a fresh queue, ready to use.
    async fn queue(&self) -> SharedBackend {
        let b = self.backend(&Self::queue_name()).await;
        b.wait_until_ready().await.expect("ready");
        b
    }

    async fn finish(self) {
        let backends: Vec<SharedBackend> = self.created.lock().unwrap().drain(..).collect();
        for b in backends {
            let _ = b.close().await;
        }
        let _ = sqlx::query(&format!(
            "DROP SCHEMA IF EXISTS \"{}\" CASCADE",
            self.schema
        ))
        .execute(&self.admin)
        .await;
        self.admin.close().await;
        self.finished
            .store(true, std::sync::atomic::Ordering::SeqCst);
    }
}

fn job(name: &str, data: Value) -> NewJob {
    NewJob {
        name: name.to_string(),
        data,
        opts: JobOptions {
            timestamp: Some(now_ms()),
            ..Default::default()
        },
    }
}

fn job_opts(name: &str, data: Value, configure: impl FnOnce(&mut JobOptions)) -> NewJob {
    let mut j = job(name, data);
    configure(&mut j.opts);
    j
}

fn active_opts(token: &str) -> MoveToActiveOptions {
    MoveToActiveOptions {
        token: token.to_string(),
        lock_duration: 30_000,
        worker_name: Some("w1".to_string()),
        limiter: None,
    }
}

fn finish_opts(token: &str) -> FinishOptions {
    FinishOptions {
        token: token.to_string(),
        lock_duration: 30_000,
        worker_name: Some("w1".to_string()),
        ..Default::default()
    }
}

fn failure(reason: &str) -> FailureInfo {
    FailureInfo {
        reason: reason.to_string(),
        stacktrace: vec!["at one".to_string(), "at two".to_string()],
    }
}

fn types(list: &[&str]) -> Vec<String> {
    list.iter().map(|s| s.to_string()).collect()
}

async fn fetch(b: &SharedBackend, token: &str) -> Option<JobRecord> {
    b.move_to_active(&active_opts(token)).await.unwrap().job
}

async fn state(b: &SharedBackend, id: &str) -> JobState {
    b.get_state(id).await.unwrap()
}

async fn count(b: &SharedBackend, ty: &str) -> u64 {
    b.get_counts(&types(&[ty])).await.unwrap()[0]
}

/// The ledger rows of a schema.
async fn ledger(pool: &PgPool, schema: &str) -> Vec<(i32, String, i32)> {
    sqlx::query(&format!(
        "SELECT version, name, min_client_version FROM \"{schema}\".migration ORDER BY version"
    ))
    .fetch_all(pool)
    .await
    .unwrap()
    .iter()
    .map(|r| (r.get(0), r.get(1), r.get(2)))
    .collect()
}

fn is_script(err: &Error, code: i64) -> bool {
    matches!(err, Error::Script { code: c, .. } if *c == code)
}

// ═══════════════════════════════════════════════════════════════════════════
// Identity and construction
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn identity_names_and_capabilities() {
    let h = Harness::new().await;
    let b = h.backend("emails").await;
    assert_eq!(b.kind(), "postgres");
    assert_eq!(b.queue_name(), "emails");
    assert_eq!(b.qualified_name(), "emails");
    assert_eq!(b.client_name(":w:worker"), "emails:w:worker");
    let caps = b.capabilities();
    assert!(caps.can_block_for_1ms);
    assert!(caps.maximum_block_timeout_ms >= 60_000);

    let resolved = b
        .resolve_parent(&ParentOptions {
            queue: "bull:parents".to_string(),
            id: "p1".to_string(),
            wait_children: None,
        })
        .unwrap();
    assert_eq!(resolved.parent.queue_key, "parents");
    assert_eq!(resolved.parent.id, "p1");
    assert_eq!(resolved.parent_key, "parents:p1");
    assert!(b
        .resolve_parent(&ParentOptions {
            queue: String::new(),
            id: "p1".to_string(),
            wait_children: None,
        })
        .is_err());
    assert!(b.as_any().downcast_ref::<PostgresBackend>().is_some());
    h.finish().await;
}

#[tokio::test]
async fn invalid_configuration_is_rejected() {
    let h = Harness::new().await;
    for name in ["", "a:b"] {
        let err = h.factory.create(name, BackendOptions::default()).await;
        assert!(matches!(err, Err(Error::InvalidConfig(_))), "{name:?}");
    }
    h.finish().await;

    for options in [
        PostgresOptions::default(),
        PostgresOptions::new(pg_url()).schema("bad-schema"),
        PostgresOptions::new("not a url"),
        PostgresOptions::new(pg_url()).max_connections(0),
    ] {
        let factory = PostgresBackendFactory::new(options);
        let result =
            bullmq::backend::BackendFactory::create(&factory, "q", BackendOptions::default()).await;
        assert!(matches!(result, Err(Error::InvalidConfig(_))));
    }
}

#[tokio::test]
async fn transient_errors_are_detected() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let transient = Error::Backend {
        backend: "postgres",
        message: "boom".to_string(),
        transient: true,
    };
    let permanent = Error::Backend {
        backend: "postgres",
        message: "boom".to_string(),
        transient: false,
    };
    assert!(b.is_transient_error(&transient));
    assert!(!b.is_transient_error(&permanent));
    assert!(!b.is_transient_error(&Error::from_script_code(-1)));

    // A server that is not there is a transient failure.
    let down = PostgresBackendFactory::new(
        PostgresOptions::new("postgres://postgres:postgres@127.0.0.1:1/none")
            .acquire_timeout(Duration::from_secs(2)),
    );
    let backend = bullmq::backend::BackendFactory::create(&down, "q", BackendOptions::default())
        .await
        .unwrap();
    let err = backend.wait_until_ready().await.unwrap_err();
    assert!(backend.is_transient_error(&err), "{err:?}");
    backend.close().await.unwrap();
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Migrations
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn migrations_are_idempotent_and_recorded_like_the_other_ports() {
    let h = Harness::new().await;
    let options = PostgresOptions::new(pg_url()).schema(&h.schema);
    migrate(&options).await.unwrap();
    migrate(&options).await.unwrap();

    let rows = ledger(&h.admin, &h.schema).await;
    assert_eq!(rows.len(), 13);
    assert_eq!(rows[0].1, "0001_schema");
    assert_eq!(rows[12].1, "0013_get_range_ascending");
    for (i, (version, name, min_client)) in rows.iter().enumerate() {
        assert_eq!(*version as usize, i + 1);
        assert!(name.starts_with(&format!("{:04}_", version)));
        assert_eq!(*min_client, 6);
    }

    // A backend on the migrated schema works and applies nothing more.
    let b = h.queue().await;
    b.add_job(&job("a", json!({}))).await.unwrap();
    assert_eq!(ledger(&h.admin, &h.schema).await.len(), 13);
    h.finish().await;
}

#[tokio::test]
async fn concurrent_migrations_are_serialized() {
    let h = Harness::new().await;
    let options = PostgresOptions::new(pg_url()).schema(&h.schema);
    let mut tasks = Vec::new();
    for _ in 0..8 {
        let options = options.clone();
        tasks.push(tokio::spawn(async move { migrate(&options).await }));
    }
    for t in tasks {
        t.await.unwrap().unwrap();
    }
    assert_eq!(ledger(&h.admin, &h.schema).await.len(), 13);

    // Backends racing to prepare the same fresh schema do not fail either.
    let h2 = Harness::new().await;
    let mut tasks = Vec::new();
    for i in 0..6 {
        let b = h2.backend(&format!("race-{i}")).await;
        tasks.push(tokio::spawn(async move { b.wait_until_ready().await }));
    }
    for t in tasks {
        t.await.unwrap().unwrap();
    }
    h2.finish().await;
    h.finish().await;
}

#[tokio::test]
async fn migrations_apply_only_what_the_ledger_lacks() {
    let h = Harness::new().await;
    let options = PostgresOptions::new(pg_url()).schema(&h.schema);
    migrate(&options).await.unwrap();
    sqlx::query(&format!(
        "DELETE FROM \"{}\".migration WHERE version > 11",
        h.schema
    ))
    .execute(&h.admin)
    .await
    .unwrap();
    migrate(&options).await.unwrap();
    assert_eq!(ledger(&h.admin, &h.schema).await.len(), 13);
    h.finish().await;
}

#[tokio::test]
async fn a_schema_requiring_a_newer_client_is_refused() {
    let h = Harness::new().await;
    let options = PostgresOptions::new(pg_url()).schema(&h.schema);
    migrate(&options).await.unwrap();
    sqlx::query(&format!(
        "INSERT INTO \"{}\".migration (version, name, min_client_version) VALUES (99, '0099_future', 99)",
        h.schema
    ))
    .execute(&h.admin)
    .await
    .unwrap();

    let err = migrate(&options).await.unwrap_err();
    assert!(
        matches!(err, Error::InvalidConfig(ref m) if m.contains("major version 99")),
        "{err:?}"
    );
    let b = h.backend(&Harness::queue_name()).await;
    let err = b.wait_until_ready().await.unwrap_err();
    assert!(matches!(err, Error::InvalidConfig(_)), "{err:?}");
    h.finish().await;
}

#[tokio::test]
async fn a_legacy_ledger_newer_than_this_build_is_refused() {
    let h = Harness::new().await;
    let options = PostgresOptions::new(pg_url()).schema(&h.schema);
    for stmt in [
        format!("CREATE SCHEMA IF NOT EXISTS \"{}\"", h.schema),
        format!(
            "CREATE TABLE \"{}\".bullmq_migration (version integer PRIMARY KEY, name text NOT NULL, \
             applied_at timestamptz NOT NULL DEFAULT now())",
            h.schema
        ),
        format!(
            "INSERT INTO \"{}\".bullmq_migration (version, name) VALUES (999, '0999_future')",
            h.schema
        ),
    ] {
        sqlx::query(&stmt).execute(&h.admin).await.unwrap();
    }

    let err = migrate(&options).await.unwrap_err();
    assert!(
        matches!(err, Error::InvalidConfig(ref m) if m.contains("legacy migration version 999")),
        "{err:?}"
    );
    h.finish().await;
}

#[tokio::test]
async fn skip_migrations_requires_a_migrated_schema() {
    let h = Harness::with_options(|o| o.skip_migrations(true)).await;
    let b = h.backend(&Harness::queue_name()).await;
    let err = b.add_job(&job("a", json!({}))).await.unwrap_err();
    assert!(
        matches!(err, Error::InvalidConfig(ref m) if m.contains("migrate")),
        "{err:?}"
    );

    migrate(&PostgresOptions::new(pg_url()).schema(&h.schema))
        .await
        .unwrap();
    let b = h.backend(&Harness::queue_name()).await;
    b.add_job(&job("a", json!({}))).await.unwrap();
    h.finish().await;
}

#[tokio::test]
async fn migrations_run_again_when_the_schema_was_dropped() {
    let h = Harness::new().await;
    let b = h.queue().await;
    b.add_job(&job("a", json!({}))).await.unwrap();
    sqlx::query(&format!("DROP SCHEMA \"{}\" CASCADE", h.schema))
        .execute(&h.admin)
        .await
        .unwrap();
    let fresh = h.backend(&Harness::queue_name()).await;
    fresh.wait_until_ready().await.unwrap();
    assert_eq!(ledger(&h.admin, &h.schema).await.len(), 13);
    h.finish().await;
}

#[tokio::test]
async fn a_caller_supplied_pool_is_used_and_never_closed() {
    let h = Harness::new().await;
    let schema = h.schema.clone();
    migrate(&PostgresOptions::new(pg_url()).schema(&schema))
        .await
        .unwrap();
    let path = format!("SET search_path TO \"{schema}\"");
    let pool = PgPoolOptions::new()
        .max_connections(4)
        .after_connect(move |conn, _| {
            let path = path.clone();
            Box::pin(async move {
                sqlx::query(&path).execute(conn).await?;
                Ok(())
            })
        })
        .connect(&pg_url())
        .await
        .unwrap();

    let factory =
        PostgresBackend::factory(PostgresOptions::with_pool(pool.clone()).schema(&schema));
    let b = factory
        .create("pooled", BackendOptions::default())
        .await
        .unwrap();
    let id = b.add_job(&job("a", json!({"x": 1}))).await.unwrap();
    assert_eq!(state(&b, &id).await, JobState::Waiting);
    b.close().await.unwrap();
    assert!(!pool.is_closed());
    sqlx::query("SELECT 1").execute(&pool).await.unwrap();

    // A pool whose connections do not use the schema is refused.
    let plain = PgPoolOptions::new()
        .max_connections(2)
        .connect(&pg_url())
        .await
        .unwrap();
    let factory =
        PostgresBackend::factory(PostgresOptions::with_pool(plain.clone()).schema(&schema));
    let b = factory
        .create("pooled", BackendOptions::default())
        .await
        .unwrap();
    let err = b.wait_until_ready().await.unwrap_err();
    assert!(
        matches!(err, Error::InvalidConfig(ref m) if m.contains("search_path")),
        "{err:?}"
    );
    plain.close().await;
    pool.close().await;
    h.finish().await;
}

#[tokio::test]
async fn the_owned_pool_closes_with_its_last_backend() {
    let h = Harness::new().await;
    let a = h.queue().await;
    let b = h.queue().await;
    let pool_of = |backend: &SharedBackend| {
        backend
            .as_any()
            .downcast_ref::<PostgresBackend>()
            .unwrap()
            .pool()
            .clone()
    };
    let pool = pool_of(&a);
    assert!(!pool.is_closed());
    a.close().await.unwrap();
    assert!(!pool.is_closed());
    b.close().await.unwrap();
    assert!(pool.is_closed());

    // Operations after close fail; the factory builds a new pool for a new backend.
    assert!(matches!(
        a.add_job(&job("x", json!({}))).await,
        Err(Error::ConnectionClosed)
    ));
    let c = h.queue().await;
    c.add_job(&job("x", json!({}))).await.unwrap();
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Adding jobs
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn add_job_stores_the_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let before = now_ms();
    let id = b
        .add_job(&job_opts(
            "send",
            json!({"to": "a@b.c", "n": [1, 2]}),
            |o| {
                o.attempts = Some(3);
                o.keep_logs = Some(10);
                o.remove_on_complete = Some(RemoveOnFinish::Count(5));
                o.fail_parent_on_failure = Some(true);
            },
        ))
        .await
        .unwrap();
    assert_eq!(id, "1");

    let rec = b.get_job(&id).await.unwrap().unwrap();
    assert_eq!(rec.id, "1");
    assert_eq!(rec.name, "send");
    assert_eq!(rec.data, json!({"to": "a@b.c", "n": [1, 2]}));
    assert_eq!(rec.opts.attempts, Some(3));
    assert_eq!(rec.opts.keep_logs, Some(10));
    assert_eq!(rec.opts.fail_parent_on_failure, Some(true));
    assert!(matches!(
        rec.opts.remove_on_complete,
        Some(RemoveOnFinish::Count(5))
    ));
    assert!(rec.timestamp >= before);
    assert_eq!(rec.attempts_made, 0);
    assert_eq!(rec.attempts_started, 0);
    assert_eq!(rec.processed_on, None);
    assert_eq!(rec.finished_on, None);
    assert!(rec.failed_reason.is_empty());
    assert!(rec.returnvalue.is_empty());
    assert!(rec.parent.is_none());
    assert!(rec.repeat_job_key.is_none());
    assert_eq!(state(&b, &id).await, JobState::Waiting);

    assert!(b.get_job("nope").await.unwrap().is_none());
    assert_eq!(state(&b, "nope").await, JobState::Unknown);

    let second = b.add_job(&job("send", json!(null))).await.unwrap();
    assert_eq!(second, "2");
    h.finish().await;
}

#[tokio::test]
async fn the_stored_opts_use_the_cross_port_names() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b
        .add_job(&job_opts("n", json!({}), |o| {
            o.deduplication = Some(DeduplicationOptions {
                id: "dd".to_string(),
                ttl: Some(5_000),
                ..Default::default()
            });
            o.ignore_dependency_on_failure = Some(true);
            o.job_id = Some("custom".to_string());
        }))
        .await
        .unwrap();
    assert_eq!(id, "custom");

    let stored: Value = sqlx::query_scalar(&format!(
        "SELECT opts FROM \"{}\".job WHERE queue = $1 AND id = $2",
        h.schema
    ))
    .bind(b.queue_name())
    .bind(&id)
    .fetch_one(&h.admin)
    .await
    .unwrap();
    assert_eq!(stored["deduplication"]["id"], "dd");
    assert_eq!(stored["deduplication"]["ttl"], 5_000);
    assert_eq!(stored["ignoreDependencyOnFailure"], true);
    assert!(stored.get("de").is_none());

    // A job written by another port, with a numeric backoff, reads back.
    sqlx::query(&format!(
        "UPDATE \"{}\".job SET opts = '{{\"attempts\": 2, \"backoff\": 750, \"removeOnFail\": {{\"age\": 10, \"count\": 4}}}}'::jsonb WHERE queue = $1 AND id = $2",
        h.schema
    ))
    .bind(b.queue_name())
    .bind(&id)
    .execute(&h.admin)
    .await
    .unwrap();
    let rec = b.get_job(&id).await.unwrap().unwrap();
    assert_eq!(rec.opts.attempts, Some(2));
    assert!(matches!(
        rec.opts.backoff,
        Some(bullmq::types::BackoffStrategy::Fixed(750))
    ));
    assert!(matches!(
        rec.opts.remove_on_fail,
        Some(RemoveOnFinish::Options(KeepJobs {
            age: Some(10),
            count: Some(4),
            ..
        }))
    ));
    h.finish().await;
}

#[tokio::test]
async fn a_custom_job_id_is_added_once() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let first = b
        .add_job(&job_opts("a", json!({"v": 1}), |o| {
            o.job_id = Some("same".into())
        }))
        .await
        .unwrap();
    let again = b
        .add_job(&job_opts("b", json!({"v": 2}), |o| {
            o.job_id = Some("same".into())
        }))
        .await
        .unwrap();
    assert_eq!(first, "same");
    assert_eq!(again, "same");
    let rec = b.get_job("same").await.unwrap().unwrap();
    assert_eq!(rec.name, "a");
    assert_eq!(rec.data, json!({"v": 1}));
    assert_eq!(count(&b, "waiting").await, 1);
    h.finish().await;
}

#[tokio::test]
async fn add_jobs_adds_many_in_order() {
    let h = Harness::new().await;
    let b = h.queue().await;
    assert!(b.add_jobs(&[]).await.unwrap().is_empty());

    let jobs: Vec<NewJob> = (0..5).map(|i| job("bulk", json!({ "i": i }))).collect();
    let ids = b.add_jobs(&jobs).await.unwrap();
    assert_eq!(ids, vec!["1", "2", "3", "4", "5"]);
    assert_eq!(count(&b, "waiting").await, 5);

    // They are fetched first in, first out.
    for i in 0..5 {
        let rec = fetch(&b, "t").await.unwrap();
        assert_eq!(rec.data, json!({ "i": i }));
    }
    h.finish().await;
}

#[tokio::test]
async fn add_jobs_with_a_missing_parent_adds_none() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let ok = job("ok", json!({}));
    let orphan = job_opts("orphan", json!({}), |o| {
        o.parent = Some(ParentOptions {
            queue: b.queue_name().to_string(),
            id: "missing".to_string(),
            wait_children: None,
        });
    });
    let err = b.add_jobs(&[ok, orphan]).await.unwrap_err();
    assert!(is_script(&err, -5), "{err:?}");
    assert_eq!(count(&b, "waiting").await, 0);

    let orphan = job_opts("orphan", json!({}), |o| {
        o.parent = Some(ParentOptions {
            queue: b.queue_name().to_string(),
            id: "missing".to_string(),
            wait_children: None,
        });
    });
    let err = b.add_job(&orphan).await.unwrap_err();
    assert!(is_script(&err, -5), "{err:?}");
    h.finish().await;
}

#[tokio::test]
async fn lifo_priority_and_delay_route_the_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let first = b.add_job(&job("first", json!({}))).await.unwrap();
    let second = b.add_job(&job("second", json!({}))).await.unwrap();
    let last_in = b
        .add_job(&job_opts("lifo", json!({}), |o| o.lifo = Some(true)))
        .await
        .unwrap();
    let low = b
        .add_job(&job_opts("low", json!({}), |o| o.priority = Some(10)))
        .await
        .unwrap();
    let high = b
        .add_job(&job_opts("high", json!({}), |o| o.priority = Some(1)))
        .await
        .unwrap();
    let delayed = b
        .add_job(&job_opts("later", json!({}), |o| o.delay = Some(60_000)))
        .await
        .unwrap();

    assert_eq!(state(&b, &low).await, JobState::Prioritized);
    assert_eq!(state(&b, &delayed).await, JobState::Delayed);
    assert_eq!(state(&b, &first).await, JobState::Waiting);

    // Unprioritized jobs go first (lifo before fifo), then by priority.
    let mut order = Vec::new();
    while let Some(rec) = fetch(&b, "t").await {
        order.push(rec.id);
    }
    assert_eq!(order, vec![last_in, first, second, high, low]);
    h.finish().await;
}

#[tokio::test]
async fn deduplication_returns_the_existing_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let dedup = |ttl: Option<u64>| {
        job_opts("d", json!({}), move |o| {
            o.deduplication = Some(DeduplicationOptions {
                id: "once".to_string(),
                ttl,
                ..Default::default()
            });
        })
    };
    let first = b.add_job(&dedup(None)).await.unwrap();
    let second = b.add_job(&dedup(None)).await.unwrap();
    assert_eq!(first, second);
    assert_eq!(count(&b, "waiting").await, 1);
    assert_eq!(
        b.get_deduplication_job_id("once").await.unwrap().as_deref(),
        Some(first.as_str())
    );
    assert_eq!(
        b.get_job(&first)
            .await
            .unwrap()
            .unwrap()
            .deduplication_id
            .as_deref(),
        Some("once")
    );

    assert!(!b
        .remove_deduplication_key("once", "other-job")
        .await
        .unwrap());
    assert!(b.remove_deduplication_key("once", &first).await.unwrap());
    assert!(b.get_deduplication_job_id("once").await.unwrap().is_none());
    let third = b.add_job(&dedup(None)).await.unwrap();
    assert_ne!(third, first);

    assert!(b.delete_deduplication_key("once").await.unwrap());
    assert!(!b.delete_deduplication_key("once").await.unwrap());
    assert!(b
        .get_deduplication_job_id("unknown")
        .await
        .unwrap()
        .is_none());

    // A TTL makes the key expire. It is long enough that a slow runner does
    // not let it lapse between the first two adds.
    let short = b.add_job(&dedup(Some(1_000))).await.unwrap();
    assert_eq!(b.add_job(&dedup(Some(1_000))).await.unwrap(), short);
    tokio::time::sleep(Duration::from_millis(1_300)).await;
    assert!(b.get_deduplication_job_id("once").await.unwrap().is_none());
    let after = b.add_job(&dedup(Some(1_000))).await.unwrap();
    assert_ne!(after, short);
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Fetching and finishing
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn move_to_active_locks_the_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b.add_job(&job("a", json!({"k": "v"}))).await.unwrap();
    let res = b.move_to_active(&active_opts("tok")).await.unwrap();
    let rec = res.job.unwrap();
    assert_eq!(rec.id, id);
    assert_eq!(rec.data, json!({"k": "v"}));
    assert_eq!(rec.attempts_started, 1);
    assert_eq!(rec.processed_by.as_deref(), Some("w1"));
    assert!(rec.processed_on.unwrap() > 0);
    assert_eq!(state(&b, &id).await, JobState::Active);
    assert_eq!(count(&b, "active").await, 1);

    // Nothing else to fetch: an empty queue.
    let res = b.move_to_active(&active_opts("tok2")).await.unwrap();
    assert!(res.job.is_none());
    assert_eq!(res.rate_limit_delay, 0);
    assert_eq!(res.next_delayed_at, 0);
    h.finish().await;
}

#[tokio::test]
async fn move_to_active_reports_the_next_delayed_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let before = now_ms();
    b.add_job(&job_opts("later", json!({}), |o| o.delay = Some(5_000)))
        .await
        .unwrap();
    let res = b.move_to_active(&active_opts("t")).await.unwrap();
    assert!(res.job.is_none());
    assert!(res.next_delayed_at >= before + 5_000, "{res:?}");
    assert!(res.next_delayed_at <= now_ms() + 5_000);
    assert_eq!(res.rate_limit_delay, 0);
    h.finish().await;
}

#[tokio::test]
async fn a_set_rate_limit_is_reported_by_move_to_active() {
    let h = Harness::new().await;
    let b = h.queue().await;
    b.add_job(&job("a", json!({}))).await.unwrap();
    assert_eq!(b.get_rate_limit_ttl(0).await.unwrap(), -2);
    assert!(!b.remove_rate_limit().await.unwrap());
    assert!(b.set_rate_limit(0).await.is_err());

    b.set_rate_limit(5_000).await.unwrap();
    let ttl = b.get_rate_limit_ttl(0).await.unwrap();
    assert!((1..=5_000).contains(&ttl), "{ttl}");
    let limited = MoveToActiveOptions {
        limiter: Some(RateLimiterOptions {
            max: 1,
            duration: 1_000,
        }),
        ..active_opts("t")
    };
    let res = b.move_to_active(&limited).await.unwrap();
    assert!(res.job.is_none());
    assert!(
        res.rate_limit_delay > 0 && res.rate_limit_delay <= 5_000,
        "{res:?}"
    );

    assert!(b.remove_rate_limit().await.unwrap());
    assert_eq!(b.get_rate_limit_ttl(0).await.unwrap(), -2);
    assert!(fetch(&b, "t").await.is_some());
    h.finish().await;
}

#[tokio::test]
async fn the_worker_limiter_throttles_fetching() {
    let h = Harness::new().await;
    let b = h.queue().await;
    for _ in 0..3 {
        b.add_job(&job("a", json!({}))).await.unwrap();
    }
    let limited = MoveToActiveOptions {
        limiter: Some(RateLimiterOptions {
            max: 1,
            duration: 5_000,
        }),
        ..active_opts("t")
    };
    assert!(b.move_to_active(&limited).await.unwrap().job.is_some());
    let res = b.move_to_active(&limited).await.unwrap();
    assert!(res.job.is_none());
    assert!(res.rate_limit_delay > 0, "{res:?}");
    assert!(b.get_rate_limit_ttl(1).await.unwrap() > 0);
    assert_eq!(b.get_rate_limit_ttl(5).await.unwrap(), 0);
    h.finish().await;
}

#[tokio::test]
async fn fetch_next_reports_the_rate_limit() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let first = b.add_job(&job("a", json!({}))).await.unwrap();
    let second = b.add_job(&job("b", json!({}))).await.unwrap();
    fetch(&b, "t").await.unwrap();
    b.set_rate_limit(2_000).await.unwrap();

    let mut opts = finish_opts("t");
    opts.fetch_next = true;
    opts.limiter = Some(RateLimiterOptions {
        max: 1,
        duration: 1_000,
    });
    let res = b.move_to_completed(&first, "null", &opts).await.unwrap();
    let next = res.next.unwrap();
    assert!(next.job.is_none());
    assert!(
        next.rate_limit_delay > 0 && next.rate_limit_delay <= 2_000,
        "{next:?}"
    );
    assert_eq!(state(&b, &second).await, JobState::Waiting);
    h.finish().await;
}

#[tokio::test]
async fn global_concurrency_limits_active_jobs() {
    let h = Harness::new().await;
    let b = h.queue().await;
    b.set_queue_meta(&[("concurrency".to_string(), "1".to_string())])
        .await
        .unwrap();
    for _ in 0..2 {
        b.add_job(&job("a", json!({}))).await.unwrap();
    }
    assert!(!b.is_maxed().await.unwrap());
    let rec = fetch(&b, "t1").await.unwrap();
    assert!(b.is_maxed().await.unwrap());
    assert!(fetch(&b, "t2").await.is_none());

    b.move_to_completed(&rec.id, "1", &finish_opts("t1"))
        .await
        .unwrap();
    assert!(!b.is_maxed().await.unwrap());
    assert!(fetch(&b, "t2").await.is_some());
    h.finish().await;
}

#[tokio::test]
async fn move_to_completed_records_the_result() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b.add_job(&job("a", json!({}))).await.unwrap();
    fetch(&b, "tok").await.unwrap();

    let res = b
        .move_to_completed(&id, "{\"ok\":true}", &finish_opts("tok"))
        .await
        .unwrap();
    assert!(res.finished_on > 0);
    assert!(res.next.is_none());
    assert_eq!(state(&b, &id).await, JobState::Completed);
    let rec = b.get_job(&id).await.unwrap().unwrap();
    assert_eq!(
        serde_json::from_str::<Value>(&rec.returnvalue).unwrap(),
        json!({"ok": true})
    );
    assert_eq!(rec.finished_on, Some(res.finished_on));
    assert_eq!(rec.attempts_made, 1);
    h.finish().await;
}

#[tokio::test]
async fn finishing_reports_the_shared_error_codes() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b.add_job(&job("a", json!({}))).await.unwrap();

    // Not active yet.
    let err = b
        .move_to_completed(&id, "1", &finish_opts("tok"))
        .await
        .unwrap_err();
    assert!(
        matches!(err, Error::JobNotInState(ref i, ref s) if i == &id && s == "active"),
        "{err:?}"
    );
    // Missing job.
    let err = b
        .move_to_completed("zzz", "1", &finish_opts("tok"))
        .await
        .unwrap_err();
    assert!(
        matches!(err, Error::JobNotFound(ref i) if i == "zzz"),
        "{err:?}"
    );

    fetch(&b, "tok").await.unwrap();
    // Another token holds the lock.
    let err = b
        .move_to_completed(&id, "1", &finish_opts("other"))
        .await
        .unwrap_err();
    assert!(is_script(&err, -6), "{err:?}");
    let err = b
        .move_to_failed(&id, &failure("x"), &finish_opts("other"))
        .await
        .unwrap_err();
    assert!(is_script(&err, -6), "{err:?}");

    // The token "0" skips the lock check.
    b.move_to_completed(&id, "1", &finish_opts(""))
        .await
        .unwrap();
    assert_eq!(state(&b, &id).await, JobState::Completed);
    h.finish().await;
}

#[tokio::test]
async fn move_to_completed_fetches_the_next_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let first = b.add_job(&job("a", json!({}))).await.unwrap();
    let second = b.add_job(&job("b", json!({}))).await.unwrap();
    fetch(&b, "tok").await.unwrap();

    let mut opts = finish_opts("tok");
    opts.fetch_next = true;
    let res = b.move_to_completed(&first, "null", &opts).await.unwrap();
    let next = res.next.unwrap().job.unwrap();
    assert_eq!(next.id, second);
    assert_eq!(state(&b, &second).await, JobState::Active);
    // The next job is locked with the same token.
    b.move_to_completed(&second, "null", &finish_opts("tok"))
        .await
        .unwrap();

    // With nothing left the fetch reports an empty queue.
    let third = b.add_job(&job("c", json!({}))).await.unwrap();
    fetch(&b, "tok").await.unwrap();
    let res = b.move_to_completed(&third, "null", &opts).await.unwrap();
    let next = res.next.unwrap();
    assert!(next.job.is_none());
    assert_eq!(next.rate_limit_delay, 0);
    h.finish().await;
}

#[tokio::test]
async fn move_to_failed_records_the_failure_and_fetches_the_next_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let first = b.add_job(&job("a", json!({}))).await.unwrap();
    let second = b.add_job(&job("b", json!({}))).await.unwrap();
    fetch(&b, "tok").await.unwrap();

    let mut opts = finish_opts("tok");
    opts.fetch_next = true;
    let res = b
        .move_to_failed(&first, &failure("it broke"), &opts)
        .await
        .unwrap();
    assert_eq!(res.next.unwrap().job.unwrap().id, second);
    assert_eq!(state(&b, &first).await, JobState::Failed);

    let rec = b.get_job(&first).await.unwrap().unwrap();
    assert_eq!(rec.failed_reason, "it broke");
    assert_eq!(
        serde_json::from_str::<Vec<String>>(&rec.stacktrace).unwrap(),
        vec!["at one", "at two"]
    );
    assert!(rec.finished_on.is_some());
    h.finish().await;
}

#[tokio::test]
async fn the_removal_policy_applies_to_finished_jobs() {
    let h = Harness::new().await;
    let b = h.queue().await;

    // Remove on complete: the job is gone straight away.
    let id = b.add_job(&job("a", json!({}))).await.unwrap();
    fetch(&b, "t").await.unwrap();
    let mut opts = finish_opts("t");
    opts.keep_jobs = Some(RemoveOnFinish::Bool(true));
    b.move_to_completed(&id, "1", &opts).await.unwrap();
    assert!(b.get_job(&id).await.unwrap().is_none());

    // A count of 0 removes only the finished job.
    let keep = b.add_job(&job("keep", json!({}))).await.unwrap();
    fetch(&b, "t").await.unwrap();
    b.move_to_completed(&keep, "1", &finish_opts("t"))
        .await
        .unwrap();
    let id = b.add_job(&job("zero", json!({}))).await.unwrap();
    fetch(&b, "t").await.unwrap();
    opts.keep_jobs = Some(RemoveOnFinish::Count(0));
    b.move_to_completed(&id, "1", &opts).await.unwrap();
    assert!(b.get_job(&id).await.unwrap().is_none());
    assert!(b.get_job(&keep).await.unwrap().is_some());

    // A count keeps the latest ones.
    let mut ids = Vec::new();
    for _ in 0..4 {
        let id = b.add_job(&job("n", json!({}))).await.unwrap();
        fetch(&b, "t").await.unwrap();
        opts.keep_jobs = Some(RemoveOnFinish::Count(2));
        b.move_to_completed(&id, "1", &opts).await.unwrap();
        ids.push(id);
    }
    assert_eq!(count(&b, "completed").await, 2);
    assert!(b.get_job(&ids[3]).await.unwrap().is_some());
    assert!(b.get_job(&ids[0]).await.unwrap().is_none());

    // Failed jobs follow the same rules.
    let id = b.add_job(&job("f", json!({}))).await.unwrap();
    fetch(&b, "t").await.unwrap();
    opts.keep_jobs = Some(RemoveOnFinish::Options(KeepJobs {
        age: None,
        count: Some(0),
        limit: None,
    }));
    b.move_to_failed(&id, &failure("x"), &opts).await.unwrap();
    assert!(b.get_job(&id).await.unwrap().is_none());
    h.finish().await;
}

#[tokio::test]
async fn metrics_are_collected_when_finishing() {
    let h = Harness::new().await;
    let b = h.queue().await;
    for i in 0..3 {
        let id = b.add_job(&job("m", json!({}))).await.unwrap();
        fetch(&b, "t").await.unwrap();
        let mut opts = finish_opts("t");
        opts.metrics = Some(MetricsOptions {
            max_data_points: 10,
        });
        if i < 2 {
            b.move_to_completed(&id, "1", &opts).await.unwrap();
        } else {
            b.move_to_failed(&id, &failure("x"), &opts).await.unwrap();
        }
    }
    let completed = b.get_metrics(JobState::Completed, 0, -1).await.unwrap();
    assert_eq!(completed.meta.count, 2);
    assert!(completed.data.len() as u64 <= completed.count.max(1));
    let failed = b.get_metrics(JobState::Failed, 0, -1).await.unwrap();
    assert_eq!(failed.meta.count, 1);

    let empty = h.queue().await;
    let none = empty.get_metrics(JobState::Completed, 0, -1).await.unwrap();
    assert_eq!(none.meta.count, 0);
    assert!(none.data.is_empty());
    h.finish().await;
}

#[tokio::test]
async fn move_to_delayed_reschedules_the_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b.add_job(&job("a", json!({}))).await.unwrap();
    fetch(&b, "tok").await.unwrap();

    let before = now_ms();
    let res = b
        .move_to_delayed(
            &id,
            "tok",
            5_000,
            &MoveToDelayedOptions {
                failure: Some(failure("retry me")),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert!(res.is_none());
    assert_eq!(state(&b, &id).await, JobState::Delayed);
    let rec = b.get_job(&id).await.unwrap().unwrap();
    assert_eq!(rec.attempts_made, 1);
    assert_eq!(rec.delay, 5_000);
    assert_eq!(rec.failed_reason, "retry me");
    assert!(b.get_delayed_count(before + 10_000).await.unwrap() >= 1);
    assert_eq!(b.get_delayed_count(before).await.unwrap(), 0);

    // skip_attempt keeps the counter; the lock is checked.
    b.promote(&id).await.unwrap();
    fetch(&b, "tok2").await.unwrap();
    let err = b
        .move_to_delayed(&id, "wrong", 100, &MoveToDelayedOptions::default())
        .await
        .unwrap_err();
    assert!(is_script(&err, -6), "{err:?}");
    b.move_to_delayed(
        &id,
        "tok2",
        100,
        &MoveToDelayedOptions {
            skip_attempt: true,
            ..Default::default()
        },
    )
    .await
    .unwrap();
    assert_eq!(b.get_job(&id).await.unwrap().unwrap().attempts_made, 1);
    h.finish().await;
}

#[tokio::test]
async fn move_to_delayed_fetches_the_next_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let first = b.add_job(&job("a", json!({}))).await.unwrap();
    let second = b.add_job(&job("b", json!({}))).await.unwrap();
    fetch(&b, "tok").await.unwrap();

    let res = b
        .move_to_delayed(
            &first,
            "tok",
            60_000,
            &MoveToDelayedOptions {
                fetch_next: true,
                lock_duration: 30_000,
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(res.unwrap().job.unwrap().id, second);
    assert_eq!(state(&b, &second).await, JobState::Active);
    h.finish().await;
}

#[tokio::test]
async fn move_to_delayed_fetches_the_next_job_with_the_empty_token() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let first = b.add_job(&job("a", json!({}))).await.unwrap();
    let second = b.add_job(&job("b", json!({}))).await.unwrap();
    fetch(&b, "tok").await.unwrap();

    // The empty token skips the lock check but still fetches, as on Redis.
    let res = b
        .move_to_delayed(
            &first,
            "",
            60_000,
            &MoveToDelayedOptions {
                fetch_next: true,
                lock_duration: 30_000,
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(res.unwrap().job.unwrap().id, second);
    h.finish().await;
}

#[tokio::test]
async fn move_job_from_active_to_wait_releases_the_job() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b.add_job(&job("a", json!({}))).await.unwrap();
    let prio = b
        .add_job(&job_opts("p", json!({}), |o| o.priority = Some(3)))
        .await
        .unwrap();
    fetch(&b, "tok").await.unwrap();
    fetch(&b, "tok").await.unwrap();

    let err = b
        .move_job_from_active_to_wait(&id, "bad")
        .await
        .unwrap_err();
    assert!(is_script(&err, -6), "{err:?}");
    let err = b
        .move_job_from_active_to_wait("missing", "tok")
        .await
        .unwrap_err();
    assert!(matches!(err, Error::JobNotFound(_)), "{err:?}");

    assert_eq!(b.move_job_from_active_to_wait(&id, "tok").await.unwrap(), 0);
    assert_eq!(state(&b, &id).await, JobState::Waiting);
    assert_eq!(b.get_job(&id).await.unwrap().unwrap().attempts_made, 0);
    assert_eq!(b.move_job_from_active_to_wait(&prio, "").await.unwrap(), 0);
    assert_eq!(state(&b, &prio).await, JobState::Prioritized);

    // The lock is gone now.
    let err = b
        .move_job_from_active_to_wait(&id, "tok")
        .await
        .unwrap_err();
    assert!(matches!(err, Error::JobLockNotExist(_)), "{err:?}");

    // An expired lease counts as missing, whoever asks, as on Redis.
    fetch(&b, "tok").await.unwrap();
    sqlx::query(&format!(
        "UPDATE \"{}\".job SET locked_until_ms = 1 WHERE id = $1",
        h.schema
    ))
    .bind(&id)
    .execute(&h.admin)
    .await
    .unwrap();
    let err = b
        .move_job_from_active_to_wait(&id, "bad")
        .await
        .unwrap_err();
    assert!(matches!(err, Error::JobLockNotExist(_)), "{err:?}");
    sqlx::query(&format!(
        "UPDATE \"{}\".job SET locked_until_ms = 32503680000000 WHERE id = $1",
        h.schema
    ))
    .bind(&id)
    .execute(&h.admin)
    .await
    .unwrap();

    // With a rate limit, it reports the remaining window.
    b.set_rate_limit(4_000).await.unwrap();
    let ttl = b.move_job_from_active_to_wait(&id, "tok").await.unwrap();
    assert!(ttl > 0 && ttl <= 4_000, "{ttl}");
    h.finish().await;
}

#[tokio::test]
async fn retry_job_and_retry_finished_job_requeue() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b.add_job(&job("a", json!({}))).await.unwrap();
    fetch(&b, "tok").await.unwrap();

    let err = b.retry_job(&id, "bad", false, None).await.unwrap_err();
    assert!(is_script(&err, -6), "{err:?}");
    b.retry_job(&id, "tok", false, Some(&failure("again")))
        .await
        .unwrap();
    assert_eq!(state(&b, &id).await, JobState::Waiting);
    assert_eq!(
        b.get_job(&id).await.unwrap().unwrap().failed_reason,
        "again"
    );

    fetch(&b, "tok").await.unwrap();
    b.move_to_failed(&id, &failure("dead"), &finish_opts("tok"))
        .await
        .unwrap();
    assert_eq!(state(&b, &id).await, JobState::Failed);

    // Retrying a job that is not completed fails.
    let err = b
        .retry_finished_job(&id, JobState::Completed, false, &RetryOptions::default())
        .await
        .unwrap_err();
    assert!(matches!(err, Error::JobNotInState(..)), "{err:?}");
    let err = b
        .retry_finished_job("nope", JobState::Failed, false, &RetryOptions::default())
        .await
        .unwrap_err();
    assert!(matches!(err, Error::JobNotFound(_)), "{err:?}");

    b.retry_finished_job(
        &id,
        JobState::Failed,
        false,
        &RetryOptions {
            reset_attempts_made: true,
            reset_attempts_started: true,
        },
    )
    .await
    .unwrap();
    assert_eq!(state(&b, &id).await, JobState::Waiting);
    let rec = b.get_job(&id).await.unwrap().unwrap();
    assert_eq!(rec.attempts_made, 0);
    assert_eq!(rec.attempts_started, 0);
    h.finish().await;
}

#[tokio::test]
async fn bulk_retry_and_promote_move_a_page_at_a_time() {
    let h = Harness::new().await;
    let b = h.queue().await;
    for _ in 0..5 {
        let id = b.add_job(&job("f", json!({}))).await.unwrap();
        fetch(&b, "t").await.unwrap();
        b.move_to_failed(&id, &failure("x"), &finish_opts("t"))
            .await
            .unwrap();
    }
    assert_eq!(count(&b, "failed").await, 5);
    let moved = b
        .retry_finished_jobs(JobState::Failed, 3, now_ms() + 1_000)
        .await
        .unwrap();
    assert_eq!(moved, 3);
    assert_eq!(count(&b, "failed").await, 2);
    assert_eq!(count(&b, "waiting").await, 3);
    let moved = b
        .retry_finished_jobs(JobState::Failed, 10, now_ms() + 1_000)
        .await
        .unwrap();
    assert_eq!(moved, 2);
    assert_eq!(
        b.retry_finished_jobs(JobState::Failed, 10, now_ms() + 1_000)
            .await
            .unwrap(),
        0
    );

    for _ in 0..4 {
        b.add_job(&job_opts("d", json!({}), |o| o.delay = Some(60_000)))
            .await
            .unwrap();
    }
    assert_eq!(b.promote_jobs(3).await.unwrap(), 3);
    assert_eq!(count(&b, "delayed").await, 1);
    assert_eq!(b.promote_jobs(3).await.unwrap(), 1);
    assert_eq!(b.promote_jobs(3).await.unwrap(), 0);
    h.finish().await;
}

#[tokio::test]
async fn promote_change_delay_and_change_priority() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let delayed = b
        .add_job(&job_opts("d", json!({}), |o| o.delay = Some(60_000)))
        .await
        .unwrap();
    let waiting = b.add_job(&job("w", json!({}))).await.unwrap();

    b.change_delay(&delayed, 120_000).await.unwrap();
    assert_eq!(b.get_job(&delayed).await.unwrap().unwrap().delay, 120_000);
    let err = b.change_delay(&waiting, 1).await.unwrap_err();
    assert!(matches!(err, Error::JobNotInState(..)), "{err:?}");
    let err = b.change_delay("nope", 1).await.unwrap_err();
    assert!(matches!(err, Error::JobNotFound(_)), "{err:?}");

    b.change_priority(&waiting, 7, false).await.unwrap();
    assert_eq!(state(&b, &waiting).await, JobState::Prioritized);
    b.change_priority(&waiting, 0, true).await.unwrap();
    assert_eq!(state(&b, &waiting).await, JobState::Waiting);
    let err = b.change_priority("nope", 1, false).await.unwrap_err();
    assert!(matches!(err, Error::JobNotFound(_)), "{err:?}");

    b.promote(&delayed).await.unwrap();
    assert_eq!(state(&b, &delayed).await, JobState::Waiting);
    let err = b.promote(&delayed).await.unwrap_err();
    assert!(matches!(err, Error::JobNotInState(..)), "{err:?}");
    let err = b.promote("nope").await.unwrap_err();
    assert!(matches!(err, Error::JobNotFound(_)), "{err:?}");
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Locks and stalled jobs
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn locks_are_extended_by_their_owner() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let first = b.add_job(&job("a", json!({}))).await.unwrap();
    let second = b.add_job(&job("b", json!({}))).await.unwrap();
    fetch(&b, "t1").await.unwrap();
    fetch(&b, "t2").await.unwrap();

    b.extend_lock(&first, "t1", 60_000).await.unwrap();
    let err = b.extend_lock(&first, "wrong", 60_000).await.unwrap_err();
    assert!(matches!(err, Error::JobLockNotExist(_)), "{err:?}");
    assert!(matches!(
        b.extend_lock("nope", "t1", 1_000).await,
        Err(Error::JobLockNotExist(_))
    ));

    assert!(b.extend_locks(&[], 1_000).await.unwrap().is_empty());
    let failed = b
        .extend_locks(
            &[
                JobLock {
                    job_id: first.clone(),
                    token: "t1".into(),
                },
                JobLock {
                    job_id: second.clone(),
                    token: "bad".into(),
                },
                JobLock {
                    job_id: "ghost".into(),
                    token: "t".into(),
                },
            ],
            60_000,
        )
        .await
        .unwrap();
    assert_eq!(failed, vec![second, "ghost".to_string()]);
    h.finish().await;
}

#[tokio::test]
async fn stalled_jobs_are_recovered_in_two_passes() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b.add_job(&job("a", json!({}))).await.unwrap();
    b.move_to_active(&MoveToActiveOptions {
        token: "t".into(),
        lock_duration: 1,
        worker_name: None,
        limiter: None,
    })
    .await
    .unwrap()
    .job
    .unwrap();
    tokio::time::sleep(Duration::from_millis(50)).await;

    // The passes are throttled by the interval.
    let opts = StalledOptions {
        max_stalled_count: 1,
        interval: 5,
    };
    // The first pass marks the job, the second reclaims it.
    assert!(b.move_stalled_jobs_to_wait(&opts).await.unwrap().is_empty());
    tokio::time::sleep(Duration::from_millis(30)).await;
    let stalled = b.move_stalled_jobs_to_wait(&opts).await.unwrap();
    assert_eq!(stalled, vec![id.clone()]);
    assert_eq!(state(&b, &id).await, JobState::Waiting);
    assert_eq!(b.get_job(&id).await.unwrap().unwrap().stalled_counter, 1);

    // A job that stalls more than allowed is failed once a worker picks it up.
    b.move_to_active(&MoveToActiveOptions {
        token: "t".into(),
        lock_duration: 1,
        worker_name: None,
        limiter: None,
    })
    .await
    .unwrap();
    tokio::time::sleep(Duration::from_millis(50)).await;
    b.move_stalled_jobs_to_wait(&opts).await.unwrap();
    tokio::time::sleep(Duration::from_millis(30)).await;
    b.move_stalled_jobs_to_wait(&opts).await.unwrap();
    let rec = b.get_job(&id).await.unwrap().unwrap();
    assert_eq!(rec.stalled_counter, 2);
    assert_eq!(
        rec.deferred_failure.as_deref(),
        Some("job stalled more than allowable limit")
    );
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Administration
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn pause_flags_the_queue() {
    let h = Harness::new().await;
    let b = h.queue().await;
    assert!(!b.is_paused().await.unwrap());
    let id = b.add_job(&job("a", json!({}))).await.unwrap();
    b.pause(true).await.unwrap();
    assert!(b.is_paused().await.unwrap());
    // As on Redis, the jobs keep counting as waiting.
    assert_eq!(count(&b, "waiting").await, 1);
    assert_eq!(count(&b, "paused").await, 0);
    assert!(fetch(&b, "t").await.is_none());
    assert_eq!(
        b.get_queue_meta_field("paused").await.unwrap().as_deref(),
        Some("1")
    );

    b.pause(false).await.unwrap();
    assert!(!b.is_paused().await.unwrap());
    assert_eq!(fetch(&b, "t").await.unwrap().id, id);
    h.finish().await;
}

#[tokio::test]
async fn drain_removes_waiting_and_optionally_delayed_jobs() {
    let h = Harness::new().await;
    let b = h.queue().await;
    b.add_job(&job("w", json!({}))).await.unwrap();
    b.add_job(&job_opts("p", json!({}), |o| o.priority = Some(2)))
        .await
        .unwrap();
    b.add_job(&job_opts("d", json!({}), |o| o.delay = Some(60_000)))
        .await
        .unwrap();
    let active = b.add_job(&job("a", json!({}))).await.unwrap();
    // Fetch order: waiting first, so use a fresh queue state for the active one.
    let rec = fetch(&b, "t").await.unwrap();
    assert_ne!(rec.id, active);

    b.drain(false).await.unwrap();
    assert_eq!(count(&b, "waiting").await, 0);
    assert_eq!(count(&b, "prioritized").await, 0);
    assert_eq!(count(&b, "delayed").await, 1);
    assert_eq!(count(&b, "active").await, 1);
    b.drain(true).await.unwrap();
    assert_eq!(count(&b, "delayed").await, 0);
    assert_eq!(count(&b, "active").await, 1);
    h.finish().await;
}

#[tokio::test]
async fn clean_removes_finished_jobs_older_than_a_timestamp() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let mut ids = Vec::new();
    for _ in 0..4 {
        let id = b.add_job(&job("c", json!({}))).await.unwrap();
        fetch(&b, "t").await.unwrap();
        b.move_to_completed(&id, "1", &finish_opts("t"))
            .await
            .unwrap();
        ids.push(id);
    }
    let f = b.add_job(&job("f", json!({}))).await.unwrap();
    fetch(&b, "t").await.unwrap();
    b.move_to_failed(&f, &failure("x"), &finish_opts("t"))
        .await
        .unwrap();

    assert!(b
        .clean_jobs(JobState::Completed, 1, 0)
        .await
        .unwrap()
        .is_empty());
    let removed = b
        .clean_jobs(JobState::Completed, now_ms() + 1_000, 2)
        .await
        .unwrap();
    assert_eq!(removed.len(), 2);
    assert_eq!(count(&b, "completed").await, 2);
    let removed = b
        .clean_jobs(JobState::Completed, now_ms() + 1_000, 0)
        .await
        .unwrap();
    assert_eq!(removed.len(), 2);
    assert_eq!(count(&b, "completed").await, 0);
    assert_eq!(count(&b, "failed").await, 1);
    assert_eq!(
        b.clean_jobs(JobState::Failed, now_ms() + 1_000, 0)
            .await
            .unwrap(),
        vec![f]
    );

    b.add_job(&job("w", json!({}))).await.unwrap();
    assert_eq!(
        b.clean_jobs(JobState::Waiting, now_ms() + 1_000, 0)
            .await
            .unwrap()
            .len(),
        1
    );
    h.finish().await;
}

#[tokio::test]
async fn obliterate_removes_the_queue() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let other = h.queue().await;
    other.add_job(&job("keep", json!({}))).await.unwrap();
    for _ in 0..5 {
        b.add_job(&job("a", json!({}))).await.unwrap();
    }
    b.add_job(&job_opts("d", json!({}), |o| o.delay = Some(60_000)))
        .await
        .unwrap();
    b.set_queue_meta(&[("x".into(), "1".into())]).await.unwrap();

    // It must be paused first.
    let err = b.obliterate(false, 10).await.unwrap_err();
    assert!(is_script(&err, -1), "{err:?}");
    b.pause(true).await.unwrap();
    let rec_id = {
        b.pause(false).await.unwrap();
        let rec = fetch(&b, "t").await.unwrap();
        b.pause(true).await.unwrap();
        rec.id
    };
    // And have no active jobs, unless forced.
    let err = b.obliterate(false, 10).await.unwrap_err();
    assert!(is_script(&err, -2), "{err:?}");
    assert!(b.get_job(&rec_id).await.unwrap().is_some());

    // In pages, with a cursor.
    let mut calls = 0;
    loop {
        calls += 1;
        if b.obliterate(true, 2).await.unwrap() == 0 {
            break;
        }
        assert!(calls < 20);
    }
    assert!(calls > 1);
    assert_eq!(
        b.get_counts(&types(&["waiting", "active", "delayed"]))
            .await
            .unwrap(),
        vec![0, 0, 0]
    );
    assert!(b.get_queue_meta().await.unwrap().is_empty());
    assert_eq!(count(&other, "waiting").await, 1);
    h.finish().await;
}

#[tokio::test]
async fn remove_deletes_unlocked_jobs() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b.add_job(&job("a", json!({}))).await.unwrap();
    let locked = b.add_job(&job("b", json!({}))).await.unwrap();
    fetch(&b, "t").await.unwrap(); // `a` becomes active (locked)
    assert!(!b.remove(&id, false).await.unwrap());
    assert!(b.get_job(&id).await.unwrap().is_some());

    assert!(b.remove(&locked, false).await.unwrap());
    assert!(b.get_job(&locked).await.unwrap().is_none());
    // A job that does not exist counts as removed.
    assert!(b.remove("ghost", false).await.unwrap());
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Queries
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn counts_ranges_and_jobs() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let w1 = b.add_job(&job("w1", json!({}))).await.unwrap();
    let w2 = b.add_job(&job("w2", json!({}))).await.unwrap();
    let w3 = b.add_job(&job("w3", json!({}))).await.unwrap();
    let p1 = b
        .add_job(&job_opts("p1", json!({}), |o| o.priority = Some(2)))
        .await
        .unwrap();
    let p2 = b
        .add_job(&job_opts("p2", json!({}), |o| o.priority = Some(1)))
        .await
        .unwrap();
    let d1 = b
        .add_job(&job_opts("d1", json!({}), |o| o.delay = Some(10_000)))
        .await
        .unwrap();
    let d2 = b
        .add_job(&job_opts("d2", json!({}), |o| o.delay = Some(20_000)))
        .await
        .unwrap();

    let counts = b
        .get_counts(&types(&[
            "wait",
            "waiting",
            "prioritized",
            "delayed",
            "active",
            "completed",
            "failed",
            "waiting-children",
            "paused",
            "unknown",
        ]))
        .await
        .unwrap();
    assert_eq!(counts, vec![3, 3, 2, 2, 0, 0, 0, 0, 0, 0]);
    assert_eq!(
        b.get_counts_per_priority(&[0, 1, 2, 3]).await.unwrap(),
        vec![3, 1, 1, 0]
    );
    assert!(b.get_counts_per_priority(&[]).await.unwrap().is_empty());

    // Newest first by default for the lists, ascending reverses them.
    assert_eq!(
        b.get_ranges(&types(&["wait"]), 0, -1, false).await.unwrap(),
        vec![w3.clone(), w2.clone(), w1.clone()]
    );
    assert_eq!(
        b.get_ranges(&types(&["wait"]), 0, -1, true).await.unwrap(),
        vec![w1.clone(), w2.clone(), w3.clone()]
    );
    assert_eq!(
        b.get_ranges(&types(&["wait"]), 0, 0, true).await.unwrap(),
        vec![w1.clone()]
    );
    assert_eq!(
        b.get_ranges(&types(&["wait"]), 1, 1, true).await.unwrap(),
        vec![w2.clone()]
    );
    assert_eq!(
        b.get_ranges(&types(&["prioritized"]), 0, -1, true)
            .await
            .unwrap(),
        vec![p2.clone(), p1.clone()]
    );
    assert_eq!(
        b.get_ranges(&types(&["delayed"]), 0, -1, true)
            .await
            .unwrap(),
        vec![d1.clone(), d2.clone()]
    );
    assert_eq!(
        b.get_ranges(&types(&["delayed"]), 0, -1, false)
            .await
            .unwrap(),
        vec![d2.clone(), d1.clone()]
    );
    assert!(b
        .get_ranges(&types(&["paused"]), 0, -1, false)
        .await
        .unwrap()
        .is_empty());

    // Several types in turn, each id once.
    let both = b
        .get_ranges(&types(&["wait", "waiting", "delayed"]), 0, -1, true)
        .await
        .unwrap();
    assert_eq!(
        both,
        vec![w1.clone(), w2.clone(), w3.clone(), d1.clone(), d2.clone()]
    );

    let jobs = b
        .get_jobs(&types(&["prioritized", "wait"]), 0, 1, true)
        .await
        .unwrap();
    let names: Vec<&str> = jobs.iter().map(|j| j.name.as_str()).collect();
    assert_eq!(names, vec!["p2", "p1", "w1", "w2"]);

    assert_eq!(state(&b, &p1).await, JobState::Prioritized);
    assert_eq!(state(&b, &d1).await, JobState::Delayed);
    assert_eq!(state(&b, &w1).await, JobState::Waiting);
    h.finish().await;
}

#[tokio::test]
async fn states_of_the_whole_lifecycle() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let ok = b.add_job(&job("ok", json!({}))).await.unwrap();
    let ko = b.add_job(&job("ko", json!({}))).await.unwrap();
    let act = b.add_job(&job("act", json!({}))).await.unwrap();
    fetch(&b, "t").await.unwrap();
    b.move_to_completed(&ok, "1", &finish_opts("t"))
        .await
        .unwrap();
    fetch(&b, "t").await.unwrap();
    b.move_to_failed(&ko, &failure("x"), &finish_opts("t"))
        .await
        .unwrap();
    fetch(&b, "t").await.unwrap();

    assert_eq!(state(&b, &ok).await, JobState::Completed);
    assert_eq!(state(&b, &ko).await, JobState::Failed);
    assert_eq!(state(&b, &act).await, JobState::Active);
    assert_eq!(
        b.get_ranges(&types(&["completed"]), 0, -1, true)
            .await
            .unwrap(),
        vec![ok]
    );
    assert_eq!(
        b.get_ranges(&types(&["failed"]), 0, -1, true)
            .await
            .unwrap(),
        vec![ko]
    );
    assert_eq!(
        b.get_ranges(&types(&["active"]), 0, -1, true)
            .await
            .unwrap(),
        vec![act]
    );
    h.finish().await;
}

#[tokio::test]
async fn logs_progress_and_data() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let id = b.add_job(&job("a", json!({"v": 1}))).await.unwrap();

    for i in 0..5 {
        assert_eq!(
            b.add_log(&id, &format!("line {i}"), None).await.unwrap(),
            i + 1
        );
    }
    let (all, total) = b.get_job_logs(&id, 0, -1).await.unwrap();
    assert_eq!(all, vec!["line 0", "line 1", "line 2", "line 3", "line 4"]);
    assert_eq!(total, 5);
    assert_eq!(
        b.get_job_logs(&id, 1, 2).await.unwrap().0,
        vec!["line 1", "line 2"]
    );
    assert_eq!(
        b.get_job_logs(&id, -2, -1).await.unwrap().0,
        vec!["line 3", "line 4"]
    );
    assert!(b.get_job_logs(&id, 3, 1).await.unwrap().0.is_empty());
    assert_eq!(b.get_job_logs(&id, 0, -1).await.unwrap().1, 5);

    // keep_logs trims the oldest.
    assert_eq!(b.add_log(&id, "line 5", Some(3)).await.unwrap(), 3);
    assert_eq!(
        b.get_job_logs(&id, 0, -1).await.unwrap().0,
        vec!["line 3", "line 4", "line 5"]
    );
    b.clear_logs(&id, Some(1)).await.unwrap();
    assert_eq!(b.get_job_logs(&id, 0, -1).await.unwrap().0, vec!["line 5"]);
    b.clear_logs(&id, None).await.unwrap();
    assert!(b.get_job_logs(&id, 0, -1).await.unwrap().0.is_empty());
    let err = b.add_log("ghost", "x", None).await.unwrap_err();
    assert!(matches!(err, Error::JobNotFound(_)), "{err:?}");

    b.update_progress(&id, &JobProgress::Number(42.0))
        .await
        .unwrap();
    assert!(matches!(
        b.get_job(&id).await.unwrap().unwrap().progress,
        JobProgress::Number(n) if (n - 42.0).abs() < f64::EPSILON
    ));
    b.update_progress(&id, &JobProgress::Object(json!({"step": 2})))
        .await
        .unwrap();
    assert!(matches!(
        b.get_job(&id).await.unwrap().unwrap().progress,
        JobProgress::Object(ref v) if v == &json!({"step": 2})
    ));
    let err = b
        .update_progress("ghost", &JobProgress::Number(1.0))
        .await
        .unwrap_err();
    assert!(matches!(err, Error::JobNotFound(_)), "{err:?}");

    b.update_data(&id, &json!({"v": 2, "list": [1, 2]}))
        .await
        .unwrap();
    assert_eq!(
        b.get_job(&id).await.unwrap().unwrap().data,
        json!({"v": 2, "list": [1, 2]})
    );
    let err = b.update_data("ghost", &json!({})).await.unwrap_err();
    assert!(matches!(err, Error::JobNotFound(_)), "{err:?}");
    h.finish().await;
}

#[tokio::test]
async fn queue_meta_roundtrip() {
    let h = Harness::new().await;
    let b = h.queue().await;
    assert!(b.get_queue_meta().await.unwrap().is_empty());
    assert!(b.get_queue_meta_field("a").await.unwrap().is_none());
    b.set_queue_meta(&[]).await.unwrap();
    b.set_queue_meta(&[("a".into(), "1".into()), ("b".into(), "two".into())])
        .await
        .unwrap();
    b.set_queue_meta(&[("a".into(), "3".into())]).await.unwrap();
    assert_eq!(
        b.get_queue_meta_field("a").await.unwrap().as_deref(),
        Some("3")
    );
    let meta = b.get_queue_meta().await.unwrap();
    assert_eq!(meta.len(), 2);
    assert_eq!(meta["b"], "two");
    b.remove_queue_meta_fields(&["a"]).await.unwrap();
    b.remove_queue_meta_fields(&[]).await.unwrap();
    assert!(b.get_queue_meta_field("a").await.unwrap().is_none());
    assert_eq!(b.get_queue_meta().await.unwrap().len(), 1);
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Flows and dependencies
// ═══════════════════════════════════════════════════════════════════════════

fn child_of(queue: &str, parent: &str, configure: impl FnOnce(&mut JobOptions)) -> NewJob {
    job_opts("child", json!({}), |o| {
        o.parent = Some(ParentOptions {
            queue: queue.to_string(),
            id: parent.to_string(),
            wait_children: None,
        });
        configure(o);
    })
}

fn entry(queue: &str, id: &str, job: NewJob, waiting_children: bool) -> FlowEntry {
    FlowEntry {
        queue_name: queue.to_string(),
        job_id: id.to_string(),
        parent_in_flow: job.opts.parent.is_some(),
        job,
        waiting_children,
    }
}

#[tokio::test]
async fn a_flow_releases_the_parent_when_its_children_finish() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let q = b.queue_name().to_string();
    let ids = b
        .add_flow(&[
            entry(&q, "parent", job("parent", json!({})), true),
            entry(&q, "c1", child_of(&q, "parent", |_| {}), false),
            entry(&q, "c2", child_of(&q, "parent", |_| {}), false),
        ])
        .await
        .unwrap();
    assert_eq!(ids, vec!["parent", "c1", "c2"]);
    assert_eq!(state(&b, "parent").await, JobState::WaitingChildren);

    let rec = b.get_job("c1").await.unwrap().unwrap();
    let parent = rec.parent.unwrap();
    assert_eq!(parent.id, "parent");
    assert_eq!(parent.queue_key, q);
    assert_eq!(
        rec.parent_key.as_deref(),
        Some(format!("{q}:parent").as_str())
    );

    let counts = b.get_dependency_counts("parent").await.unwrap();
    assert_eq!(
        (
            counts.processed,
            counts.unprocessed,
            counts.ignored,
            counts.failed
        ),
        (0, 2, 0, 0)
    );

    // Complete the first child.
    let c1 = fetch(&b, "t").await.unwrap();
    assert_eq!(c1.id, "c1");
    b.move_to_completed("c1", "{\"r\":1}", &finish_opts("t"))
        .await
        .unwrap();
    assert_eq!(state(&b, "parent").await, JobState::WaitingChildren);
    let processed = b.get_processed_children_values("parent").await.unwrap();
    assert_eq!(processed.len(), 1);
    assert_eq!(
        serde_json::from_str::<Value>(&processed[&format!("{q}:c1")]).unwrap(),
        json!({"r": 1})
    );

    // The last child releases the parent.
    fetch(&b, "t").await.unwrap();
    b.move_to_completed("c2", "2", &finish_opts("t"))
        .await
        .unwrap();
    assert_eq!(state(&b, "parent").await, JobState::Waiting);
    let counts = b.get_dependency_counts("parent").await.unwrap();
    assert_eq!((counts.processed, counts.unprocessed), (2, 0));
    h.finish().await;
}

#[tokio::test]
async fn flow_children_may_live_in_other_queues() {
    let h = Harness::new().await;
    let parents = h.queue().await;
    let children = h.queue().await;
    let (pq, cq) = (
        parents.queue_name().to_string(),
        children.queue_name().to_string(),
    );
    parents
        .add_flow(&[
            entry(&pq, "p", job("p", json!({})), true),
            entry(&cq, "k", child_of(&pq, "p", |_| {}), false),
        ])
        .await
        .unwrap();
    assert_eq!(state(&parents, "p").await, JobState::WaitingChildren);
    assert_eq!(state(&children, "k").await, JobState::Waiting);

    fetch(&children, "t").await.unwrap();
    children
        .move_to_completed("k", "1", &finish_opts("t"))
        .await
        .unwrap();
    assert_eq!(state(&parents, "p").await, JobState::Waiting);
    let deps = parents.get_dependencies("p", None).await.unwrap();
    assert!(deps.processed.unwrap().contains_key(&format!("{cq}:k")));
    h.finish().await;
}

#[tokio::test]
async fn a_flow_with_a_missing_parent_adds_nothing() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let q = b.queue_name().to_string();
    let err = b
        .add_flow(&[
            entry(&q, "ok", job("ok", json!({})), false),
            entry(&q, "orphan", child_of(&q, "absent", |_| {}), false),
        ])
        .await
        .unwrap_err();
    assert!(matches!(err, Error::Script { code: -5, .. }), "{err:?}");
    assert!(b.get_job("ok").await.unwrap().is_none());
    assert!(b.add_flow(&[]).await.unwrap().is_empty());
    h.finish().await;
}

#[tokio::test]
async fn a_root_naming_a_deduplicated_job_as_parent_is_rejected() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let q = b.queue_name().to_string();
    let dedup = |name: &str| {
        job_opts(name, json!({}), |o| {
            o.deduplication = Some(DeduplicationOptions {
                id: "once".to_string(),
                ttl: None,
                ..Default::default()
            });
        })
    };
    let existing = b.add_job(&dedup("first")).await.unwrap();

    // Root `p` deduplicates to `existing`, so it is not stored. Root `b` is
    // another tree whose parent names `p`: it is not a descendant of `p`, so
    // the missing parent is an error and the batch adds nothing.
    let mut root_b = entry(&q, "b", child_of(&q, "p", |_| {}), false);
    root_b.parent_in_flow = false;
    let err = b
        .add_flow(&[entry(&q, "p", dedup("p"), false), root_b])
        .await
        .unwrap_err();
    assert!(matches!(err, Error::Script { code: -5, .. }), "{err:?}");
    assert!(b.get_job("b").await.unwrap().is_none());
    assert!(b.get_job(&existing).await.unwrap().is_some());
    h.finish().await;
}

#[tokio::test]
async fn children_failures_follow_the_parent_policies() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let q = b.queue_name().to_string();
    b.add_flow(&[
        entry(&q, "parent", job("parent", json!({})), true),
        entry(
            &q,
            "ignored",
            child_of(&q, "parent", |o| {
                o.ignore_dependency_on_failure = Some(true)
            }),
            false,
        ),
        entry(
            &q,
            "failing",
            child_of(&q, "parent", |o| o.fail_parent_on_failure = Some(true)),
            false,
        ),
        entry(&q, "pending", child_of(&q, "parent", |_| {}), false),
    ])
    .await
    .unwrap();

    fetch(&b, "t").await.unwrap();
    b.move_to_failed("ignored", &failure("ignore me"), &finish_opts("t"))
        .await
        .unwrap();
    let reasons = b.get_ignored_children_failures("parent").await.unwrap();
    assert_eq!(reasons[&format!("{q}:ignored")], "ignore me");
    assert_eq!(state(&b, "parent").await, JobState::WaitingChildren);

    fetch(&b, "t").await.unwrap();
    b.move_to_failed("failing", &failure("fatal"), &finish_opts("t"))
        .await
        .unwrap();
    // The failure is deferred onto the parent, which fails once a worker picks it up.
    assert_eq!(state(&b, "parent").await, JobState::Waiting);
    let parent = b.get_job("parent").await.unwrap().unwrap();
    assert_eq!(
        parent.deferred_failure.as_deref(),
        Some(format!("child {q}:failing failed").as_str())
    );

    let deps = b.get_dependencies("parent", None).await.unwrap();
    assert_eq!(deps.failed.as_ref().unwrap(), &vec![format!("{q}:failing")]);
    assert_eq!(
        deps.ignored.as_ref().unwrap()[&format!("{q}:ignored")],
        "ignore me"
    );
    assert_eq!(
        deps.unprocessed.as_ref().unwrap(),
        &vec![format!("{q}:pending")]
    );
    assert!(deps.processed.as_ref().unwrap().is_empty());
    let counts = b.get_dependency_counts("parent").await.unwrap();
    assert_eq!(
        (
            counts.processed,
            counts.unprocessed,
            counts.ignored,
            counts.failed
        ),
        (0, 1, 1, 1)
    );
    h.finish().await;
}

#[tokio::test]
async fn dependencies_are_paged() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let q = b.queue_name().to_string();
    let mut entries = vec![entry(&q, "parent", job("parent", json!({})), true)];
    for i in 0..5 {
        entries.push(entry(
            &q,
            &format!("c{i}"),
            child_of(&q, "parent", |_| {}),
            false,
        ));
    }
    b.add_flow(&entries).await.unwrap();
    for i in 0..2 {
        fetch(&b, "t").await.unwrap();
        b.move_to_completed(&format!("c{i}"), &format!("{i}"), &finish_opts("t"))
            .await
            .unwrap();
    }

    let page = |cursor: u64, count: u64| DependencyPage { cursor, count };
    let first = b
        .get_dependencies(
            "parent",
            Some(&DependenciesOptions {
                unprocessed: Some(page(0, 2)),
                processed: Some(page(0, 5)),
                ..Default::default()
            }),
        )
        .await
        .unwrap();
    assert_eq!(first.unprocessed.as_ref().unwrap().len(), 2);
    // The cursor is a position among all the children: c2 and c3 are the
    // third and fourth.
    assert_eq!(first.next_unprocessed_cursor, 4);
    assert_eq!(first.processed.as_ref().unwrap().len(), 2);
    assert_eq!(first.next_processed_cursor, 0);
    assert!(first.ignored.is_none() && first.failed.is_none());

    // A child finishing between two pages does not make the next one skip a
    // child that is still pending.
    fetch(&b, "t").await.unwrap();
    b.move_to_completed("c2", "2", &finish_opts("t"))
        .await
        .unwrap();
    let second = b
        .get_dependencies(
            "parent",
            Some(&DependenciesOptions {
                unprocessed: Some(page(first.next_unprocessed_cursor, 2)),
                ..Default::default()
            }),
        )
        .await
        .unwrap();
    assert_eq!(second.unprocessed.as_ref().unwrap().len(), 1);
    assert_eq!(second.next_unprocessed_cursor, 0);
    assert!(second.processed.is_none());
    h.finish().await;
}

#[tokio::test]
async fn children_can_be_detached_and_removed() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let q = b.queue_name().to_string();
    b.add_flow(&[
        entry(&q, "parent", job("parent", json!({})), true),
        entry(&q, "c1", child_of(&q, "parent", |_| {}), false),
        entry(&q, "c2", child_of(&q, "parent", |_| {}), false),
    ])
    .await
    .unwrap();

    assert!(b
        .remove_child_dependency("c1", &format!("{q}:parent"))
        .await
        .unwrap());
    assert!(!b
        .remove_child_dependency("c1", &format!("{q}:parent"))
        .await
        .unwrap());
    assert_eq!(
        b.get_dependency_counts("parent").await.unwrap().unprocessed,
        1
    );
    assert_eq!(state(&b, "parent").await, JobState::WaitingChildren);

    // Detaching the last pending child releases the parent.
    assert!(b
        .remove_child_dependency("c2", &format!("{q}:parent"))
        .await
        .unwrap());
    assert_eq!(state(&b, "parent").await, JobState::Waiting);

    // Removing unprocessed children removes the waiting ones.
    b.add_flow(&[
        entry(&q, "p2", job("p2", json!({})), true),
        entry(&q, "d1", child_of(&q, "p2", |_| {}), false),
        entry(&q, "d2", child_of(&q, "p2", |_| {}), false),
    ])
    .await
    .unwrap();
    b.remove_unprocessed_children("p2").await.unwrap();
    assert!(b.get_job("d1").await.unwrap().is_none());
    assert!(b.get_job("d2").await.unwrap().is_none());
    assert!(b.get_job("p2").await.unwrap().is_some());
    h.finish().await;
}

#[tokio::test]
async fn a_parent_moves_itself_to_waiting_children() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let q = b.queue_name().to_string();
    // A plain job that spawns a child while it is being processed.
    b.add_job(&job("parent", json!({}))).await.unwrap();
    let parent = fetch(&b, "t").await.unwrap();
    assert!(!b
        .move_to_waiting_children(&parent.id, "t", None)
        .await
        .unwrap());
    // With nothing pending Redis answers false before any lock check.
    assert!(!b
        .move_to_waiting_children(&parent.id, "bad", None)
        .await
        .unwrap());

    b.add_job(&job_opts("kid", json!({}), |o| {
        o.parent = Some(ParentOptions {
            queue: q.clone(),
            id: parent.id.clone(),
            wait_children: None,
        });
    }))
    .await
    .unwrap();
    let key = format!("{q}:2");
    assert!(!b
        .move_to_waiting_children(&parent.id, "bad", Some("x:nonexistent"))
        .await
        .unwrap());
    assert!(b
        .move_to_waiting_children(&parent.id, "t", Some(&key))
        .await
        .unwrap());
    assert_eq!(state(&b, &parent.id).await, JobState::WaitingChildren);

    let kid = fetch(&b, "t2").await.unwrap();
    b.move_to_completed(&kid.id, "1", &finish_opts("t2"))
        .await
        .unwrap();
    assert_eq!(state(&b, &parent.id).await, JobState::Waiting);
    h.finish().await;
}

#[tokio::test]
async fn for_queue_shares_the_owners_pool() {
    let h = Harness::new().await;
    let owner = h.queue().await;
    let sibling = owner.for_queue("bull:another").unwrap();
    assert_eq!(sibling.queue_name(), "another");
    assert_eq!(sibling.kind(), "postgres");
    assert!(owner.for_queue("bull:").is_err());

    let pool_of = |b: &SharedBackend| {
        b.as_any()
            .downcast_ref::<PostgresBackend>()
            .unwrap()
            .pool()
            .clone()
    };
    // The same pool, so the owner's close covers it.
    let id = sibling.add_job(&job("s", json!({}))).await.unwrap();
    assert_eq!(count(&sibling, "waiting").await, 1);
    assert_eq!(count(&owner, "waiting").await, 0);
    assert!(std::ptr::eq(
        pool_of(&sibling).connect_options().as_ref() as *const _,
        pool_of(&owner).connect_options().as_ref() as *const _
    ));
    assert_eq!(state(&sibling, &id).await, JobState::Waiting);

    // Closing the sibling leaves the owner's pool alone; closing the owner stops the sibling.
    sibling.close().await.unwrap();
    assert!(matches!(
        sibling.add_job(&job("s", json!({}))).await,
        Err(Error::ConnectionClosed)
    ));
    owner.add_job(&job("o", json!({}))).await.unwrap();
    let sibling2 = owner.for_queue("another").unwrap();
    owner.close().await.unwrap();
    assert!(matches!(
        sibling2.add_job(&job("s", json!({}))).await,
        Err(Error::ConnectionClosed)
    ));
    h.finish().await;
}

#[tokio::test]
async fn queue_events_stop_when_the_shared_backend_is_closed() {
    let h = Harness::new().await;
    let owner = h.queue().await;
    let sibling = owner.for_queue("events-closed").unwrap();
    sibling.wait_until_ready().await.unwrap();
    let events = bullmq::QueueEvents::with_backend(
        "events-closed",
        sibling,
        bullmq::QueueEventsOptions::default(),
    )
    .await
    .unwrap();
    assert!(events.is_running());

    // Another component closes the shared backend: the listener reports the
    // error, then stops instead of leaving `next_event` waiting forever.
    owner.close().await.unwrap();
    let mut saw_error = false;
    let drained = tokio::time::timeout(Duration::from_secs(10), async {
        while let Some(entry) = events.next_event().await {
            saw_error |= matches!(entry.event, bullmq::QueueEvent::Error { .. });
        }
    })
    .await;
    assert!(drained.is_ok(), "next_event must return None once stopped");
    assert!(saw_error);
    assert!(!events.is_running());
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Job schedulers
// ═══════════════════════════════════════════════════════════════════════════

fn scheduler(id: &str, every: u64) -> NewJobScheduler {
    let now = now_ms();
    NewJobScheduler {
        id: id.to_string(),
        next_millis: now + every,
        name: "tick".to_string(),
        every: Some(every),
        template_data: Some(json!({"t": 1})),
        job_opts: JobOptions {
            timestamp: Some(now),
            delay: Some(every),
            attempts: Some(2),
            ..Default::default()
        },
        ..Default::default()
    }
}

fn cron_scheduler(id: &str, next: u64) -> NewJobScheduler {
    NewJobScheduler {
        id: id.to_string(),
        next_millis: next,
        name: "cron".to_string(),
        pattern: Some("0 0 * * *".to_string()),
        job_opts: JobOptions {
            timestamp: Some(now_ms()),
            delay: Some(next.saturating_sub(now_ms())),
            ..Default::default()
        },
        ..Default::default()
    }
}

#[tokio::test]
async fn job_schedulers_are_stored_and_iterated() {
    let h = Harness::new().await;
    let b = h.queue().await;
    assert!(b.get_job_scheduler("s1").await.unwrap().is_none());
    assert!(!b.is_job_scheduler("s1").await.unwrap());
    assert_eq!(b.get_job_schedulers_count().await.unwrap(), 0);

    let (job_id, delay) = b.add_job_scheduler(&scheduler("s1", 60_000)).await.unwrap();
    assert!(delay <= 60_000, "{delay}");
    assert!(matches!(
        state(&b, &job_id).await,
        JobState::Delayed | JobState::Waiting
    ));
    let rec = b.get_job(&job_id).await.unwrap().unwrap();
    assert_eq!(rec.repeat_job_key.as_deref(), Some("s1"));
    assert_eq!(rec.name, "tick");
    assert_eq!(rec.data, json!({"t": 1}));

    assert!(b.is_job_scheduler("s1").await.unwrap());
    let stored = b.get_job_scheduler("s1").await.unwrap().unwrap();
    assert_eq!(stored.key, "s1");
    assert_eq!(stored.name, "tick");
    assert_eq!(stored.every, Some(60_000));
    assert_eq!(stored.iteration_count, 1);
    assert!(stored.next.is_some());
    assert_eq!(stored.data, Some(json!({"t": 1})));
    assert!(stored.pattern.is_none());

    // Upserting the same scheduler replaces its pending job.
    let (second, _) = b
        .add_job_scheduler(&scheduler("s1", 120_000))
        .await
        .unwrap();
    assert_eq!(b.get_job_schedulers_count().await.unwrap(), 1);
    assert_eq!(count(&b, "delayed").await + count(&b, "waiting").await, 1);
    assert!(b.get_job(&second).await.unwrap().is_some());
    assert_eq!(
        b.get_job_scheduler("s1").await.unwrap().unwrap().every,
        Some(120_000)
    );

    b.add_job_scheduler(&cron_scheduler("s2", now_ms() + 30_000))
        .await
        .unwrap();
    b.add_job_scheduler(&cron_scheduler("s3", now_ms() + 90_000))
        .await
        .unwrap();
    b.add_job_scheduler(&cron_scheduler("s1", now_ms() + 120_000))
        .await
        .unwrap();
    let asc = b.get_job_schedulers_range(0, -1, true).await.unwrap();
    assert_eq!(
        asc.iter().map(|s| s.id.as_str()).collect::<Vec<_>>(),
        vec!["s2", "s3", "s1"]
    );
    assert!(asc.windows(2).all(|w| w[0].next <= w[1].next));
    let desc = b.get_job_schedulers_range(0, 1, false).await.unwrap();
    assert_eq!(
        desc.iter().map(|s| s.id.as_str()).collect::<Vec<_>>(),
        vec!["s1", "s3"]
    );
    let tail = b.get_job_schedulers_range(-1, -1, true).await.unwrap();
    assert_eq!(tail.len(), 1);
    assert_eq!(tail[0].id, "s1");
    assert!(b
        .get_job_schedulers_range(2, 1, true)
        .await
        .unwrap()
        .is_empty());
    assert!(b
        .get_job_schedulers_range(0, -10, true)
        .await
        .unwrap()
        .is_empty());
    h.finish().await;
}

#[tokio::test]
async fn a_scheduler_advances_through_its_current_iteration() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let (first, _) = b.add_job_scheduler(&scheduler("s", 40)).await.unwrap();

    let opts = scheduler("s", 40).job_opts;
    // Only the job of the current iteration may advance it.
    let stranger = b
        .update_job_scheduler_next_millis("s", now_ms() + 100, None, &opts, "not-the-producer")
        .await
        .unwrap();
    assert!(stranger.is_none());
    let ghost = b
        .update_job_scheduler_next_millis("ghost", now_ms() + 100, None, &opts, &first)
        .await
        .unwrap();
    assert!(ghost.is_none());

    let next = b
        .update_job_scheduler_next_millis("s", now_ms() + 100, None, &opts, &first)
        .await
        .unwrap()
        .unwrap();
    assert_ne!(next, first);
    let rec = b.get_job(&next).await.unwrap().unwrap();
    assert_eq!(rec.repeat_job_key.as_deref(), Some("s"));
    assert_eq!(rec.data, json!({"t": 1}));
    assert_eq!(
        b.get_job_scheduler("s")
            .await
            .unwrap()
            .unwrap()
            .iteration_count,
        2
    );

    // Removing the scheduler removes its delayed job.
    assert!(b.remove_job_scheduler("s").await.unwrap());
    assert!(!b.remove_job_scheduler("s").await.unwrap());
    assert!(
        b.get_job(&next).await.unwrap().is_none() || state(&b, &next).await != JobState::Delayed
    );
    assert_eq!(b.get_job_schedulers_count().await.unwrap(), 0);
    h.finish().await;
}

#[tokio::test]
async fn a_cron_scheduler_keeps_its_pattern() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let now = now_ms();
    let s = NewJobScheduler {
        id: "cron".to_string(),
        next_millis: now + 60_000,
        name: "nightly".to_string(),
        pattern: Some("0 0 * * *".to_string()),
        tz: Some("UTC".to_string()),
        limit: Some(5),
        end_date: Some(now + 86_400_000),
        job_opts: JobOptions {
            timestamp: Some(now),
            delay: Some(60_000),
            ..Default::default()
        },
        ..Default::default()
    };
    let (_, delay) = b.add_job_scheduler(&s).await.unwrap();
    assert!(delay > 0 && delay <= 60_000, "{delay}");
    let stored = b.get_job_scheduler("cron").await.unwrap().unwrap();
    assert_eq!(stored.pattern.as_deref(), Some("0 0 * * *"));
    assert_eq!(stored.tz.as_deref(), Some("UTC"));
    assert_eq!(stored.limit, Some(5));
    assert!(stored.end_date.is_some());
    assert!(stored.every.is_none());
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Events
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn events_are_read_published_and_resumed() {
    let h = Harness::new().await;
    let b = h.queue().await;
    assert_eq!(b.last_event_id().await.unwrap(), "0-0");
    assert!(b.read_events("0-0", 50).await.unwrap().is_empty());

    let id = b.add_job(&job("a", json!({}))).await.unwrap();
    let events = b.read_events("0-0", 1_000).await.unwrap();
    let names: Vec<&str> = events.iter().map(|e| e.fields["event"].as_str()).collect();
    assert_eq!(names, vec!["added", "waiting"]);
    assert!(events.iter().all(|e| e.fields["jobId"] == id));
    let last = b.last_event_id().await.unwrap();
    assert_eq!(last, events[1].id);
    assert!(last.parse::<u64>().is_ok());

    // Reading from the newest event only yields what follows.
    assert!(b.read_events(&last, 50).await.unwrap().is_empty());
    fetch(&b, "t").await.unwrap();
    b.update_progress(&id, &JobProgress::Number(5.0))
        .await
        .unwrap();
    b.move_to_completed(&id, "{\"x\":1}", &finish_opts("t"))
        .await
        .unwrap();
    let events = b.read_events(&last, 1_000).await.unwrap();
    let names: Vec<&str> = events.iter().map(|e| e.fields["event"].as_str()).collect();
    assert_eq!(names, vec!["active", "progress", "completed", "drained"]);
    assert!(events
        .windows(2)
        .all(|w| w[0].id.parse::<u64>().unwrap() < w[1].id.parse::<u64>().unwrap()));
    assert_eq!(events[1].fields["jobId"], id);
    let completed: Value = serde_json::from_str(&events[2].fields["returnvalue"]).unwrap();
    assert_eq!(completed, json!({"x": 1}));

    // "$" starts from the newest event.
    assert!(b.read_events("$", 50).await.unwrap().is_empty());
    assert!(b.read_events("garbage", 50).await.is_err());

    let mut fields = HashMap::new();
    fields.insert("jobId".to_string(), id.clone());
    fields.insert("custom".to_string(), "yes".to_string());
    let new_id = b.publish_event("custom-event", &fields, 100).await.unwrap();
    let after = events[3].id.clone();
    let events = b.read_events(&after, 1_000).await.unwrap();
    assert_eq!(events.len(), 1);
    assert_eq!(events[0].id, new_id);
    assert_eq!(events[0].fields["event"], "custom-event");
    assert_eq!(events[0].fields["custom"], "yes");
    assert_eq!(b.last_event_id().await.unwrap(), new_id);

    assert_eq!(b.trim_events(10).await.unwrap(), 0);
    h.finish().await;
}

#[tokio::test]
async fn read_events_wakes_up_when_an_event_is_published() {
    let h = Harness::new().await;
    let reader = h
        .backend_with(
            &Harness::queue_name(),
            BackendOptions {
                with_blocking_connection: true,
                client_name_suffix: ":qe".to_string(),
                block_timeout_ms: 10_000,
            },
        )
        .await;
    reader.wait_until_ready().await.unwrap();
    let writer = reader.for_queue(reader.queue_name()).unwrap();
    let last = reader.last_event_id().await.unwrap();

    let started = Instant::now();
    let r = reader.clone();
    let waiter = tokio::spawn(async move { r.read_events(&last, 10_000).await });
    tokio::time::sleep(Duration::from_millis(300)).await;
    writer.add_job(&job("a", json!({}))).await.unwrap();
    let events = waiter.await.unwrap().unwrap();
    assert!(!events.is_empty());
    assert_eq!(events[0].fields["event"], "added");
    assert!(
        started.elapsed() < Duration::from_secs(5),
        "{:?}",
        started.elapsed()
    );

    // Closing interrupts a blocked read.
    let last = reader.last_event_id().await.unwrap();
    let r = reader.clone();
    let waiter = tokio::spawn(async move { r.read_events(&last, 0).await });
    tokio::time::sleep(Duration::from_millis(200)).await;
    reader.close().await.unwrap();
    let events = tokio::time::timeout(Duration::from_secs(5), waiter)
        .await
        .expect("read_events returns on close")
        .unwrap()
        .unwrap();
    assert!(events.is_empty());
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Blocking wait
// ═══════════════════════════════════════════════════════════════════════════

fn blocking() -> BackendOptions {
    BackendOptions {
        with_blocking_connection: true,
        client_name_suffix: ":w:test".to_string(),
        block_timeout_ms: 10_000,
    }
}

#[tokio::test]
async fn wait_for_job_wakes_when_a_job_is_added() {
    let h = Harness::new().await;
    let queue = Harness::queue_name();
    let worker = h.backend_with(&queue, blocking()).await;
    let producer = h.backend(&queue).await;
    worker.wait_until_ready().await.unwrap();

    let w = worker.clone();
    let started = Instant::now();
    let waiter = tokio::spawn(async move { w.wait_for_job(10_000).await });
    tokio::time::sleep(Duration::from_millis(400)).await;
    assert!(!waiter.is_finished());
    producer.add_job(&job("a", json!({}))).await.unwrap();
    let res = waiter.await.unwrap().unwrap();
    assert!(res.woken);
    assert_eq!(res.next_delayed_at, 0);
    assert!(
        started.elapsed() < Duration::from_secs(5),
        "{:?}",
        started.elapsed()
    );

    // A claimable job returns at once.
    let res = worker.wait_for_job(10_000).await.unwrap();
    assert!(res.woken);

    // A notification for another queue does not wake it.
    let other = h.queue().await;
    fetch(&worker, "t").await.unwrap();
    let w = worker.clone();
    let waiter = tokio::spawn(async move { w.wait_for_job(700).await });
    tokio::time::sleep(Duration::from_millis(150)).await;
    other.add_job(&job("x", json!({}))).await.unwrap();
    let res = waiter.await.unwrap().unwrap();
    assert!(!res.woken);
    h.finish().await;
}

#[tokio::test]
async fn wait_for_job_times_out_on_an_empty_queue() {
    let h = Harness::new().await;
    let worker = h.backend_with(&Harness::queue_name(), blocking()).await;
    let started = Instant::now();
    let res = worker.wait_for_job(300).await.unwrap();
    assert!(!res.woken);
    assert_eq!(res.next_delayed_at, 0);
    assert!(started.elapsed() >= Duration::from_millis(250));
    assert!(started.elapsed() < Duration::from_secs(3));
    h.finish().await;
}

#[tokio::test]
async fn wait_for_job_reports_delayed_jobs_once_and_wakes_when_due() {
    let h = Harness::new().await;
    let worker = h.backend_with(&Harness::queue_name(), blocking()).await;
    let due = now_ms() + 2_000;
    worker
        .add_job(&job_opts("later", json!({}), |o| o.delay = Some(2_000)))
        .await
        .unwrap();

    let res = worker.wait_for_job(5_000).await.unwrap();
    assert!(res.woken);
    assert!(
        res.next_delayed_at >= due - 50 && res.next_delayed_at <= due + 1_000,
        "{res:?}"
    );

    // Reported once; the next wait ends when the job is due.
    let started = Instant::now();
    let res = worker.wait_for_job(10_000).await.unwrap();
    assert!(res.woken);
    assert!(
        started.elapsed() < Duration::from_secs(5),
        "{:?}",
        started.elapsed()
    );
    assert!(fetch(&worker, "t").await.is_some());
    h.finish().await;
}

#[tokio::test]
async fn wait_for_job_reports_a_delayed_job_added_while_waiting() {
    let h = Harness::new().await;
    let queue = Harness::queue_name();
    let worker = h.backend_with(&queue, blocking()).await;
    let producer = h.backend(&queue).await;
    worker.wait_until_ready().await.unwrap();

    let w = worker.clone();
    let waiter = tokio::spawn(async move { w.wait_for_job(10_000).await });
    tokio::time::sleep(Duration::from_millis(300)).await;
    producer
        .add_job(&job_opts("later", json!({}), |o| o.delay = Some(60_000)))
        .await
        .unwrap();
    let res = tokio::time::timeout(Duration::from_secs(5), waiter)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert!(res.woken);
    assert!(res.next_delayed_at > now_ms() + 50_000, "{res:?}");
    h.finish().await;
}

#[tokio::test]
async fn wait_for_job_reports_nothing_while_the_queue_is_held() {
    let h = Harness::new().await;
    let worker = h.backend_with(&Harness::queue_name(), blocking()).await;
    worker.add_job(&job("a", json!({}))).await.unwrap();
    worker
        .add_job(&job_opts("later", json!({}), |o| o.delay = Some(100)))
        .await
        .unwrap();

    // Paused: neither the waiting nor the due delayed job is reported.
    worker.pause(true).await.unwrap();
    tokio::time::sleep(Duration::from_millis(200)).await;
    let res = worker.wait_for_job(400).await.unwrap();
    assert!(!res.woken, "{res:?}");
    worker.pause(false).await.unwrap();
    assert!(worker.wait_for_job(400).await.unwrap().woken);

    // At the global concurrency limit as well.
    worker
        .set_queue_meta(&[("concurrency".into(), "1".into())])
        .await
        .unwrap();
    fetch(&worker, "t").await.unwrap();
    assert!(worker.is_maxed().await.unwrap());
    let res = worker.wait_for_job(400).await.unwrap();
    assert!(!res.woken, "{res:?}");
    h.finish().await;
}

#[tokio::test]
async fn close_interrupts_wait_for_job() {
    let h = Harness::new().await;
    let worker = h.backend_with(&Harness::queue_name(), blocking()).await;
    worker.wait_until_ready().await.unwrap();
    let w = worker.clone();
    let waiter = tokio::spawn(async move { w.wait_for_job(60_000).await });
    tokio::time::sleep(Duration::from_millis(300)).await;
    let started = Instant::now();
    worker.close().await.unwrap();
    let res = tokio::time::timeout(Duration::from_secs(5), waiter)
        .await
        .expect("wait_for_job returns on close")
        .unwrap()
        .unwrap();
    assert!(!res.woken);
    assert!(started.elapsed() < Duration::from_secs(3));
    assert!(matches!(
        worker.wait_for_job(10).await,
        Err(Error::ConnectionClosed)
    ));
    h.finish().await;
}

#[tokio::test]
async fn wait_for_job_survives_a_lost_listen_connection() {
    let h = Harness::new().await;
    let queue = Harness::queue_name();
    let worker = h.backend_with(&queue, blocking()).await;
    let producer = h.backend(&queue).await;
    worker.wait_until_ready().await.unwrap();
    worker.set_name(&format!("{queue}:w:killme")).await.unwrap();

    // Kill the dedicated connection, as a network blip would.
    let w = worker.clone();
    let waiter = tokio::spawn(async move { w.wait_for_job(15_000).await });
    tokio::time::sleep(Duration::from_millis(400)).await;
    let killed: i64 = sqlx::query_scalar(
        "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE application_name = $1",
    )
    .bind(format!("{queue}:w:killme"))
    .fetch_one(&h.admin)
    .await
    .unwrap();
    assert_eq!(killed, 1);
    tokio::time::sleep(Duration::from_millis(600)).await;
    producer.add_job(&job("a", json!({}))).await.unwrap();
    let res = tokio::time::timeout(Duration::from_secs(10), waiter)
        .await
        .expect("woken after the reconnection")
        .unwrap()
        .unwrap();
    assert!(res.woken);
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Worker discovery
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn discovery_names_only_the_dedicated_connections() {
    let h = Harness::new().await;
    let queue = Harness::queue_name();
    let plain = h.backend(&queue).await;
    plain.add_job(&job("a", json!({}))).await.unwrap();
    let before = plain.get_client_list().await.unwrap();
    assert_eq!(before.len(), 1);
    assert!(!before[0].contains(&format!("name={queue}")));

    let worker = h.backend_with(&queue, blocking()).await;
    worker
        .set_name(&worker.client_name(":w:alpha"))
        .await
        .unwrap();
    let events = h
        .backend_with(
            &queue,
            BackendOptions {
                with_blocking_connection: true,
                client_name_suffix: ":qe".to_string(),
                block_timeout_ms: 1_000,
            },
        )
        .await;
    events.read_events("0-0", 10).await.unwrap();

    let list = plain.get_client_list().await.unwrap();
    assert_eq!(list.len(), 1);
    let lines: Vec<&str> = list[0].lines().collect();
    assert!(
        lines.contains(&format!("name={queue}:w:alpha").as_str()),
        "{lines:?}"
    );
    assert!(
        lines.contains(&format!("name={queue}:qe").as_str()),
        "{lines:?}"
    );

    // Non-ASCII names come back as their client set them. PostgreSQL 13-15
    // store the non-ASCII bytes as `?`, which cannot be undone.
    worker
        .set_name(&worker.client_name(":w:café"))
        .await
        .unwrap();
    let version: String = sqlx::query_scalar("SHOW server_version_num")
        .fetch_one(&h.admin)
        .await
        .unwrap();
    let expected = if version.parse::<i32>().unwrap() / 10000 >= 16 {
        format!("name={queue}:w:café")
    } else {
        format!("name={queue}:w:caf??")
    };
    let list = plain.get_client_list().await.unwrap();
    assert!(list[0].lines().any(|l| l == expected), "{list:?}");
    h.finish().await;
}

#[tokio::test]
async fn dedicated_connections_do_not_take_pool_slots() {
    let h = Harness::with_options(|o| o.max_connections(2)).await;
    let queue = Harness::queue_name();
    let mut workers = Vec::new();
    for _ in 0..4 {
        let w = h.backend_with(&queue, blocking()).await;
        w.wait_until_ready().await.unwrap();
        w.set_name(&format!("{queue}:w:{}", short_id()))
            .await
            .unwrap();
        workers.push(w);
    }
    // Pool of 2 serves queries even with 4 workers listening.
    let b = h.backend(&queue).await;
    for _ in 0..10 {
        b.add_job(&job("a", json!({}))).await.unwrap();
    }
    assert_eq!(count(&b, "waiting").await, 10);
    h.finish().await;
}

// ═══════════════════════════════════════════════════════════════════════════
// Concurrency
// ═══════════════════════════════════════════════════════════════════════════

#[tokio::test]
async fn concurrent_workers_never_share_a_job() {
    let h = Harness::new().await;
    let queue = Harness::queue_name();
    let producer = h.backend(&queue).await;
    let jobs: Vec<NewJob> = (0..40).map(|i| job("c", json!({ "i": i }))).collect();
    producer.add_jobs(&jobs).await.unwrap();

    let mut tasks = Vec::new();
    for w in 0..4 {
        let b = h.backend(&queue).await;
        tasks.push(tokio::spawn(async move {
            let mut got = Vec::new();
            let token = format!("tok-{w}");
            while let Some(rec) = b.move_to_active(&active_opts(&token)).await.unwrap().job {
                b.move_to_completed(&rec.id, "1", &finish_opts(&token))
                    .await
                    .unwrap();
                got.push(rec.id);
            }
            got
        }));
    }
    let mut all = Vec::new();
    for t in tasks {
        all.extend(t.await.unwrap());
    }
    // Every claim must be unique: count them before removing duplicates.
    assert_eq!(all.len(), 40);
    all.sort();
    all.dedup();
    assert_eq!(all.len(), 40);
    assert_eq!(count(&producer, "completed").await, 40);
    h.finish().await;
}

#[tokio::test]
async fn fetch_next_chains_jobs_through_a_single_call() {
    let h = Harness::new().await;
    let b = h.queue().await;
    for i in 0..5 {
        b.add_job(&job("c", json!({ "i": i }))).await.unwrap();
    }
    let mut current = fetch(&b, "t").await;
    let mut seen = 0;
    let mut opts = finish_opts("t");
    opts.fetch_next = true;
    while let Some(rec) = current {
        seen += 1;
        let res = b.move_to_completed(&rec.id, "1", &opts).await.unwrap();
        current = res.next.and_then(|n| n.job);
    }
    assert_eq!(seen, 5);
    assert_eq!(count(&b, "completed").await, 5);
    h.finish().await;
}

#[tokio::test]
async fn a_resolved_dependency_is_not_detached() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let q = b.queue_name().to_string();
    b.add_flow(&[
        entry(&q, "parent", job("parent", json!({})), true),
        entry(&q, "c1", child_of(&q, "parent", |_| {}), false),
        entry(&q, "c2", child_of(&q, "parent", |_| {}), false),
    ])
    .await
    .unwrap();

    let done = fetch(&b, "tok").await.unwrap().id;
    b.move_to_completed(&done, "null", &finish_opts("tok"))
        .await
        .unwrap();

    // The completed child already resolved its dependency: nothing is removed,
    // and the parent keeps waiting for the other child.
    assert!(!b
        .remove_child_dependency(&done, &format!("{q}:parent"))
        .await
        .unwrap());
    let counts = b.get_dependency_counts("parent").await.unwrap();
    assert_eq!((counts.processed, counts.unprocessed), (1, 1));
    assert_eq!(state(&b, "parent").await, JobState::WaitingChildren);
    h.finish().await;
}

#[tokio::test]
async fn trim_events_keeps_the_newest_events() {
    let h = Harness::new().await;
    let b = h.queue().await;
    for i in 0..5 {
        b.add_job(&job(&format!("j{i}"), json!({}))).await.unwrap();
    }
    let all = b.read_events("0-0", 1_000).await.unwrap().len();
    assert!(all >= 5);
    let removed = b.trim_events(2).await.unwrap();
    assert_eq!(removed as usize, all - 2);
    assert_eq!(b.read_events("0-0", 1_000).await.unwrap().len(), 2);
    assert_eq!(b.trim_events(2).await.unwrap(), 0);
    h.finish().await;
}

#[tokio::test]
async fn get_jobs_returns_the_jobs_in_range_order() {
    let h = Harness::new().await;
    let b = h.queue().await;
    let mut ids = Vec::new();
    for i in 0..5 {
        ids.push(b.add_job(&job(&format!("j{i}"), json!({}))).await.unwrap());
    }
    let asc: Vec<String> = b
        .get_jobs(&types(&["wait"]), 0, -1, true)
        .await
        .unwrap()
        .into_iter()
        .map(|j| j.id)
        .collect();
    let desc: Vec<String> = b
        .get_jobs(&types(&["wait"]), 0, -1, false)
        .await
        .unwrap()
        .into_iter()
        .map(|j| j.id)
        .collect();
    assert_eq!(asc.len(), 5);
    let mut reversed = asc.clone();
    reversed.reverse();
    assert_eq!(desc, reversed);
    assert_eq!(
        asc.iter().collect::<std::collections::HashSet<_>>().len(),
        5
    );
    assert!(ids.iter().all(|id| asc.contains(id)));
    h.finish().await;
}
