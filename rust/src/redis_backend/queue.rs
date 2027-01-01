//! Queue-level operations of the Redis backend.

use std::collections::{HashMap, HashSet};

use tracing::debug;

use super::pack::{self, AddArgs};
use super::parse::{flat_to_map, value_to_string, value_to_strings};
use super::{now_ms, RedisBackend};
use crate::backend::{JobRecord, NewJob};
use crate::error::{error_code, Error};
use crate::keys::QueueKeys;
use crate::types::{JobState, Metrics};

/// Maximum forward backfill iterations performed by the `getJobs` Lua script
/// to replace skipped ids whose job hashes are missing in bounded ranges.
const GET_JOBS_MAX_BACKFILL_ITERATIONS: usize = 5;

/// `Number.MAX_SAFE_INTEGER`, the value that makes the limiter key "full".
const MAX_SAFE_INTEGER: &str = "9007199254740991";

/// The name of the Redis structure that holds the jobs of `state`.
pub(super) fn clean_set_name(state: JobState) -> Result<&'static str, Error> {
    match state {
        JobState::Waiting => Ok("wait"),
        JobState::Active => Ok("active"),
        JobState::Delayed => Ok("delayed"),
        JobState::Prioritized => Ok("prioritized"),
        JobState::Completed => Ok("completed"),
        JobState::Failed => Ok("failed"),
        other => Err(Error::InvalidConfig(format!("invalid state: {other}"))),
    }
}

/// The job type names of the Lua scripts: `waiting` is called `wait` there.
fn script_types(types: &[String]) -> Vec<String> {
    types
        .iter()
        .map(|t| {
            if t == "waiting" {
                "wait".to_string()
            } else {
                t.clone()
            }
        })
        .collect()
}

/// KEYS of `addStandardJob`, `addDelayedJob` and `addPrioritizedJob`.
pub(super) fn add_job_keys(keys: &QueueKeys, script_name: &str) -> Vec<String> {
    match script_name {
        "addStandardJob" => vec![
            keys.wait(),
            keys.paused(),
            keys.meta(),
            keys.id(),
            keys.completed(),
            keys.delayed(),
            keys.active(),
            keys.events(),
            keys.marker(),
        ],
        "addDelayedJob" => vec![
            keys.marker(),
            keys.meta(),
            keys.id(),
            keys.delayed(),
            keys.completed(),
            keys.events(),
        ],
        "addPrioritizedJob" => vec![
            keys.marker(),
            keys.meta(),
            keys.id(),
            keys.prioritized(),
            keys.delayed(),
            keys.completed(),
            keys.active(),
            keys.events(),
            keys.pc(),
        ],
        _ => vec![],
    }
}

/// The script that adds a job without children.
pub(super) fn add_script_name(opts: &crate::options::JobOptions) -> &'static str {
    if opts.delay.unwrap_or(0) > 0 {
        "addDelayedJob"
    } else if opts.priority.unwrap_or(0) > 0 {
        "addPrioritizedJob"
    } else {
        "addStandardJob"
    }
}

fn parse_added_job_id(result: redis::Value) -> Result<String, Error> {
    match result {
        redis::Value::BulkString(bytes) => Ok(String::from_utf8_lossy(&bytes).to_string()),
        redis::Value::SimpleString(value) => Ok(value),
        redis::Value::Int(code) if code < 0 => Err(Error::from_script_code(code)),
        redis::Value::Int(job_id) => Ok(job_id.to_string()),
        value => Err(Error::InvalidConfig(format!(
            "unexpected add job script result: {:?}",
            value
        ))),
    }
}

fn counts_of(result: redis::Value) -> Vec<u64> {
    match result {
        redis::Value::Array(arr) => arr
            .into_iter()
            .map(|v| match v {
                redis::Value::Int(n) => n.max(0) as u64,
                _ => 0,
            })
            .collect(),
        _ => Vec::new(),
    }
}

/// The cursor of a bulk script: positive while more work may remain.
fn cursor_of(result: &redis::Value) -> Result<i64, Error> {
    match result {
        redis::Value::Int(code) if *code < 0 => Err(Error::from_script_code(*code)),
        redis::Value::Int(n) => Ok(*n),
        _ => Ok(0),
    }
}

impl RedisBackend {
    /// Build the script, keys and arguments to add `job` and run it.
    fn add_job_future<'a>(
        &'a self,
        job: &'a NewJob,
    ) -> Result<impl std::future::Future<Output = Result<String, Error>> + 'a, Error> {
        let opts = &job.opts;
        let script_name = add_script_name(opts);
        let script = self.script(script_name)?.clone();
        let keys = add_job_keys(&self.keys, script_name);

        let parent = opts
            .parent
            .as_ref()
            .map(|parent| self.parent_args(parent))
            .transpose()?;
        let argv1 = pack::pack_add_args(&AddArgs {
            key_prefix: &self.keys.key_prefix(),
            base_key: &self.keys.base(),
            job_id: opts.job_id.as_deref().unwrap_or(""),
            name: &job.name,
            timestamp: opts.timestamp.unwrap_or_else(now_ms),
            parent: parent.as_ref(),
            opts,
            defer_parent_release: false,
        });
        let argv2 = serde_json::to_string(&job.data)?.into_bytes();
        let argv3 = pack::pack_job_opts(opts);
        let mut conn = self.live_connection()?;

        Ok(async move {
            let args: Vec<&[u8]> = vec![&argv1, &argv2, &argv3];
            let result = script.execute(&mut conn, &keys, &args).await?;
            parse_added_job_id(result)
        })
    }

    pub(super) async fn add_job_impl(&self, job: &NewJob) -> Result<String, Error> {
        let id = self.add_job_future(job)?.await?;
        debug!(job_id = %id, name = %job.name, "job added");
        Ok(id)
    }

    pub(super) async fn add_jobs_impl(&self, jobs: &[NewJob]) -> Result<Vec<String>, Error> {
        // Run all adds concurrently since the connection is multiplexed.
        let futures = jobs
            .iter()
            .map(|job| self.add_job_future(job))
            .collect::<Result<Vec<_>, Error>>()?;
        futures::future::join_all(futures)
            .await
            .into_iter()
            .collect()
    }

    pub(super) async fn pause_impl(&self, paused: bool) -> Result<(), Error> {
        let k = &self.keys;
        let (keys, arg) = if paused {
            (
                vec![
                    k.wait(),
                    k.paused(),
                    k.meta(),
                    k.prioritized(),
                    k.events(),
                    k.delayed(),
                    k.marker(),
                ],
                "paused",
            )
        } else {
            (
                vec![
                    k.paused(),
                    k.wait(),
                    k.meta(),
                    k.prioritized(),
                    k.events(),
                    k.delayed(),
                    k.marker(),
                ],
                "resumed",
            )
        };
        self.run("pause", &keys, &[arg.as_bytes()]).await?;
        debug!(paused, "queue pause state changed");
        Ok(())
    }

    pub(super) async fn is_paused_impl(&self) -> Result<bool, Error> {
        let mut conn = self.live_connection()?;
        let paused: Option<String> = redis::cmd("HGET")
            .arg(self.keys.meta())
            .arg("paused")
            .query_async(&mut conn)
            .await?;
        Ok(paused.as_deref() == Some("1"))
    }

    pub(super) async fn drain_impl(&self, delayed: bool) -> Result<(), Error> {
        let k = &self.keys;
        let keys = vec![
            k.wait(),
            k.paused(),
            k.delayed(),
            k.prioritized(),
            k.repeat(),
        ];
        let prefix = k.key_prefix();
        let delayed_str = if delayed { "1" } else { "0" };
        self.run("drain", &keys, &[prefix.as_bytes(), delayed_str.as_bytes()])
            .await?;
        debug!(delayed, "queue drained");
        Ok(())
    }

    /// Remove up to `limit` jobs of the set `set` (`wait`, `paused`, `active`,
    /// `delayed`, `prioritized`, `completed` or `failed`) that finished before
    /// `timestamp`.
    pub(super) async fn clean_set_impl(
        &self,
        set: &str,
        timestamp: u64,
        limit: u64,
    ) -> Result<Vec<String>, Error> {
        let k = &self.keys;
        let set_key = match set {
            "completed" => k.completed(),
            "failed" => k.failed(),
            "wait" => k.wait(),
            "active" => k.active(),
            "delayed" => k.delayed(),
            "paused" => k.paused(),
            "prioritized" => k.prioritized(),
            _ => return Err(Error::InvalidConfig(format!("invalid state: {set}"))),
        };

        let max_total = if limit == 0 { u64::MAX } else { limit };
        let mut all_deleted: Vec<String> = Vec::new();

        let keys = vec![set_key, k.events(), k.repeat()];
        let prefix = k.key_prefix();
        let ts_str = timestamp.to_string();

        loop {
            // Never ask for more than what is left of the limit.
            let remaining = max_total.saturating_sub(all_deleted.len() as u64);
            let max_per_call: u64 = remaining.min(10_000);
            let limit_str = max_per_call.to_string();
            let args: Vec<&[u8]> = vec![
                prefix.as_bytes(),
                ts_str.as_bytes(),
                limit_str.as_bytes(),
                set.as_bytes(),
            ];
            let result = self.run("cleanJobsInSet", &keys, &args).await?;
            let batch = value_to_strings(&result);

            let batch_len = batch.len() as u64;
            all_deleted.extend(batch);

            if batch_len < max_per_call || all_deleted.len() as u64 >= max_total {
                break;
            }
        }

        Ok(all_deleted)
    }

    /// [`Backend::clean_jobs`](crate::backend::Backend::clean_jobs) addressed by
    /// the name of the Redis structure, which also reaches the `paused` list.
    pub(crate) async fn clean_jobs_by_name(
        &self,
        set: &str,
        timestamp: u64,
        limit: u64,
    ) -> Result<Vec<String>, Error> {
        self.clean_set_impl(
            if set == "waiting" { "wait" } else { set },
            timestamp,
            limit,
        )
        .await
    }

    pub(super) async fn obliterate_impl(&self, force: bool, count: u64) -> Result<i64, Error> {
        let keys = vec![self.keys.meta(), self.keys.key_prefix()];
        let count_str = count.to_string();
        let force_str = if force { "1" } else { "0" };
        let result = self
            .run(
                "obliterate",
                &keys,
                &[count_str.as_bytes(), force_str.as_bytes()],
            )
            .await?;
        cursor_of(&result)
    }

    pub(super) async fn retry_finished_jobs_impl(
        &self,
        state: JobState,
        count: u64,
        timestamp: u64,
    ) -> Result<i64, Error> {
        let state_name = match state {
            JobState::Completed => "completed",
            JobState::Failed => "failed",
            other => {
                return Err(Error::InvalidConfig(format!(
                    "only completed or failed jobs can be retried, got {other}"
                )))
            }
        };
        self.move_jobs_to_wait(self.keys.get(state_name), state_name, count, timestamp)
            .await
    }

    pub(super) async fn promote_jobs_impl(&self, count: u64) -> Result<i64, Error> {
        // Number.MAX_SAFE_INTEGER, so all delayed jobs match.
        let timestamp: u64 = 9_007_199_254_740_991;
        self.move_jobs_to_wait(self.keys.delayed(), "delayed", count, timestamp)
            .await
    }

    async fn move_jobs_to_wait(
        &self,
        state_key: String,
        state_name: &str,
        count: u64,
        timestamp: u64,
    ) -> Result<i64, Error> {
        let k = &self.keys;
        let keys = vec![
            k.key_prefix(),
            k.events(),
            state_key,
            k.wait(),
            k.paused(),
            k.meta(),
            k.active(),
            k.marker(),
            k.prioritized(),
            k.pc(),
        ];
        let count_str = count.to_string();
        let ts_str = timestamp.to_string();
        let result = self
            .run(
                "moveJobsToWait",
                &keys,
                &[
                    count_str.as_bytes(),
                    ts_str.as_bytes(),
                    state_name.as_bytes(),
                ],
            )
            .await?;
        // Only an explicit `1` means that more jobs remain.
        Ok(match result {
            redis::Value::Int(1) => 1,
            _ => 0,
        })
    }

    pub(super) async fn get_counts_impl(&self, types: &[String]) -> Result<Vec<u64>, Error> {
        let keys = vec![self.keys.key_prefix()];
        let transformed = script_types(types);
        let args: Vec<&[u8]> = transformed.iter().map(|s| s.as_bytes()).collect();
        Ok(counts_of(self.run("getCounts", &keys, &args).await?))
    }

    pub(super) async fn get_delayed_count_impl(&self, before: u64) -> Result<u64, Error> {
        let keys = vec![self.keys.key_prefix()];
        let before = before.to_string();
        let args: Vec<&[u8]> = vec![before.as_bytes(), b"delayed"];
        Ok(counts_of(self.run("getCounts", &keys, &args).await?)
            .first()
            .copied()
            .unwrap_or(0))
    }

    pub(super) async fn get_counts_per_priority_impl(
        &self,
        priorities: &[u32],
    ) -> Result<Vec<u64>, Error> {
        let keys = vec![self.keys.wait(), self.keys.prioritized()];
        let prio_strs: Vec<String> = priorities.iter().map(|p| p.to_string()).collect();
        let args: Vec<&[u8]> = prio_strs.iter().map(|s| s.as_bytes()).collect();
        Ok(counts_of(
            self.run("getCountsPerPriority", &keys, &args).await?,
        ))
    }

    pub(super) async fn get_ranges_impl(
        &self,
        types: &[String],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<String>, Error> {
        // The Lua script uses the queue key prefix (with trailing colon) as KEYS[1].
        let keys = vec![self.keys.key_prefix()];
        let start_s = start.to_string();
        let end_s = end.to_string();
        let asc_s = if asc { "1" } else { "0" };
        let transformed = script_types(types);

        let mut args: Vec<&[u8]> = vec![start_s.as_bytes(), end_s.as_bytes(), asc_s.as_bytes()];
        for t in &transformed {
            args.push(t.as_bytes());
        }

        let result = self.run("getRanges", &keys, &args).await?;

        // The script returns an array (one entry per state) of arrays of IDs.
        // For list-based states (wait/paused/active) read in ascending order we
        // must reverse the group — this mirrors the Node.js getter, which
        // reverses `lrange` results when `asc` is set.
        let mut out: Vec<String> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();

        if let redis::Value::Array(groups) = result {
            for (i, group) in groups.into_iter().enumerate() {
                let is_list = matches!(
                    transformed.get(i).map(|s| s.as_str()),
                    Some("wait") | Some("paused") | Some("active")
                );
                let mut ids: Vec<String> = match group {
                    redis::Value::Array(items) => items
                        .iter()
                        .filter_map(|v| match v {
                            redis::Value::BulkString(_) | redis::Value::SimpleString(_) => {
                                value_to_string(v)
                            }
                            _ => None,
                        })
                        .collect(),
                    other => value_to_string(&other).into_iter().collect(),
                };
                if asc && is_list {
                    ids.reverse();
                }
                for id in ids {
                    if seen.insert(id.clone()) {
                        out.push(id);
                    }
                }
            }
        }

        Ok(out)
    }

    pub(super) async fn get_jobs_impl(
        &self,
        types: &[String],
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<JobRecord>, Error> {
        let keys = vec![self.keys.key_prefix()];
        let start_s = start.to_string();
        let end_s = end.to_string();
        let asc_s = if asc { "1" } else { "0" };
        let max_iterations_s = GET_JOBS_MAX_BACKFILL_ITERATIONS.to_string();
        let transformed = script_types(types);

        let mut args: Vec<&[u8]> = vec![
            start_s.as_bytes(),
            end_s.as_bytes(),
            asc_s.as_bytes(),
            max_iterations_s.as_bytes(),
        ];
        for t in &transformed {
            args.push(t.as_bytes());
        }

        let result = self.run("getJobs", &keys, &args).await?;

        let mut jobs = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();

        if let redis::Value::Array(groups) = result {
            for group in groups {
                let redis::Value::Array(entries) = group else {
                    continue;
                };

                for entry in entries {
                    let redis::Value::Array(entry) = entry else {
                        continue;
                    };
                    let mut iter = entry.iter();
                    let (Some(id), Some(fields)) = (iter.next(), iter.next()) else {
                        continue;
                    };
                    let Some(job_id) = value_to_string(id) else {
                        continue;
                    };
                    let fields = flat_to_map(fields);
                    if fields.is_empty() {
                        continue;
                    }
                    if seen.insert(job_id.clone()) {
                        jobs.push(JobRecord::from_redis_hash(&job_id, &fields));
                    }
                }
            }
        }

        Ok(jobs)
    }

    pub(super) async fn get_state_impl(&self, job_id: &str) -> Result<JobState, Error> {
        let k = &self.keys;
        let keys = vec![
            k.completed(),
            k.failed(),
            k.delayed(),
            k.active(),
            k.wait(),
            k.paused(),
            k.waiting_children(),
            k.prioritized(),
        ];
        let result = self.run("getState", &keys, &[job_id.as_bytes()]).await?;
        match result {
            redis::Value::BulkString(bytes) => {
                Ok(JobState::from_redis_str(&String::from_utf8_lossy(&bytes)))
            }
            redis::Value::SimpleString(s) => Ok(JobState::from_redis_str(&s)),
            _ => Ok(JobState::Unknown),
        }
    }

    pub(super) async fn get_job_impl(&self, job_id: &str) -> Result<Option<JobRecord>, Error> {
        let fields = self.hash_of(&self.job_key(job_id)).await?;
        if fields.is_empty() {
            return Ok(None);
        }
        Ok(Some(JobRecord::from_redis_hash(job_id, &fields)))
    }

    /// `HGETALL key` as a map.
    pub(super) async fn hash_of(&self, key: &str) -> Result<HashMap<String, String>, Error> {
        let mut conn = self.live_connection()?;
        Ok(redis::cmd("HGETALL")
            .arg(key)
            .query_async(&mut conn)
            .await?)
    }

    pub(super) async fn remove_impl(
        &self,
        job_id: &str,
        remove_children: bool,
    ) -> Result<bool, Error> {
        let keys = vec![self.job_key(job_id), self.keys.repeat()];
        let prefix = self.keys.key_prefix();
        let flag: &[u8] = if remove_children { b"1" } else { b"0" };
        let result = self
            .run(
                "removeJob",
                &keys,
                &[job_id.as_bytes(), flag, prefix.as_bytes()],
            )
            .await?;

        match result {
            // 1 = removed, 0 = job (or a dependency) is locked. Mirroring
            // Node.js, a locked job is a normal "not removed" outcome rather
            // than an error.
            redis::Value::Int(1) => Ok(true),
            redis::Value::Int(0) => Ok(false),
            redis::Value::Int(code) if code < 0 => {
                if code == error_code::JOB_BELONGS_TO_JOB_SCHEDULER {
                    Err(Error::Script {
                        code,
                        message: format!(
                            "Job {} belongs to a job scheduler and cannot be removed directly. removeJob",
                            job_id
                        ),
                    })
                } else {
                    Err(Error::from_script_code(code))
                }
            }
            _ => Ok(false),
        }
    }

    pub(super) async fn remove_unprocessed_children_impl(&self, job_id: &str) -> Result<(), Error> {
        let keys = vec![self.job_key(job_id), self.keys.meta()];
        let prefix = self.keys.key_prefix();
        self.run(
            "removeUnprocessedChildren",
            &keys,
            &[prefix.as_bytes(), job_id.as_bytes()],
        )
        .await?;
        Ok(())
    }

    pub(super) async fn is_maxed_impl(&self) -> Result<bool, Error> {
        let keys = vec![self.keys.meta(), self.keys.active()];
        let result = self.run("isMaxed", &keys, &[]).await?;
        Ok(matches!(result, redis::Value::Int(1)) || matches!(result, redis::Value::Boolean(true)))
    }

    pub(super) async fn get_rate_limit_ttl_impl(&self, max_jobs: u64) -> Result<i64, Error> {
        let keys = vec![self.keys.limiter(), self.keys.meta()];
        let max_jobs = max_jobs.to_string();
        let result = self
            .run("getRateLimitTtl", &keys, &[max_jobs.as_bytes()])
            .await?;
        Ok(match result {
            redis::Value::Int(n) => n,
            _ => 0,
        })
    }

    pub(super) async fn set_rate_limit_impl(&self, ttl: u64) -> Result<(), Error> {
        let mut conn = self.live_connection()?;
        redis::cmd("SET")
            .arg(self.keys.limiter())
            .arg(MAX_SAFE_INTEGER)
            .arg("PX")
            .arg(ttl)
            .query_async::<()>(&mut conn)
            .await?;
        Ok(())
    }

    pub(super) async fn remove_rate_limit_impl(&self) -> Result<bool, Error> {
        let mut conn = self.live_connection()?;
        let removed: u32 = redis::cmd("DEL")
            .arg(self.keys.limiter())
            .query_async(&mut conn)
            .await?;
        Ok(removed > 0)
    }

    pub(super) async fn get_metrics_impl(
        &self,
        state: JobState,
        start: i64,
        end: i64,
    ) -> Result<Metrics, Error> {
        let metric_type = match state {
            JobState::Completed => "completed",
            JobState::Failed => "failed",
            other => {
                return Err(Error::InvalidConfig(format!(
                    "metric type must be \"completed\" or \"failed\", got \"{other}\""
                )))
            }
        };
        let keys = vec![
            self.keys.get(&format!("metrics:{metric_type}")),
            self.keys.get(&format!("metrics:{metric_type}:data")),
        ];
        let start_s = start.to_string();
        let end_s = end.to_string();
        let result = self
            .run("getMetrics", &keys, &[start_s.as_bytes(), end_s.as_bytes()])
            .await?;

        // The script returns [meta(array of 3), data(array), count(int)].
        use super::parse::value_as_u64 as parse_u64;
        let mut metrics = Metrics::default();
        if let redis::Value::Array(parts) = result {
            if let Some(redis::Value::Array(meta)) = parts.first() {
                metrics.meta.count = meta.first().map(parse_u64).unwrap_or(0);
                metrics.meta.prev_ts = meta.get(1).map(parse_u64).unwrap_or(0);
                metrics.meta.prev_count = meta.get(2).map(parse_u64).unwrap_or(0);
            }
            if let Some(redis::Value::Array(data)) = parts.get(1) {
                metrics.data = data.iter().map(parse_u64).collect();
            }
            if let Some(count) = parts.get(2) {
                metrics.count = parse_u64(count);
            }
        }
        Ok(metrics)
    }

    pub(super) async fn set_queue_meta_impl(
        &self,
        values: &[(String, String)],
    ) -> Result<(), Error> {
        if values.is_empty() {
            return Ok(());
        }
        let mut conn = self.live_connection()?;
        let mut cmd = redis::cmd("HSET");
        cmd.arg(self.keys.meta());
        for (field, value) in values {
            cmd.arg(field).arg(value);
        }
        cmd.query_async::<()>(&mut conn).await?;
        Ok(())
    }

    pub(super) async fn get_queue_meta_field_impl(
        &self,
        field: &str,
    ) -> Result<Option<String>, Error> {
        let mut conn = self.live_connection()?;
        Ok(redis::cmd("HGET")
            .arg(self.keys.meta())
            .arg(field)
            .query_async(&mut conn)
            .await?)
    }

    pub(super) async fn get_queue_meta_impl(&self) -> Result<HashMap<String, String>, Error> {
        self.hash_of(&self.keys.meta()).await
    }

    pub(super) async fn remove_queue_meta_fields_impl(&self, fields: &[&str]) -> Result<(), Error> {
        if fields.is_empty() {
            return Ok(());
        }
        let mut conn = self.live_connection()?;
        let mut cmd = redis::cmd("HDEL");
        cmd.arg(self.keys.meta());
        for field in fields {
            cmd.arg(*field);
        }
        cmd.query_async::<()>(&mut conn).await?;
        Ok(())
    }

    pub(super) async fn get_deduplication_job_id_impl(
        &self,
        dedup_id: &str,
    ) -> Result<Option<String>, Error> {
        let mut conn = self.live_connection()?;
        let result: redis::Value = redis::cmd("GET")
            .arg(self.dedup_key(dedup_id))
            .query_async(&mut conn)
            .await?;
        Ok(value_to_string(&result))
    }

    pub(super) async fn remove_deduplication_key_impl(
        &self,
        dedup_id: &str,
        job_id: &str,
    ) -> Result<bool, Error> {
        let keys = vec![self.dedup_key(dedup_id)];
        let result = self
            .run("removeDeduplicationKey", &keys, &[job_id.as_bytes()])
            .await?;
        Ok(matches!(result, redis::Value::Int(1)))
    }

    pub(super) async fn delete_deduplication_key_impl(
        &self,
        dedup_id: &str,
    ) -> Result<bool, Error> {
        let mut conn = self.live_connection()?;
        let deleted: u64 = redis::cmd("DEL")
            .arg(self.dedup_key(dedup_id))
            .query_async(&mut conn)
            .await?;
        Ok(deleted > 0)
    }

    fn dedup_key(&self, dedup_id: &str) -> String {
        format!("{}:de:{}", self.keys.base(), dedup_id)
    }
}
