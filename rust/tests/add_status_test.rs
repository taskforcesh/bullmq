//! Tests for the `[jobId, status]` reply of the add-job scripts.

mod common;

use bullmq::{
    AddJobStatus, BulkJob, DeduplicationOptions, FlowJob, FlowProducer, FlowProducerOptions,
    JobOptions, Queue, QueueOptions,
};
use common::{cleanup_queue, test_connection, test_queue_name};

async fn new_queue() -> Queue {
    Queue::with_options(
        &test_queue_name(),
        QueueOptions {
            connection: test_connection(),
            ..Default::default()
        },
    )
    .await
    .unwrap()
}

fn dedup_opts(id: &str, delay: Option<u64>, priority: Option<u32>) -> JobOptions {
    JobOptions {
        delay,
        priority,
        deduplication: Some(DeduplicationOptions {
            id: id.to_string(),
            ..Default::default()
        }),
        ..Default::default()
    }
}

#[tokio::test]
async fn test_add_returns_added_status() {
    let queue = new_queue().await;

    let standard = queue.add("std", serde_json::json!({})).await.unwrap();
    assert_eq!(standard.add_status(), Some(AddJobStatus::Added));
    assert!(!standard.id().is_empty());

    let delayed = queue
        .add("delayed", serde_json::json!({}))
        .options(JobOptions {
            delay: Some(60_000),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(delayed.add_status(), Some(AddJobStatus::Added));

    let prioritized = queue
        .add("prio", serde_json::json!({}))
        .options(JobOptions {
            priority: Some(3),
            ..Default::default()
        })
        .await
        .unwrap();
    assert_eq!(prioritized.add_status(), Some(AddJobStatus::Added));

    assert_eq!(queue.count().await.unwrap(), 3);
    cleanup_queue(&queue).await;
}

#[tokio::test]
async fn test_add_returns_deduplicated_status_with_existing_id() {
    let queue = new_queue().await;

    for (i, (delay, priority)) in [(None, None), (Some(60_000), None), (None, Some(2))]
        .into_iter()
        .enumerate()
    {
        let dedup_id = format!("dedup-{i}");
        let first = queue
            .add("a", serde_json::json!({}))
            .options(dedup_opts(&dedup_id, delay, priority))
            .await
            .unwrap();
        assert_eq!(first.add_status(), Some(AddJobStatus::Added));

        let second = queue
            .add("b", serde_json::json!({}))
            .options(dedup_opts(&dedup_id, delay, priority))
            .await
            .unwrap();
        assert_eq!(second.add_status(), Some(AddJobStatus::Deduplicated));
        assert_eq!(second.id(), first.id());
    }

    assert_eq!(queue.count().await.unwrap(), 3);
    cleanup_queue(&queue).await;
}

#[tokio::test]
async fn test_add_returns_duplicated_status_for_existing_custom_id() {
    let queue = new_queue().await;
    let opts = JobOptions {
        job_id: Some("custom-id".to_string()),
        ..Default::default()
    };

    let first = queue
        .add("a", serde_json::json!({}))
        .options(opts.clone())
        .await
        .unwrap();
    assert_eq!(first.add_status(), Some(AddJobStatus::Added));
    assert_eq!(first.id(), "custom-id");

    let second = queue
        .add("a", serde_json::json!({}))
        .options(opts)
        .await
        .unwrap();
    assert_eq!(second.add_status(), Some(AddJobStatus::Duplicated));
    assert_eq!(second.id(), "custom-id");

    assert_eq!(queue.count().await.unwrap(), 1);
    cleanup_queue(&queue).await;
}

#[tokio::test]
async fn test_add_bulk_sets_add_status() {
    let queue = new_queue().await;
    let custom = JobOptions {
        job_id: Some("bulk-custom".to_string()),
        ..Default::default()
    };
    queue
        .add("seed", serde_json::json!({}))
        .options(custom.clone())
        .await
        .unwrap();
    queue
        .add("seed-dedup", serde_json::json!({}))
        .options(dedup_opts("bulk-dedup", None, None))
        .await
        .unwrap();

    let jobs = queue
        .add_bulk(vec![
            BulkJob::new("new", serde_json::json!({})),
            BulkJob::new("dup", serde_json::json!({})).options(custom),
            BulkJob::new("dedup", serde_json::json!({})).options(dedup_opts(
                "bulk-dedup",
                None,
                None,
            )),
        ])
        .await
        .unwrap();

    assert_eq!(jobs[0].add_status(), Some(AddJobStatus::Added));
    assert_eq!(jobs[1].add_status(), Some(AddJobStatus::Duplicated));
    assert_eq!(jobs[1].id(), "bulk-custom");
    assert_eq!(jobs[2].add_status(), Some(AddJobStatus::Deduplicated));
    cleanup_queue(&queue).await;
}

#[tokio::test]
async fn test_flow_sets_add_status() {
    let queue = new_queue().await;
    let flow_producer = FlowProducer::with_options(FlowProducerOptions {
        connection: test_connection(),
        ..Default::default()
    })
    .await
    .unwrap();

    let make_flow = || {
        FlowJob::new("parent", queue.name(), serde_json::json!({}))
            .unwrap()
            .options(JobOptions {
                job_id: Some("flow-parent".to_string()),
                ..Default::default()
            })
            .add_child(FlowJob::new("child", queue.name(), serde_json::json!({})).unwrap())
    };

    let first = flow_producer.add(make_flow()).await.unwrap();
    assert_eq!(first.job.add_status(), Some(AddJobStatus::Added));
    assert_eq!(first.job.id(), "flow-parent");
    let child = &first.children.as_ref().unwrap()[0].job;
    assert_eq!(child.add_status(), Some(AddJobStatus::Added));

    let second = flow_producer.add(make_flow()).await.unwrap();
    assert_eq!(second.job.add_status(), Some(AddJobStatus::Duplicated));
    assert_eq!(second.job.id(), "flow-parent");

    cleanup_queue(&queue).await;
}
