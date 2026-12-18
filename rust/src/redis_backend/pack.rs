//! MessagePack argument packing for the BullMQ Lua scripts.

use rmp::encode::*;

use crate::backend::{FinishOptions, NewJobScheduler};
use crate::options::{DeduplicationOptions, JobOptions, RateLimiterOptions, RepeatJobOptions};
use crate::types::{BackoffStrategy, RemoveOnFinish};

/// The parent of a job, resolved to the keys the scripts need.
#[derive(Debug, Clone)]
pub(crate) struct ParentArgs {
    pub id: String,
    pub queue_key: String,
    pub key: String,
    pub deps_key: String,
}

impl ParentArgs {
    pub(crate) fn new(queue_key: String, id: &str) -> Self {
        let key = format!("{queue_key}:{id}");
        let deps_key = format!("{key}:dependencies");
        Self {
            id: id.to_string(),
            queue_key,
            key,
            deps_key,
        }
    }
}

fn finish_map(buf: &mut Vec<u8>, entries: &[(&str, Vec<u8>)]) {
    write_map_len(buf, entries.len() as u32).unwrap();
    for (key, val) in entries {
        write_str(buf, key).unwrap();
        buf.extend_from_slice(val);
    }
}

fn uint(value: u64) -> Vec<u8> {
    let mut b = Vec::new();
    write_uint(&mut b, value).unwrap();
    b
}

fn string(value: &str) -> Vec<u8> {
    let mut b = Vec::new();
    write_str(&mut b, value).unwrap();
    b
}

/// Identity of the job being added, as the add scripts see it.
pub(crate) struct AddArgs<'a> {
    pub key_prefix: &'a str,
    pub base_key: &'a str,
    pub job_id: &'a str,
    pub name: &'a str,
    pub timestamp: u64,
    pub parent: Option<&'a ParentArgs>,
    pub opts: &'a JobOptions,
    /// Only set for flow inserts: adds the tenth element that stops an earlier
    /// parent release while later siblings of the same tree are still queued.
    pub defer_parent_release: bool,
}

/// ARGV[1] of the add scripts: a msgpack array
/// `[key_prefix, job_id, name, timestamp, parentKey, parentDepsKey, parent,
/// repeatJobKey, deduplicationKey (, deferParentRelease)]`.
pub(crate) fn pack_add_args(args: &AddArgs<'_>) -> Vec<u8> {
    let opts = args.opts;
    let mut buf = Vec::with_capacity(128);
    write_array_len(&mut buf, if args.defer_parent_release { 10 } else { 9 }).unwrap();

    write_str(&mut buf, args.key_prefix).unwrap();
    write_str(&mut buf, args.job_id).unwrap();
    write_str(&mut buf, args.name).unwrap();
    write_uint(&mut buf, args.timestamp).unwrap();

    if let Some(parent) = args.parent {
        let flags = [
            ("fpof", opts.fail_parent_on_failure),
            ("idof", opts.ignore_dependency_on_failure),
            ("rdof", opts.remove_dependency_on_failure),
            ("cpof", opts.continue_parent_on_failure),
        ];
        let parent_map_len = 2 + flags.iter().filter(|(_, f)| *f == Some(true)).count() as u32;

        write_str(&mut buf, &parent.key).unwrap();
        write_str(&mut buf, &parent.deps_key).unwrap();
        write_map_len(&mut buf, parent_map_len).unwrap();
        write_str(&mut buf, "id").unwrap();
        write_str(&mut buf, &parent.id).unwrap();
        write_str(&mut buf, "queueKey").unwrap();
        write_str(&mut buf, &parent.queue_key).unwrap();
        for (name, flag) in flags {
            if flag == Some(true) {
                write_str(&mut buf, name).unwrap();
                write_bool(&mut buf, true).unwrap();
            }
        }
    } else {
        write_nil(&mut buf).unwrap();
        write_nil(&mut buf).unwrap();
        write_nil(&mut buf).unwrap();
    }

    // repeat job key: never set when adding through the queue or a flow.
    write_nil(&mut buf).unwrap();

    match opts.deduplication {
        Some(ref dedup) => {
            write_str(&mut buf, &format!("{}:de:{}", args.base_key, dedup.id)).unwrap();
        }
        None => write_nil(&mut buf).unwrap(),
    }

    if args.defer_parent_release {
        write_u8(&mut buf, 1).unwrap();
    }

    buf
}

/// ARGV[3] of the add scripts: a msgpack map of job options.
pub(crate) fn pack_job_opts(opts: &JobOptions) -> Vec<u8> {
    let mut entries: Vec<(&str, Vec<u8>)> = Vec::new();

    if let Some(delay) = opts.delay {
        if delay > 0 {
            entries.push(("delay", uint(delay)));
        }
    }
    if let Some(priority) = opts.priority {
        if priority > 0 {
            entries.push(("priority", uint(priority as u64)));
        }
    }
    if let Some(attempts) = opts.attempts {
        entries.push(("attempts", uint(attempts as u64)));
    }
    if let Some(true) = opts.lifo {
        let mut b = Vec::new();
        write_bool(&mut b, true).unwrap();
        entries.push(("lifo", b));
    }
    if let Some(ref roc) = opts.remove_on_complete {
        entries.push(("removeOnComplete", encode_remove_on_finish(roc)));
    }
    if let Some(ref rof) = opts.remove_on_fail {
        entries.push(("removeOnFail", encode_remove_on_finish(rof)));
    }
    if let Some(ref backoff) = opts.backoff {
        entries.push(("backoff", encode_backoff(backoff)));
    }
    if let Some(ref dedup) = opts.deduplication {
        entries.push(("de", encode_deduplication(dedup)));
    }
    // Needed when a worker fetches the job, so `Job::log` keeps applying it.
    if let Some(keep_logs) = opts.keep_logs {
        entries.push(("keepLogs", uint(keep_logs as u64)));
    }
    // Persist the custom job id so the qualified job key
    // (`{prefix}:{queueName}:{jobId}`) can be parsed back unambiguously.
    // Mirrors `optsAsJSON` in the Node.js backend, which stores `jobId` too.
    if let Some(ref job_id) = opts.job_id {
        if !job_id.is_empty() {
            entries.push(("jobId", string(job_id)));
        }
    }

    let mut buf = Vec::with_capacity(64);
    finish_map(&mut buf, &entries);
    buf
}

pub(crate) fn encode_remove_on_finish(rof: &RemoveOnFinish) -> Vec<u8> {
    let mut b = Vec::new();
    match rof {
        RemoveOnFinish::Bool(val) => {
            write_bool(&mut b, *val).unwrap();
        }
        RemoveOnFinish::Count(n) => {
            write_uint(&mut b, *n as u64).unwrap();
        }
        RemoveOnFinish::Options(keep) => {
            let count = keep.age.is_some() as u32
                + keep.count.is_some() as u32
                + keep.limit.is_some() as u32;
            write_map_len(&mut b, count).unwrap();
            if let Some(age) = keep.age {
                write_str(&mut b, "age").unwrap();
                write_uint(&mut b, age).unwrap();
            }
            if let Some(cnt) = keep.count {
                write_str(&mut b, "count").unwrap();
                write_uint(&mut b, cnt as u64).unwrap();
            }
            if let Some(limit) = keep.limit {
                write_str(&mut b, "limit").unwrap();
                write_uint(&mut b, limit as u64).unwrap();
            }
        }
    }
    b
}

pub(crate) fn encode_backoff(backoff: &BackoffStrategy) -> Vec<u8> {
    let (kind, delay) = match backoff {
        BackoffStrategy::Fixed(delay) => ("fixed", *delay),
        BackoffStrategy::Exponential(delay) => ("exponential", *delay),
        BackoffStrategy::Custom(name) => (name.as_str(), 0),
    };
    let mut b = Vec::new();
    write_map_len(&mut b, 2).unwrap();
    write_str(&mut b, "type").unwrap();
    write_str(&mut b, kind).unwrap();
    write_str(&mut b, "delay").unwrap();
    write_uint(&mut b, delay).unwrap();
    b
}

pub(crate) fn encode_deduplication(dedup: &DeduplicationOptions) -> Vec<u8> {
    let mut b = Vec::new();

    let count = 1
        + dedup.ttl.is_some() as u32
        + dedup.extend.is_some() as u32
        + dedup.replace.is_some() as u32
        + dedup.reschedule.is_some() as u32
        + dedup.keep_last_if_active.is_some() as u32;

    write_map_len(&mut b, count).unwrap();
    write_str(&mut b, "id").unwrap();
    write_str(&mut b, &dedup.id).unwrap();

    if let Some(ttl) = dedup.ttl {
        write_str(&mut b, "ttl").unwrap();
        write_uint(&mut b, ttl).unwrap();
    }
    for (name, value) in [
        ("extend", dedup.extend),
        ("replace", dedup.replace),
        ("reschedule", dedup.reschedule),
        ("keepLastIfActive", dedup.keep_last_if_active),
    ] {
        if let Some(value) = value {
            write_str(&mut b, name).unwrap();
            write_bool(&mut b, value).unwrap();
        }
    }

    b
}

fn write_limiter(buf: &mut Vec<u8>, limiter: &RateLimiterOptions) {
    write_str(buf, "limiter").unwrap();
    write_map_len(buf, 2).unwrap();
    write_str(buf, "max").unwrap();
    write_uint(buf, limiter.max).unwrap();
    write_str(buf, "duration").unwrap();
    write_uint(buf, limiter.duration).unwrap();
}

/// The options map of `moveToActive` (and of the `fetchNext` part of the
/// delaying script).
pub(crate) fn pack_move_to_active_opts(
    token: &str,
    lock_duration: u64,
    name: Option<&str>,
    limiter: Option<&RateLimiterOptions>,
) -> Vec<u8> {
    let len = 2 + name.is_some() as u32 + limiter.is_some() as u32;

    let mut buf = Vec::with_capacity(96);
    write_map_len(&mut buf, len).unwrap();
    write_str(&mut buf, "token").unwrap();
    write_str(&mut buf, token).unwrap();
    write_str(&mut buf, "lockDuration").unwrap();
    write_uint(&mut buf, lock_duration).unwrap();

    if let Some(name) = name {
        write_str(&mut buf, "name").unwrap();
        write_str(&mut buf, name).unwrap();
    }
    if let Some(limiter) = limiter {
        write_limiter(&mut buf, limiter);
    }

    buf
}

/// The options map of `moveToFinished`.
pub(crate) fn pack_move_to_finished_opts(opts: &FinishOptions) -> Vec<u8> {
    let len = 9 + opts.worker_name.is_some() as u32 + opts.limiter.is_some() as u32;

    let mut buf = Vec::with_capacity(160);
    write_map_len(&mut buf, len).unwrap();

    write_str(&mut buf, "token").unwrap();
    write_str(&mut buf, &opts.token).unwrap();

    write_str(&mut buf, "keepJobs").unwrap();
    write_keep_jobs(&mut buf, opts.keep_jobs.as_ref());

    write_str(&mut buf, "lockDuration").unwrap();
    write_uint(&mut buf, opts.lock_duration).unwrap();

    write_str(&mut buf, "attempts").unwrap();
    write_uint(&mut buf, opts.job_opts.attempts.unwrap_or(0) as u64).unwrap();

    write_str(&mut buf, "maxMetricsSize").unwrap();
    // An empty string disables metrics collection in the Lua script.
    match opts.metrics.as_ref() {
        Some(m) => write_str(&mut buf, &m.max_data_points.to_string()).unwrap(),
        None => write_str(&mut buf, "").unwrap(),
    }

    // The parent policies are read from the job's stored parent data.
    for key in ["fpof", "cpof", "idof", "rdof"] {
        write_str(&mut buf, key).unwrap();
        write_bool(&mut buf, false).unwrap();
    }

    if let Some(name) = opts.worker_name.as_deref() {
        write_str(&mut buf, "name").unwrap();
        write_str(&mut buf, name).unwrap();
    }

    // Include the limiter so that, when the script fetches the next job in the
    // same round-trip (`fetchNext`), rate limiting is still honoured.
    if let Some(ref limiter) = opts.limiter {
        write_limiter(&mut buf, limiter);
    }

    buf
}

fn write_keep_jobs(buf: &mut Vec<u8>, policy: Option<&RemoveOnFinish>) {
    match policy {
        Some(RemoveOnFinish::Bool(true)) => {
            write_map_len(buf, 1).unwrap();
            write_str(buf, "count").unwrap();
            write_sint(buf, 0).unwrap();
        }
        Some(RemoveOnFinish::Bool(false)) | None => {
            write_map_len(buf, 1).unwrap();
            write_str(buf, "count").unwrap();
            write_sint(buf, -1).unwrap();
        }
        Some(RemoveOnFinish::Count(count)) => {
            write_map_len(buf, 1).unwrap();
            write_str(buf, "count").unwrap();
            write_uint(buf, *count as u64).unwrap();
        }
        Some(RemoveOnFinish::Options(keep_jobs)) => {
            let len = keep_jobs.age.is_some() as u32
                + keep_jobs.count.is_some() as u32
                + keep_jobs.limit.is_some() as u32;
            write_map_len(buf, len).unwrap();
            if let Some(age) = keep_jobs.age {
                write_str(buf, "age").unwrap();
                write_uint(buf, age).unwrap();
            }
            if let Some(count) = keep_jobs.count {
                write_str(buf, "count").unwrap();
                write_uint(buf, count as u64).unwrap();
            }
            if let Some(limit) = keep_jobs.limit {
                write_str(buf, "limit").unwrap();
                write_uint(buf, limit as u64).unwrap();
            }
        }
    }
}

/// A msgpack array of `[field, value, ...]` handed to the finishing scripts as
/// the job fields to update (`HMSET`); empty when there is nothing to update.
pub(crate) fn pack_fields_to_update(fields: &[(&str, String)]) -> Vec<u8> {
    if fields.is_empty() {
        return Vec::new();
    }
    let mut buf = Vec::new();
    write_array_len(&mut buf, (fields.len() * 2) as u32).unwrap();
    for (name, value) in fields {
        write_str(&mut buf, name).unwrap();
        write_str(&mut buf, value).unwrap();
    }
    buf
}

/// The scheduler options map of `addJobScheduler`.
pub(crate) fn pack_scheduler_opts(s: &NewJobScheduler) -> Vec<u8> {
    let mut entries: Vec<(&str, Vec<u8>)> = vec![("name", string(&s.name))];

    if let Some(ref tz) = s.tz {
        entries.push(("tz", string(tz)));
    }
    if let Some(ref pattern) = s.pattern {
        entries.push(("pattern", string(pattern)));
    }
    if let Some(every) = s.every {
        entries.push(("every", uint(every)));
    }
    if let Some(limit) = s.limit {
        entries.push(("limit", uint(limit)));
    }
    if let Some(offset) = s.offset {
        entries.push(("offset", uint(offset)));
    }
    if let Some(start_date) = s.start_date {
        entries.push(("startDate", uint(start_date)));
    }
    if let Some(end_date) = s.end_date {
        entries.push(("endDate", uint(end_date)));
    }

    let mut buf = Vec::with_capacity(128);
    finish_map(&mut buf, &entries);
    buf
}

/// The job options template of a scheduler.
pub(crate) fn pack_template_opts(opts: &JobOptions) -> Vec<u8> {
    let mut entries: Vec<(&str, Vec<u8>)> = Vec::new();

    if let Some(attempts) = opts.attempts {
        entries.push(("attempts", uint(attempts as u64)));
    }
    push_retention_and_priority(&mut entries, opts);

    let mut buf = Vec::with_capacity(64);
    finish_map(&mut buf, &entries);
    buf
}

fn push_retention_and_priority(entries: &mut Vec<(&str, Vec<u8>)>, opts: &JobOptions) {
    if let Some(keep_logs) = opts.keep_logs {
        entries.push(("keepLogs", uint(keep_logs as u64)));
    }
    if let Some(ref backoff) = opts.backoff {
        entries.push(("backoff", encode_backoff(backoff)));
    }
    if let Some(ref roc) = opts.remove_on_complete {
        entries.push(("removeOnComplete", encode_remove_on_finish(roc)));
    }
    if let Some(ref rof) = opts.remove_on_fail {
        entries.push(("removeOnFail", encode_remove_on_finish(rof)));
    }
    if let Some(priority) = opts.priority {
        if priority > 0 {
            entries.push(("priority", uint(priority as u64)));
        }
    }
}

/// The repeat options that propagate across scheduler iterations.
///
/// `delayed` selects the layout used for the first iteration, where the offset
/// is only kept when positive.
fn pack_repeat(repeat: &RepeatJobOptions, delayed: bool) -> Vec<u8> {
    let mut entries: Vec<(&str, Vec<u8>)> = Vec::new();

    if delayed {
        if let Some(count) = repeat.count {
            entries.push(("count", uint(count)));
        }
        if let Some(offset) = repeat.offset.filter(|offset| *offset > 0) {
            entries.push(("offset", uint(offset)));
        }
        if let Some(every) = repeat.every {
            entries.push(("every", uint(every)));
        }
        if let Some(ref pattern) = repeat.pattern {
            entries.push(("pattern", string(pattern)));
        }
    } else {
        if let Some(every) = repeat.every {
            entries.push(("every", uint(every)));
        }
        if let Some(ref pattern) = repeat.pattern {
            entries.push(("pattern", string(pattern)));
        }
        if let Some(offset) = repeat.offset {
            entries.push(("offset", uint(offset)));
        }
        if let Some(count) = repeat.count {
            entries.push(("count", uint(count)));
        }
    }
    if let Some(limit) = repeat.limit {
        entries.push(("limit", uint(limit)));
    }
    if let Some(ref tz) = repeat.tz {
        entries.push(("tz", string(tz)));
    }
    if let Some(start_date) = repeat.start_date {
        entries.push(("startDate", uint(start_date)));
    }
    if let Some(end_date) = repeat.end_date {
        entries.push(("endDate", uint(end_date)));
    }

    let mut buf = Vec::new();
    finish_map(&mut buf, &entries);
    buf
}

/// The options of the job of the next iteration handed to `addJobScheduler`:
/// the delay and id of the iteration, the repeat options that propagate across
/// iterations, and the retention options.
pub(crate) fn pack_delayed_job_opts(opts: &JobOptions, now: u64) -> Vec<u8> {
    let mut entries: Vec<(&str, Vec<u8>)> = vec![
        ("delay", uint(opts.delay.unwrap_or(0))),
        ("timestamp", uint(opts.timestamp.unwrap_or(now))),
        ("jobId", string(opts.job_id.as_deref().unwrap_or_default())),
    ];

    if let Some(ref rjk) = opts.repeat_job_key {
        entries.push(("repeatJobKey", string(rjk)));
    }
    if let Some(ref repeat) = opts.repeat {
        entries.push(("repeat", pack_repeat(repeat, true)));
    }
    if let Some(attempts) = opts.attempts {
        entries.push(("attempts", uint(attempts as u64)));
    }
    push_retention_and_priority(&mut entries, opts);

    let mut buf = Vec::with_capacity(128);
    finish_map(&mut buf, &entries);
    buf
}

/// The options handed to `updateJobScheduler`: everything that must propagate to
/// the job of the next iteration.
pub(crate) fn pack_update_scheduler_opts(opts: &JobOptions) -> Vec<u8> {
    let mut entries: Vec<(&str, Vec<u8>)> = Vec::new();

    // The script may still need the repeat map when the job carries none.
    let repeat = match opts.repeat {
        Some(ref repeat) => pack_repeat(repeat, false),
        None => {
            let mut b = Vec::new();
            write_map_len(&mut b, 0).unwrap();
            b
        }
    };
    entries.push(("repeat", repeat));

    if let Some(ref rjk) = opts.repeat_job_key {
        entries.push(("repeatJobKey", string(rjk)));
    }
    if let Some(attempts) = opts.attempts {
        entries.push(("attempts", uint(attempts as u64)));
    }
    push_retention_and_priority(&mut entries, opts);

    let mut buf = Vec::with_capacity(128);
    finish_map(&mut buf, &entries);
    buf
}

/// A msgpack array of strings, as `extendLocks` expects its tokens and ids.
pub(crate) fn pack_string_array(values: &[&str]) -> Vec<u8> {
    let mut buf = Vec::new();
    write_array_len(&mut buf, values.len() as u32).unwrap();
    for value in values {
        write_str(&mut buf, value).unwrap();
    }
    buf
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(opts: &JobOptions, defer: bool) -> Vec<u8> {
        pack_add_args(&AddArgs {
            key_prefix: "bull:q:",
            base_key: "bull:q",
            job_id: "1",
            name: "job",
            timestamp: 5,
            parent: None,
            opts,
            defer_parent_release: defer,
        })
    }

    #[test]
    fn add_args_have_nine_elements_without_flow_deferral() {
        let opts = JobOptions::default();
        assert_eq!(args(&opts, false)[0], 0x99);
        assert_eq!(args(&opts, true)[0], 0x9a);
    }

    fn contains(buf: &[u8], needle: &[u8]) -> bool {
        buf.windows(needle.len()).any(|w| w == needle)
    }

    #[test]
    fn keep_logs_is_persisted_in_job_and_scheduler_opts() {
        let with = JobOptions {
            keep_logs: Some(3),
            ..Default::default()
        };
        let without = JobOptions::default();
        assert!(contains(&pack_job_opts(&with), b"keepLogs"));
        assert!(!contains(&pack_job_opts(&without), b"keepLogs"));
        assert!(contains(&pack_template_opts(&with), b"keepLogs"));
        assert!(contains(&pack_update_scheduler_opts(&with), b"keepLogs"));
        assert!(!contains(&pack_template_opts(&without), b"keepLogs"));
    }

    #[test]
    fn empty_fields_to_update_is_empty() {
        assert!(pack_fields_to_update(&[]).is_empty());
        assert!(!pack_fields_to_update(&[("a", "b".to_string())]).is_empty());
    }
}
