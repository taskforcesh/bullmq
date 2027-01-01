//! Conversions between the crate's domain types and the shared PostgreSQL
//! storage format: the `opts` document, `job` rows, the JSON entries consumed
//! by `add_jobs_bulk` / `add_flow` and the scheduler options.

use std::time::{SystemTime, UNIX_EPOCH};

use serde::Serialize;
use serde_json::{json, Map, Value};
use sqlx::postgres::PgRow;
use sqlx::{Column, Row, TypeInfo, ValueRef};

use crate::backend::{JobRecord, NewJob, NewJobScheduler};
use crate::error::{error_code, Error};
use crate::job_scheduler::JobSchedulerJson;
use crate::options::JobOptions;
use crate::types::{JobProgress, ParentKeys};

use super::errors::{backend_error, map_sqlx};

/// The current time (Unix ms).
pub(crate) fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

/// `u64` milliseconds as the `bigint` PostgreSQL stores, saturating.
pub(crate) fn to_i64(value: u64) -> i64 {
    i64::try_from(value).unwrap_or(i64::MAX)
}

/// `n` clamped to the `integer` range.
pub(crate) fn clamp_i32(n: i64) -> i32 {
    i32::try_from(n.clamp(i64::from(i32::MIN), i64::from(i32::MAX))).unwrap_or(0)
}

/// `u64` clamped to the `integer` range.
pub(crate) fn clamp_u64_i32(n: u64) -> i32 {
    clamp_i32(to_i64(n))
}

/// A stored `bigint` as the unsigned value of the contract; negative values
/// read as zero.
pub(crate) fn to_u64(n: i64) -> u64 {
    u64::try_from(n).unwrap_or(0)
}

// ── Job options ──────────────────────────────────────────────────────────

/// Builds the stored `opts` document: the JSON encoding of the options, with
/// the Node.js long names the shared SQL reads (`deduplication` instead of
/// `de`; the other keys already use them).
pub(crate) fn encode_opts(opts: &JobOptions) -> Result<Value, Error> {
    let mut value = serde_json::to_value(opts)?;
    if let Some(map) = value.as_object_mut() {
        if let Some(de) = map.remove("de") {
            map.insert("deduplication".to_string(), de);
        }
    }
    Ok(value)
}

/// Parses a stored `opts` document, written by any runtime. Values that do not
/// fit [`JobOptions`] are skipped; a numeric `backoff` (which Node.js accepts)
/// is read as a fixed backoff.
pub(crate) fn decode_opts(raw: Option<Value>) -> JobOptions {
    let Some(Value::Object(mut map)) = raw else {
        return JobOptions::default();
    };
    if let Some(delay) = map.get("backoff").and_then(Value::as_u64) {
        map.insert(
            "backoff".to_string(),
            json!({"type": "fixed", "delay": delay}),
        );
    }
    if let Ok(opts) = serde_json::from_value::<JobOptions>(Value::Object(map.clone())) {
        return opts;
    }
    // Keep every option that fits on its own.
    let fitting: Map<String, Value> = map
        .into_iter()
        .filter(|(key, value)| {
            let mut single = Map::new();
            single.insert(key.clone(), value.clone());
            serde_json::from_value::<JobOptions>(Value::Object(single)).is_ok()
        })
        .collect();
    serde_json::from_value(Value::Object(fitting)).unwrap_or_default()
}

// ── Rows ─────────────────────────────────────────────────────────────────

/// Whether `row` has a column called `name`.
fn has_column(row: &PgRow, name: &str) -> bool {
    row.columns().iter().any(|c| c.name() == name)
}

/// Reads an integer column of any width; `None` when absent or NULL.
pub(crate) fn int_col(row: &PgRow, name: &str) -> Result<Option<i64>, Error> {
    if !has_column(row, name) {
        return Ok(None);
    }
    int_at(row, name)
}

/// Reads the integer at `index` (a column name or position) of any width.
pub(crate) fn int_at<I>(row: &PgRow, index: I) -> Result<Option<i64>, Error>
where
    I: sqlx::ColumnIndex<PgRow> + Copy + std::fmt::Debug,
{
    let ty = row
        .try_get_raw(index)
        .map_err(map_sqlx)?
        .type_info()
        .name()
        .to_string();
    let value = match ty.as_str() {
        "INT2" => row
            .try_get::<Option<i16>, _>(index)
            .map_err(map_sqlx)?
            .map(i64::from),
        "INT4" => row
            .try_get::<Option<i32>, _>(index)
            .map_err(map_sqlx)?
            .map(i64::from),
        "INT8" => row.try_get::<Option<i64>, _>(index).map_err(map_sqlx)?,
        other => {
            return Err(backend_error(format!(
                "unexpected column type {other} at {index:?}, expected an integer"
            )))
        }
    };
    Ok(value)
}

/// Reads a text column; `None` when absent or NULL.
fn text_col(row: &PgRow, name: &str) -> Result<Option<String>, Error> {
    if !has_column(row, name) {
        return Ok(None);
    }
    row.try_get::<Option<String>, _>(name).map_err(map_sqlx)
}

/// Reads a jsonb column; `None` when absent or NULL.
fn json_col(row: &PgRow, name: &str) -> Result<Option<Value>, Error> {
    if !has_column(row, name) {
        return Ok(None);
    }
    row.try_get::<Option<Value>, _>(name).map_err(map_sqlx)
}

/// The progress stored in the `progress` column. An unset column (SQL NULL) is
/// the default progress; a stored JSON `null` is a progress value of its own.
fn progress_from_json(stored: Option<Value>) -> JobProgress {
    match stored {
        None => JobProgress::default(),
        Some(value) => serde_json::from_value::<JobProgress>(value.clone())
            .unwrap_or(JobProgress::Object(value)),
    }
}

/// Builds a [`JobRecord`] from a `job` row (`SELECT * FROM job` or
/// `SETOF job`). Columns are matched by name, so columns added by later
/// migrations are ignored.
pub(crate) fn job_from_row(row: &PgRow) -> Result<JobRecord, Error> {
    let int = |name: &str| int_col(row, name);
    let unsigned = |name: &str| -> Result<u64, Error> { Ok(to_u64(int(name)?.unwrap_or(0))) };
    let small = |name: &str| -> Result<u32, Error> {
        Ok(u32::try_from(int(name)?.unwrap_or(0).max(0)).unwrap_or(u32::MAX))
    };

    let progress = progress_from_json(json_col(row, "progress")?);
    let parent = text_col(row, "parent_id")?.map(|id| ParentKeys {
        queue_key: text_col(row, "parent_queue")
            .ok()
            .flatten()
            .unwrap_or_default(),
        id,
    });

    // `change_priority` updates the `priority` column and not the stored
    // `opts`, so the column holds the current priority.
    let mut opts = decode_opts(json_col(row, "opts")?);
    if let Some(priority) = int("priority")? {
        if priority != 0 || opts.priority.is_some() {
            opts.priority = Some(u32::try_from(priority.max(0)).unwrap_or(u32::MAX));
        }
    }

    Ok(JobRecord {
        id: text_col(row, "id")?.unwrap_or_default(),
        name: text_col(row, "name")?.unwrap_or_default(),
        data: json_col(row, "data")?.unwrap_or_else(|| json!({})),
        opts,
        progress,
        attempts_made: small("attempts_made")?,
        attempts_started: small("attempts_started")?,
        timestamp: unsigned("added_at_ms")?,
        processed_on: int("processed_at_ms")?.map(to_u64),
        finished_on: int("finished_at_ms")?.map(to_u64),
        failed_reason: text_col(row, "failed_reason")?.unwrap_or_default(),
        stacktrace: json_col(row, "stacktrace")?
            .map(|v| v.to_string())
            .unwrap_or_default(),
        returnvalue: json_col(row, "return_value")?
            .map(|v| v.to_string())
            .unwrap_or_default(),
        parent,
        parent_key: text_col(row, "parent_key")?,
        processed_by: text_col(row, "processed_by")?,
        stalled_counter: small("stalled_count")?,
        delay: unsigned("delay_ms")?,
        repeat_job_key: text_col(row, "scheduler_id")?,
        deduplication_id: text_col(row, "dedup_id")?,
        deferred_failure: text_col(row, "deferred_failure")?,
    })
}

/// The token PostgreSQL stores for the lock on the job of `row`, if any.
pub(crate) fn lock_token_of(row: &PgRow) -> Result<Option<String>, Error> {
    text_col(row, "lock_token")
}

// ── Adding jobs ──────────────────────────────────────────────────────────

/// One element of the JSON array consumed by the `add_jobs_bulk` and
/// `add_flow` commands, in the shape the Node.js backend sends.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct BatchEntry {
    pub queue: String,
    pub id: String,
    pub name: String,
    /// The JSON encoded payload as a string: the SQL reads it with `->>` and
    /// casts it to jsonb.
    pub data: String,
    pub opts: Value,
    pub priority: i64,
    pub delay: i64,
    pub timestamp: i64,
    pub attempts: i64,
    pub parent_queue: Option<String>,
    pub parent_id: Option<String>,
    pub parent_key: Option<String>,
    pub dedup_id: Option<String>,
    pub scheduler_id: Option<String>,
    pub lifo: bool,
    pub add_to_waiting_children: bool,
}

/// Computes everything stored for `job` in the queue `queue`. `resolve_parent`
/// turns the parent options into the stored parent identifiers.
pub(crate) fn prepare_add(
    queue: &str,
    job: &NewJob,
    resolve_parent: impl Fn(&crate::options::ParentOptions) -> Result<(String, String, String), Error>,
) -> Result<BatchEntry, Error> {
    let opts = &job.opts;
    let attempts = i64::from(opts.attempts.unwrap_or(1).clamp(1, i32::MAX as u32));
    let mut entry = BatchEntry {
        queue: queue.to_string(),
        id: opts.job_id.clone().unwrap_or_default(),
        name: job.name.clone(),
        data: serde_json::to_string(&job.data)?,
        opts: encode_opts(opts)?,
        priority: i64::from(opts.priority.unwrap_or(0).min(i32::MAX as u32)),
        delay: to_i64(opts.delay.unwrap_or(0)),
        // Keep every explicit timestamp (as `Job::new` does); only default
        // an absent one to now.
        timestamp: opts.timestamp.map_or_else(now_ms, to_i64),
        attempts,
        parent_queue: None,
        parent_id: None,
        parent_key: None,
        dedup_id: None,
        scheduler_id: None,
        lifo: opts.lifo.unwrap_or(false),
        add_to_waiting_children: false,
    };
    if let Some(parent) = &opts.parent {
        let (parent_queue, parent_id, parent_key) = resolve_parent(parent)?;
        entry.parent_queue = Some(parent_queue);
        entry.parent_id = Some(parent_id);
        entry.parent_key = Some(parent_key);
    }
    if let Some(dedup) = &opts.deduplication {
        if !dedup.id.is_empty() {
            entry.dedup_id = Some(dedup.id.clone());
        }
    }
    Ok(entry)
}

/// Whether an id returned by `add_flow` or `add_jobs_bulk` is an error code.
///
/// Only the BullMQ protocol codes (`-1` through `-11`) count. Other negative
/// numbers can be valid custom ids, such as `-9007199254740993`, which does not
/// round-trip through a JavaScript number.
pub(crate) fn negative_code(id: &str) -> Option<i64> {
    let n = id.parse::<i64>().ok()?;
    ((error_code::SCHEDULER_JOB_SLOTS_BUSY..=error_code::JOB_NOT_EXIST).contains(&n)
        && n.to_string() == id)
        .then_some(n)
}

// ── Job schedulers ───────────────────────────────────────────────────────

/// The scheduler options argument of `add_job_scheduler`, as Node's
/// `RepeatableOptions`.
pub(crate) fn scheduler_opts(s: &NewJobScheduler) -> Value {
    let mut map = Map::new();
    map.insert("name".to_string(), Value::String(s.name.clone()));
    if let Some(pattern) = s.pattern.as_ref().filter(|p| !p.is_empty()) {
        map.insert("pattern".to_string(), Value::String(pattern.clone()));
    }
    if let Some(tz) = s.tz.as_ref().filter(|t| !t.is_empty()) {
        map.insert("tz".to_string(), Value::String(tz.clone()));
    }
    for (key, value) in [
        ("every", s.every),
        ("limit", s.limit),
        ("offset", s.offset),
        ("startDate", s.start_date),
        ("endDate", s.end_date),
    ] {
        // An explicit zero offset is kept: it re-aligns a scheduler whose
        // interval changed instead of inheriting the previous offset.
        if let Some(v) = value.filter(|v| *v != 0 || key == "offset") {
            map.insert(key.to_string(), json!(v));
        }
    }
    Value::Object(map)
}

/// `{}` unless a payload is given.
pub(crate) fn template_data(data: Option<&Value>) -> Value {
    data.cloned().unwrap_or_else(|| json!({}))
}

/// `None` for `null` and the empty object, which the other runtimes do not
/// report as a template.
fn non_empty_object(value: Option<Value>) -> Option<Value> {
    match value {
        None | Some(Value::Null) => None,
        Some(Value::Object(map)) if map.is_empty() => None,
        other => other,
    }
}

/// Builds a [`JobSchedulerJson`] from a `scheduler` row selected by
/// `get_job_scheduler`.
pub(crate) fn scheduler_from_row(id: &str, row: &PgRow) -> Result<JobSchedulerJson, Error> {
    let unsigned =
        |name: &str| -> Result<Option<u64>, Error> { Ok(int_col(row, name)?.map(to_u64)) };
    Ok(JobSchedulerJson {
        key: id.to_string(),
        name: text_col(row, "name")?.unwrap_or_default(),
        iteration_count: unsigned("iteration_count")?.unwrap_or(0),
        limit: unsigned("limit_count")?,
        start_date: unsigned("start_date_ms")?,
        end_date: unsigned("end_date_ms")?,
        tz: text_col(row, "tz")?,
        pattern: text_col(row, "pattern")?,
        every: unsigned("every_ms")?,
        next: unsigned("next_run_ms")?,
        offset: unsigned("offset_ms")?,
        data: non_empty_object(json_col(row, "template_data")?),
        opts: non_empty_object(json_col(row, "template_opts")?),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::options::{DeduplicationOptions, ParentOptions};
    use crate::types::{BackoffStrategy, RemoveOnFinish};

    #[test]
    fn progress_keeps_a_stored_json_null() {
        assert!(matches!(progress_from_json(None), JobProgress::Number(n) if n == 0.0));
        assert!(matches!(
            progress_from_json(Some(Value::Null)),
            JobProgress::Object(Value::Null)
        ));
        assert!(matches!(
            progress_from_json(Some(serde_json::json!(42))),
            JobProgress::Number(n) if n == 42.0
        ));
    }

    #[test]
    fn scheduler_opts_keeps_an_explicit_zero_offset() {
        let scheduler = NewJobScheduler {
            id: "s".into(),
            next_millis: 0,
            name: "n".into(),
            pattern: None,
            every: Some(1000),
            tz: None,
            limit: Some(0),
            offset: Some(0),
            start_date: Some(0),
            end_date: None,
            template_data: None,
            template_opts: None,
            job_opts: JobOptions::default(),
            producer_id: None,
        };
        let opts = scheduler_opts(&scheduler);
        assert_eq!(opts.get("offset"), Some(&json!(0)));
        assert_eq!(opts.get("limit"), None);
        assert_eq!(opts.get("startDate"), None);
    }

    #[test]
    fn encode_uses_the_long_deduplication_name() {
        let opts = JobOptions {
            deduplication: Some(DeduplicationOptions {
                id: "d".into(),
                ttl: Some(10),
                ..Default::default()
            }),
            fail_parent_on_failure: Some(true),
            remove_on_complete: Some(RemoveOnFinish::Count(3)),
            ..Default::default()
        };
        let v = encode_opts(&opts).unwrap();
        assert_eq!(v["deduplication"]["id"], "d");
        assert_eq!(v["deduplication"]["ttl"], 10);
        assert!(v.get("de").is_none());
        assert_eq!(v["failParentOnFailure"], true);
        assert_eq!(v["removeOnComplete"], 3);
    }

    #[test]
    fn decode_reads_node_documents() {
        let opts = decode_opts(Some(json!({
            "attempts": 3,
            "backoff": 500,
            "deduplication": {"id": "x", "ttl": 5},
            "removeOnFail": {"age": 10, "count": 2},
            "unknownKey": {"a": 1},
            "delay": "not-a-number"
        })));
        assert_eq!(opts.attempts, Some(3));
        assert!(matches!(opts.backoff, Some(BackoffStrategy::Fixed(500))));
        assert_eq!(opts.deduplication.unwrap().id, "x");
        assert!(opts.remove_on_fail.is_some());
        assert_eq!(opts.delay, None);
        assert_eq!(decode_opts(None).attempts, None);
    }

    #[test]
    fn prepare_add_fills_the_entry() {
        let job = NewJob {
            name: "n".into(),
            data: json!({"a": 1}),
            opts: JobOptions {
                attempts: Some(0),
                priority: Some(4),
                delay: Some(10),
                lifo: Some(true),
                parent: Some(ParentOptions {
                    queue: "bull:q".into(),
                    id: "p".into(),
                    wait_children: None,
                }),
                ..Default::default()
            },
        };
        let e = prepare_add("q", &job, |p| {
            Ok(("q".into(), p.id.clone(), format!("q:{}", p.id)))
        })
        .unwrap();
        assert_eq!(e.attempts, 1);
        assert_eq!(e.priority, 4);
        assert_eq!(e.delay, 10);
        assert!(e.lifo);
        assert_eq!(e.parent_key.as_deref(), Some("q:p"));
        assert_eq!(e.data, "{\"a\":1}");
        assert!(e.timestamp > 0);
    }

    #[test]
    fn prepare_add_keeps_explicit_timestamps() {
        let build = |timestamp| {
            let job = NewJob {
                name: "n".into(),
                data: serde_json::json!({}),
                opts: JobOptions {
                    timestamp,
                    ..Default::default()
                },
            };
            prepare_add("q", &job, |_| unreachable!())
                .unwrap()
                .timestamp
        };
        assert_eq!(build(Some(0)), 0);
        assert_eq!(build(Some(1_700_000_000_000)), 1_700_000_000_000);
        assert!(build(None) > 0);
    }

    #[test]
    fn negative_codes_are_not_ids() {
        assert_eq!(negative_code("-5"), Some(-5));
        assert_eq!(negative_code("5"), None);
        assert_eq!(negative_code("-05"), None);
        assert_eq!(negative_code("-11"), Some(-11));
        assert_eq!(negative_code("-12"), None);
        assert_eq!(negative_code("0"), None);
        assert_eq!(negative_code("-9007199254740993"), None);
        assert_eq!(negative_code("abc"), None);
    }
}
