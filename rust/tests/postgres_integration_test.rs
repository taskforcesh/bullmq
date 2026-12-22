#![cfg(feature = "postgres")]
//! End-to-end tests of the high-level API (`Queue`, `Worker`, `FlowProducer`,
//! `QueueEvents`, job schedulers) running on the PostgreSQL backend.
//!
//! They need a PostgreSQL server: set `POSTGRES_URL`, which defaults to
//! `postgres://postgres:postgres@127.0.0.1:5432/bullmq_test`. Every test uses
//! its own schema and drops it when done.

use std::sync::Arc;
use std::time::Duration;

use bullmq::backend::BackendFactory;
use bullmq::job_scheduler::RepeatOptions;
use bullmq::options::{JobOptions, QueueOptions, WorkerOptions};
use bullmq::postgres::{PostgresBackend, PostgresOptions};
use bullmq::{
    FlowJob, FlowProducer, FlowProducerOptions, Job, JobState, Queue, QueueEvents, Worker,
};
use sqlx::postgres::PgPoolOptions;
use tokio::sync::mpsc;
use uuid::Uuid;

fn pg_url() -> String {
    std::env::var("POSTGRES_URL")
        .unwrap_or_else(|_| "postgres://postgres:postgres@127.0.0.1:5432/bullmq_test".to_string())
}

fn unique(prefix: &str) -> String {
    format!("{prefix}-{}", &Uuid::new_v4().simple().to_string()[..8])
}

/// A random schema with a factory for it; the schema is dropped by `finish`.
struct Env {
    schema: String,
    factory: Arc<dyn BackendFactory>,
}

impl Env {
    fn new() -> Self {
        let schema = format!("e2e_{}", &Uuid::new_v4().simple().to_string()[..10]);
        let factory = PostgresBackend::factory(PostgresOptions::new(pg_url()).schema(&schema));
        Self { schema, factory }
    }

    fn queue_opts(&self) -> QueueOptions {
        QueueOptions::default().backend(self.factory.clone())
    }

    fn worker_opts(&self) -> WorkerOptions {
        WorkerOptions {
            autorun: true,
            ..Default::default()
        }
        .backend(self.factory.clone())
    }

    async fn finish(self) {
        let pool = PgPoolOptions::new().connect(&pg_url()).await.unwrap();
        sqlx::query(&format!(
            "DROP SCHEMA IF EXISTS \"{}\" CASCADE",
            self.schema
        ))
        .execute(&pool)
        .await
        .unwrap();
    }
}

#[tokio::test]
async fn queue_and_worker_process_jobs() {
    let env = Env::new();
    let name = unique("e2e");
    let queue = Queue::with_options(&name, env.queue_opts()).await.unwrap();

    let (tx, mut rx) = mpsc::unbounded_channel();
    let worker = Worker::with_options(
        &name,
        move |job: Job, _token| {
            let tx = tx.clone();
            Box::pin(async move {
                tx.send(job.id().to_string()).unwrap();
                Ok(serde_json::json!({ "echo": job.data().clone() }))
            })
        },
        env.worker_opts(),
    )
    .await
    .unwrap();

    let job = queue
        .add("work", serde_json::json!({ "n": 1 }))
        .await
        .unwrap();
    let got = tokio::time::timeout(Duration::from_secs(10), rx.recv())
        .await
        .expect("job not processed")
        .unwrap();
    assert_eq!(got, job.id());

    // Wait for the completed state to be recorded.
    let mut state = JobState::Unknown;
    for _ in 0..50 {
        state = queue.get_job_state(job.id()).await.unwrap();
        if state == JobState::Completed {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    assert_eq!(state, JobState::Completed);
    assert_eq!(queue.get_job_counts().await.unwrap().completed, 1);

    let stored = queue.get_job(job.id()).await.unwrap().unwrap();
    assert_eq!(stored.name(), "work");
    assert_eq!(stored.returnvalue(), r#"{"echo":{"n":1}}"#);

    worker.close(5000).await.unwrap();
    queue.obliterate(true, 1000).await.unwrap();
    queue.close().await;
    env.finish().await;
}

#[tokio::test]
async fn delayed_and_prioritized_jobs_and_pause() {
    let env = Env::new();
    let name = unique("e2e-delay");
    let queue = Queue::with_options(&name, env.queue_opts()).await.unwrap();

    queue
        .add("later", serde_json::json!({}))
        .delay(Duration::from_secs(60))
        .await
        .unwrap();
    queue
        .add("prio", serde_json::json!({}))
        .priority(3)
        .await
        .unwrap();
    queue.add("plain", serde_json::json!({})).await.unwrap();

    let counts = queue.get_job_counts().await.unwrap();
    assert_eq!(counts.delayed, 1);
    assert_eq!(counts.prioritized, 1);
    assert_eq!(counts.waiting, 1);

    queue.pause().await.unwrap();
    assert!(queue.is_paused().await.unwrap());
    queue.resume().await.unwrap();
    assert!(!queue.is_paused().await.unwrap());

    queue.drain(true).await.unwrap();
    let counts = queue.get_job_counts().await.unwrap();
    assert_eq!(counts.delayed + counts.waiting + counts.prioritized, 0);

    queue.obliterate(true, 1000).await.unwrap();
    queue.close().await;
    env.finish().await;
}

#[tokio::test]
async fn failed_job_retries_then_fails() {
    let env = Env::new();
    let name = unique("e2e-retry");
    let queue = Queue::with_options(&name, env.queue_opts()).await.unwrap();

    let attempts = Arc::new(std::sync::atomic::AtomicU32::new(0));
    let seen = attempts.clone();
    let worker = Worker::with_options(
        &name,
        move |_job: Job, _token| {
            let seen = seen.clone();
            Box::pin(async move {
                seen.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                Err(bullmq::Error::ProcessingError("boom".to_string()))
            })
        },
        env.worker_opts(),
    )
    .await
    .unwrap();

    let job = queue
        .add("flaky", serde_json::json!({}))
        .options(JobOptions {
            attempts: Some(2),
            ..Default::default()
        })
        .await
        .unwrap();

    let mut state = JobState::Unknown;
    for _ in 0..100 {
        state = queue.get_job_state(job.id()).await.unwrap();
        if state == JobState::Failed {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    assert_eq!(state, JobState::Failed);
    assert_eq!(attempts.load(std::sync::atomic::Ordering::SeqCst), 2);
    let stored = queue.get_job(job.id()).await.unwrap().unwrap();
    assert_eq!(stored.failed_reason(), "boom");

    worker.close(5000).await.unwrap();
    queue.obliterate(true, 1000).await.unwrap();
    queue.close().await;
    env.finish().await;
}

#[tokio::test]
async fn flow_parent_runs_after_children() {
    let env = Env::new();
    let child_queue = unique("e2e-children");
    let parent_queue = unique("e2e-parent");

    let flow =
        FlowProducer::with_options(FlowProducerOptions::default().backend(env.factory.clone()))
            .await
            .unwrap();
    let tree = flow
        .add(
            FlowJob::new("parent", &parent_queue, serde_json::json!({ "p": true }))
                .unwrap()
                .add_child(
                    FlowJob::new("child", &child_queue, serde_json::json!({ "c": 1 })).unwrap(),
                )
                .add_child(
                    FlowJob::new("child", &child_queue, serde_json::json!({ "c": 2 })).unwrap(),
                ),
        )
        .await
        .unwrap();
    assert_eq!(tree.children.as_ref().map(Vec::len), Some(2));
    let parent_id = tree.job.id().to_string();

    let child_worker = Worker::with_options(
        &child_queue,
        |job: Job, _token| Box::pin(async move { Ok(job.data().clone()) }),
        env.worker_opts(),
    )
    .await
    .unwrap();

    let (tx, mut rx) = mpsc::unbounded_channel();
    let parent_worker = Worker::with_options(
        &parent_queue,
        move |job: Job, _token| {
            let tx = tx.clone();
            Box::pin(async move {
                let values = job.get_children_values().await?;
                tx.send(values.len()).unwrap();
                Ok(serde_json::Value::Null)
            })
        },
        env.worker_opts(),
    )
    .await
    .unwrap();

    let children_seen = tokio::time::timeout(Duration::from_secs(15), rx.recv())
        .await
        .expect("parent never ran")
        .unwrap();
    assert_eq!(children_seen, 2);

    let queue = Queue::with_options(&parent_queue, env.queue_opts())
        .await
        .unwrap();
    let mut state = JobState::Unknown;
    for _ in 0..50 {
        state = queue.get_job_state(&parent_id).await.unwrap();
        if state == JobState::Completed {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    assert_eq!(state, JobState::Completed);

    child_worker.close(5000).await.unwrap();
    parent_worker.close(5000).await.unwrap();
    queue.obliterate(true, 1000).await.unwrap();
    queue.close().await;
    flow.close().await;
    env.finish().await;
}

#[tokio::test]
async fn queue_events_stream_job_lifecycle() {
    let env = Env::new();
    let name = unique("e2e-events");
    let queue = Queue::with_options(&name, env.queue_opts()).await.unwrap();
    let events = QueueEvents::with_options(
        &name,
        bullmq::QueueEventsOptions::default().backend(env.factory.clone()),
    )
    .await
    .unwrap();

    let worker = Worker::with_options(
        &name,
        |_job: Job, _token| Box::pin(async { Ok(serde_json::json!("ok")) }),
        env.worker_opts(),
    )
    .await
    .unwrap();

    let job = queue.add("evt", serde_json::json!({})).await.unwrap();

    let mut saw_completed = false;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(15);
    while tokio::time::Instant::now() < deadline {
        let Ok(Some(entry)) =
            tokio::time::timeout(Duration::from_secs(5), events.next_event()).await
        else {
            continue;
        };
        if let bullmq::QueueEvent::Completed { job_id, .. } = entry.event {
            assert_eq!(job_id, job.id());
            saw_completed = true;
            break;
        }
    }
    assert!(saw_completed, "no completed event received");

    worker.close(5000).await.unwrap();
    events.close().await;
    queue.obliterate(true, 1000).await.unwrap();
    queue.close().await;
    env.finish().await;
}

#[tokio::test]
async fn job_scheduler_produces_jobs() {
    let env = Env::new();
    let name = unique("e2e-sched");
    let queue = Queue::with_options(&name, env.queue_opts()).await.unwrap();

    queue
        .upsert_job_scheduler(
            "every-200",
            RepeatOptions {
                every: Some(200),
                ..Default::default()
            },
            Some("tick"),
            Some(serde_json::json!({ "t": 1 })),
            None,
        )
        .await
        .unwrap();

    let (tx, mut rx) = mpsc::unbounded_channel();
    let worker = Worker::with_options(
        &name,
        move |job: Job, _token| {
            let tx = tx.clone();
            Box::pin(async move {
                tx.send(job.name().to_string()).unwrap();
                Ok(serde_json::Value::Null)
            })
        },
        env.worker_opts(),
    )
    .await
    .unwrap();

    for _ in 0..2 {
        let name = tokio::time::timeout(Duration::from_secs(10), rx.recv())
            .await
            .expect("scheduler did not produce a job")
            .unwrap();
        assert_eq!(name, "tick");
    }

    worker.close(5000).await.unwrap();
    queue.obliterate(true, 1000).await.unwrap();
    queue.close().await;
    env.finish().await;
}
