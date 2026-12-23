//! Backend conformance checks.
//!
//! Exercises a [`Backend`] only through the trait, the way the high-level
//! classes do, so the same scenario can be pointed at any implementation. Here
//! it runs against Redis, built through [`RedisBackend::factory`].

#[allow(dead_code)]
mod common;

use std::collections::HashMap;

use bullmq::backend::{
    FailureInfo, FinishOptions, FlowEntry, MoveToActiveOptions, NewJob, NewJobScheduler,
};
use bullmq::{
    BackendOptions, Error, JobOptions, JobState, ParentOptions, RedisBackend, SharedBackend,
};
use common::{test_connection, test_queue_name};

fn new_job(name: &str, opts: JobOptions) -> NewJob {
    NewJob {
        name: name.to_string(),
        data: serde_json::json!({ "n": name }),
        opts,
    }
}

fn move_opts(token: &str) -> MoveToActiveOptions {
    MoveToActiveOptions {
        token: token.to_string(),
        lock_duration: 30_000,
        ..Default::default()
    }
}

fn finish_opts(token: &str) -> FinishOptions {
    FinishOptions {
        token: token.to_string(),
        lock_duration: 30_000,
        ..Default::default()
    }
}

async fn backend_for(name: &str) -> SharedBackend {
    let factory = RedisBackend::factory(test_connection(), "bull");
    factory
        .create(
            name,
            BackendOptions {
                with_blocking_connection: true,
                ..Default::default()
            },
        )
        .await
        .unwrap()
}

/// A queue must be paused before it can be obliterated.
async fn cleanup(backend: &SharedBackend) {
    backend.pause(true).await.unwrap();
    while backend.obliterate(true, 1000).await.unwrap() > 0 {}
}

#[tokio::test]
async fn backend_identity_and_capabilities() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;

    assert_eq!(backend.kind(), "redis");
    assert_eq!(backend.queue_name(), name);
    assert_eq!(backend.qualified_name(), format!("bull:{name}"));
    assert!(backend.client_name(":w:a").ends_with(":w:a"));
    backend.wait_until_ready().await.unwrap();
    assert!(backend.capabilities().can_block_for_1ms);

    let other = backend.for_queue("other").unwrap();
    assert_eq!(other.qualified_name(), "bull:other");
    let foreign = backend.for_queue("tenant:other").unwrap();
    assert_eq!(foreign.qualified_name(), "tenant:other");
    assert!(backend.for_queue("a:b:c").is_err());
}

#[tokio::test]
async fn job_lifecycle_through_the_trait() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;

    let id = backend
        .add_job(&new_job("first", JobOptions::default()))
        .await
        .unwrap();
    assert_eq!(backend.get_state(&id).await.unwrap(), JobState::Waiting);
    let record = backend.get_job(&id).await.unwrap().unwrap();
    assert_eq!(record.name, "first");
    assert_eq!(record.data, serde_json::json!({ "n": "first" }));
    assert!(backend.get_job("missing").await.unwrap().is_none());

    let counts = backend
        .get_counts(&["waiting".to_string(), "active".to_string()])
        .await
        .unwrap();
    assert_eq!(counts, vec![1, 0]);

    // Fetch, lock, and finish it.
    let fetched = backend.move_to_active(&move_opts("tok")).await.unwrap();
    assert_eq!(fetched.job.as_ref().unwrap().id, id);
    assert_eq!(backend.get_state(&id).await.unwrap(), JobState::Active);
    backend.extend_lock(&id, "tok", 30_000).await.unwrap();
    assert!(backend.extend_lock(&id, "wrong", 30_000).await.is_err());

    backend
        .update_progress(&id, &bullmq::JobProgress::Number(50.0))
        .await
        .unwrap();
    assert_eq!(backend.add_log(&id, "one", None).await.unwrap(), 1);
    assert_eq!(backend.add_log(&id, "two", None).await.unwrap(), 2);
    let (rows, total) = backend.get_job_logs(&id, 0, -1).await.unwrap();
    assert_eq!(
        (rows, total),
        (vec!["one".to_string(), "two".to_string()], 2)
    );
    backend.clear_logs(&id, Some(1)).await.unwrap();
    assert_eq!(backend.get_job_logs(&id, 0, -1).await.unwrap().1, 1);

    let finished = backend
        .move_to_completed(&id, "\"done\"", &finish_opts("tok"))
        .await
        .unwrap();
    assert!(finished.finished_on > 0);
    assert!(finished.next.is_none());
    assert_eq!(backend.get_state(&id).await.unwrap(), JobState::Completed);
    let record = backend.get_job(&id).await.unwrap().unwrap();
    assert_eq!(record.returnvalue, "\"done\"");
    assert_eq!(
        backend
            .get_ranges(&["completed".to_string()], 0, -1, true)
            .await
            .unwrap(),
        vec![id.clone()]
    );

    // An empty queue reports why nothing was fetched.
    let empty = backend.move_to_active(&move_opts("tok2")).await.unwrap();
    assert!(empty.job.is_none());

    cleanup(&backend).await;
}

#[tokio::test]
async fn failure_with_fetch_next_chains_the_next_job() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;

    let first = backend
        .add_job(&new_job("a", JobOptions::default()))
        .await
        .unwrap();
    let second = backend
        .add_job(&new_job("b", JobOptions::default()))
        .await
        .unwrap();

    let fetched = backend.move_to_active(&move_opts("tok")).await.unwrap();
    assert_eq!(fetched.job.unwrap().id, first);

    let mut opts = finish_opts("tok");
    opts.fetch_next = true;
    let failure = FailureInfo {
        reason: "boom".to_string(),
        stacktrace: Vec::new(),
    };
    let finished = backend
        .move_to_failed(&first, &failure, &opts)
        .await
        .unwrap();
    let next = finished.next.expect("fetch_next was requested");
    assert_eq!(next.job.unwrap().id, second);
    let record = backend.get_job(&first).await.unwrap().unwrap();
    assert_eq!(record.failed_reason, "boom");

    cleanup(&backend).await;
}

#[tokio::test]
async fn delayed_pause_and_meta() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;

    let id = backend
        .add_job(&new_job(
            "later",
            JobOptions {
                delay: Some(60_000),
                ..Default::default()
            },
        ))
        .await
        .unwrap();
    assert_eq!(backend.get_state(&id).await.unwrap(), JobState::Delayed);
    assert_eq!(backend.get_delayed_count(u64::MAX / 2).await.unwrap(), 1);
    backend.promote(&id).await.unwrap();
    assert_eq!(backend.get_state(&id).await.unwrap(), JobState::Waiting);

    assert!(!backend.is_paused().await.unwrap());
    backend.pause(true).await.unwrap();
    assert!(backend.is_paused().await.unwrap());
    backend.pause(false).await.unwrap();
    assert!(!backend.is_paused().await.unwrap());

    backend
        .set_queue_meta(&[("library".to_string(), "conformance".to_string())])
        .await
        .unwrap();
    assert_eq!(
        backend.get_queue_meta_field("library").await.unwrap(),
        Some("conformance".to_string())
    );
    assert!(backend
        .get_queue_meta()
        .await
        .unwrap()
        .contains_key("library"));
    backend
        .remove_queue_meta_fields(&["library"])
        .await
        .unwrap();
    assert_eq!(backend.get_queue_meta_field("library").await.unwrap(), None);

    cleanup(&backend).await;
}

#[tokio::test]
async fn events_are_published_and_read() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;

    let before = backend.last_event_id().await.unwrap();
    let mut fields = HashMap::new();
    fields.insert("jobId".to_string(), "1".to_string());
    let id = backend
        .publish_event("custom", &fields, 1000)
        .await
        .unwrap();

    let events = backend.read_events(&before, 1000).await.unwrap();
    let event = events.iter().find(|e| e.id == id).expect("published event");
    assert_eq!(
        event.fields.get("event").map(String::as_str),
        Some("custom")
    );
    assert_eq!(event.fields.get("jobId").map(String::as_str), Some("1"));
    assert_eq!(backend.last_event_id().await.unwrap(), id);

    // Nothing newer: the read times out empty.
    assert!(backend.read_events(&id, 50).await.unwrap().is_empty());

    cleanup(&backend).await;
}

#[tokio::test]
async fn closing_the_backend_interrupts_a_blocking_event_read() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;
    let last = backend.last_event_id().await.unwrap();

    // `BLOCK 0` waits forever unless the backend is closed.
    let reader = {
        let backend = backend.clone();
        tokio::spawn(async move { backend.read_events(&last, 0).await })
    };
    tokio::time::sleep(std::time::Duration::from_millis(200)).await;
    backend.close().await.unwrap();

    let result = tokio::time::timeout(std::time::Duration::from_secs(5), reader)
        .await
        .expect("the read must stop once the backend is closed")
        .unwrap();
    assert!(matches!(result, Err(Error::ConnectionClosed)));
}

#[tokio::test]
async fn operations_are_rejected_after_the_backend_is_closed() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;
    assert!(!backend.is_paused().await.unwrap());
    backend.close().await.unwrap();

    assert!(matches!(
        backend.is_paused().await,
        Err(Error::ConnectionClosed)
    ));
    assert!(matches!(
        backend.last_event_id().await,
        Err(Error::ConnectionClosed)
    ));
}

#[tokio::test]
async fn closing_the_parent_interrupts_a_derived_backend_read() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;
    let derived = backend.for_queue(&name).unwrap();
    let last = derived.last_event_id().await.unwrap();

    let reader = {
        let derived = derived.clone();
        tokio::spawn(async move { derived.read_events(&last, 0).await })
    };
    tokio::time::sleep(std::time::Duration::from_millis(200)).await;
    backend.close().await.unwrap();

    let result = tokio::time::timeout(std::time::Duration::from_secs(5), reader)
        .await
        .expect("the read must stop once the parent backend is closed")
        .unwrap();
    assert!(matches!(result, Err(Error::ConnectionClosed)));
}

#[tokio::test]
async fn flows_are_inserted_with_their_dependencies() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;
    let qualified = backend.qualified_name();

    let entries = vec![
        FlowEntry {
            queue_name: name.clone(),
            job_id: "parent".to_string(),
            job: new_job("parent", JobOptions::default()),
            waiting_children: true,
            parent_in_flow: false,
        },
        FlowEntry {
            queue_name: name.clone(),
            job_id: "child".to_string(),
            job: new_job(
                "child",
                JobOptions {
                    parent: Some(ParentOptions {
                        queue: qualified.clone(),
                        id: "parent".to_string(),
                        wait_children: None,
                    }),
                    ..Default::default()
                },
            ),
            waiting_children: false,
            parent_in_flow: true,
        },
    ];
    let ids = backend.add_flow(&entries).await.unwrap();
    assert_eq!(ids, vec!["parent".to_string(), "child".to_string()]);

    assert_eq!(
        backend.get_state("parent").await.unwrap(),
        JobState::WaitingChildren
    );
    let counts = backend.get_dependency_counts("parent").await.unwrap();
    assert_eq!(counts.unprocessed, 1);
    let deps = backend.get_dependencies("parent", None).await.unwrap();
    assert_eq!(
        deps.unprocessed.unwrap(),
        vec![format!("{qualified}:child")]
    );

    let child = backend.get_job("child").await.unwrap().unwrap();
    assert_eq!(child.parent.unwrap().id, "parent");
    assert_eq!(child.parent_key, Some(format!("{qualified}:parent")));

    // Completing the child releases the parent.
    backend.move_to_active(&move_opts("tok")).await.unwrap();
    backend
        .move_to_completed("child", "42", &finish_opts("tok"))
        .await
        .unwrap();
    assert_eq!(
        backend.get_state("parent").await.unwrap(),
        JobState::Waiting
    );
    let values = backend
        .get_processed_children_values("parent")
        .await
        .unwrap();
    assert_eq!(
        values
            .get(&format!("{qualified}:child"))
            .map(String::as_str),
        Some("42")
    );

    cleanup(&backend).await;
}

#[tokio::test]
async fn schedulers_and_deduplication() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;

    let scheduler = NewJobScheduler {
        id: "every-minute".to_string(),
        name: "tick".to_string(),
        every: Some(60_000),
        template_data: Some(serde_json::json!({})),
        job_opts: JobOptions {
            job_id: Some("repeat:every-minute:0".to_string()),
            repeat_job_key: Some("every-minute".to_string()),
            ..Default::default()
        },
        ..Default::default()
    };
    let (job_id, _delay) = backend.add_job_scheduler(&scheduler).await.unwrap();
    assert!(!job_id.is_empty());
    assert!(backend.is_job_scheduler("every-minute").await.unwrap());
    assert_eq!(backend.get_job_schedulers_count().await.unwrap(), 1);
    let found = backend
        .get_job_scheduler("every-minute")
        .await
        .unwrap()
        .unwrap();
    assert_eq!(found.every, Some(60_000));
    assert_eq!(
        backend
            .get_job_schedulers_range(0, -1, true)
            .await
            .unwrap()
            .len(),
        1
    );
    assert!(backend.remove_job_scheduler("every-minute").await.unwrap());
    assert!(!backend.remove_job_scheduler("every-minute").await.unwrap());

    let dedup_id = backend
        .add_job(&new_job(
            "dedup",
            JobOptions {
                deduplication: Some(bullmq::DeduplicationOptions {
                    id: "same".to_string(),
                    ..Default::default()
                }),
                ..Default::default()
            },
        ))
        .await
        .unwrap();
    assert_eq!(
        backend.get_deduplication_job_id("same").await.unwrap(),
        Some(dedup_id.clone())
    );
    assert!(!backend
        .remove_deduplication_key("same", "someone-else")
        .await
        .unwrap());
    assert!(backend.delete_deduplication_key("same").await.unwrap());
    assert_eq!(
        backend.get_deduplication_job_id("same").await.unwrap(),
        None
    );

    cleanup(&backend).await;
}

#[tokio::test]
async fn semantic_failures_use_script_errors() {
    let name = test_queue_name();
    let backend = backend_for(&name).await;

    let err = backend
        .update_progress("missing", &bullmq::JobProgress::Number(1.0))
        .await
        .unwrap_err();
    assert!(matches!(err, Error::Script { code: -1, .. }), "got {err}");
    assert!(!backend.is_transient_error(&err));

    cleanup(&backend).await;
}

#[tokio::test]
async fn queue_reads_logs_newest_first_through_the_backend() {
    let name = test_queue_name();
    let factory = RedisBackend::factory(test_connection(), "bull");
    let queue =
        bullmq::Queue::with_options(&name, bullmq::QueueOptions::default().backend(factory))
            .await
            .unwrap();
    assert!(queue.try_connection().is_some());
    assert_eq!(queue.backend().kind(), "redis");

    let job = queue.add("logged", serde_json::json!({})).await.unwrap();
    for i in 0..5 {
        job.log(&format!("l{i}")).await.unwrap();
    }

    let (all, count) = queue.get_job_logs(job.id(), 0, -1, false).await.unwrap();
    assert_eq!(all, vec!["l4", "l3", "l2", "l1", "l0"]);
    assert_eq!(count, 5);
    let (page, _) = queue.get_job_logs(job.id(), 0, 1, false).await.unwrap();
    assert_eq!(page, vec!["l4", "l3"]);
    let (page, _) = queue.get_job_logs(job.id(), 1, 2, false).await.unwrap();
    assert_eq!(page, vec!["l3", "l2"]);
    let (page, _) = queue.get_job_logs(job.id(), 3, 100, false).await.unwrap();
    assert_eq!(page, vec!["l1", "l0"]);
    let (none, _) = queue.get_job_logs(job.id(), 2, 1, false).await.unwrap();
    assert!(none.is_empty());
    let (asc, _) = queue.get_job_logs(job.id(), 0, 1, true).await.unwrap();
    assert_eq!(asc, vec!["l0", "l1"]);

    queue.obliterate(true, 1000).await.unwrap();
}
