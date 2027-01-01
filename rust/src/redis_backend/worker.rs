//! Worker-side state transitions of the Redis backend.

use std::collections::HashMap;

use super::pack;
use super::parse::{element_as_u64, value_to_string, value_to_strings};
use super::{now_ms, RedisBackend};
use crate::backend::{
    FailureInfo, FetchResult, FinishOptions, FinishResult, JobRecord, MoveToActiveOptions,
    MoveToDelayedOptions, StalledOptions, WaitResult,
};
use crate::error::Error;
use crate::types::{JobState, RetryOptions};

/// A lock token as the scripts expect it: `"0"` skips the lock check.
fn lock_token(token: &str) -> &str {
    if token.is_empty() {
        "0"
    } else {
        token
    }
}

/// Parse the `[jobData, jobId, rateLimitDelay, delayUntil]` reply of
/// `moveToActive`, which the finishing scripts return as well when they fetch
/// the next job.
pub(super) fn parse_fetch_result(result: &redis::Value) -> Result<FetchResult, Error> {
    match result {
        redis::Value::Nil => Ok(FetchResult::default()),
        redis::Value::Array(arr) if arr.len() >= 2 => {
            let hints = FetchResult {
                job: None,
                rate_limit_delay: element_as_u64(arr, 2),
                next_delayed_at: element_as_u64(arr, 3),
            };
            // arr[0] = array of field/value pairs from HGETALL
            // arr[1] = job ID (or "0" if no job)
            let (Some(redis::Value::Array(fields)), Some(redis::Value::BulkString(id_bytes))) =
                (arr.first(), arr.get(1))
            else {
                return Ok(hints);
            };
            let job_id = String::from_utf8_lossy(id_bytes).to_string();
            if job_id == "0" || fields.is_empty() {
                return Ok(hints);
            }

            let mut map = HashMap::new();
            for pair in fields.chunks_exact(2) {
                if let (redis::Value::BulkString(k), redis::Value::BulkString(v)) =
                    (&pair[0], &pair[1])
                {
                    map.insert(
                        String::from_utf8_lossy(k).to_string(),
                        String::from_utf8_lossy(v).to_string(),
                    );
                }
            }
            if map.is_empty() {
                return Ok(FetchResult::default());
            }

            Ok(FetchResult {
                job: Some(JobRecord::from_redis_hash(&job_id, &map)),
                ..Default::default()
            })
        }
        redis::Value::Int(code) if *code < 0 => Err(Error::from_script_code(*code)),
        _ => Ok(FetchResult::default()),
    }
}

fn check_script_code(result: &redis::Value) -> Result<(), Error> {
    match result {
        redis::Value::Int(code) if *code < 0 => Err(Error::from_script_code(*code)),
        _ => Ok(()),
    }
}

fn flag(value: bool) -> &'static str {
    if value {
        "1"
    } else {
        "0"
    }
}

impl RedisBackend {
    fn move_to_active_keys(&self) -> Vec<String> {
        let k = &self.keys;
        vec![
            k.wait(),
            k.active(),
            k.prioritized(),
            k.events(),
            k.stalled(),
            k.limiter(),
            k.delayed(),
            k.paused(),
            k.meta(),
            k.pc(),
            k.marker(),
        ]
    }

    pub(super) async fn move_to_active_impl(
        &self,
        opts: &MoveToActiveOptions,
    ) -> Result<FetchResult, Error> {
        let keys = self.move_to_active_keys();
        let prefix = self.keys.key_prefix();
        let now = now_ms().to_string();
        let packed = pack::pack_move_to_active_opts(
            &opts.token,
            opts.lock_duration,
            opts.worker_name.as_deref(),
            opts.limiter.as_ref(),
        );
        let result = self
            .run(
                "moveToActive",
                &keys,
                &[prefix.as_bytes(), now.as_bytes(), &packed],
            )
            .await?;
        parse_fetch_result(&result)
    }

    pub(super) async fn move_to_finished_impl(
        &self,
        job_id: &str,
        target: &str,
        value: &str,
        fields: &[(&str, String)],
        opts: &FinishOptions,
    ) -> Result<FinishResult, Error> {
        let k = &self.keys;
        let completed = target == "completed";
        let (field_name, target_set, metrics_key) = if completed {
            ("returnvalue", k.completed(), k.get("metrics:completed"))
        } else {
            ("failedReason", k.failed(), k.get("metrics:failed"))
        };

        // KEYS: the ten base keys, the target set, the job, its metrics and the marker.
        let keys = vec![
            k.wait(),
            k.active(),
            k.prioritized(),
            k.events(),
            k.stalled(),
            k.limiter(),
            k.delayed(),
            k.paused(),
            k.meta(),
            k.pc(),
            target_set,
            self.job_key(job_id),
            metrics_key,
            k.marker(),
        ];

        let now = now_ms();
        let now_str = now.to_string();
        let prefix = k.key_prefix();
        let packed = pack::pack_move_to_finished_opts(opts);
        let fields_to_update = pack::pack_fields_to_update(fields);
        let args: Vec<&[u8]> = vec![
            job_id.as_bytes(),
            now_str.as_bytes(),
            field_name.as_bytes(),
            value.as_bytes(),
            target.as_bytes(),
            flag(opts.fetch_next).as_bytes(),
            prefix.as_bytes(),
            &packed,
            &fields_to_update,
        ];

        let result = self.run("moveToFinished", &keys, &args).await?;
        check_script_code(&result)?;

        // When `fetch_next` is set, the script returns the next job in the same
        // shape as `moveToActive`. Any non-job result (rate limited, delayed
        // marker, drained) simply means there is nothing to chain into.
        let next = if opts.fetch_next {
            Some(parse_fetch_result(&result)?)
        } else {
            None
        };
        Ok(FinishResult {
            finished_on: now,
            next,
        })
    }

    pub(super) async fn move_to_delayed_impl(
        &self,
        job_id: &str,
        token: &str,
        delay: u64,
        opts: &MoveToDelayedOptions,
    ) -> Result<Option<FetchResult>, Error> {
        let k = &self.keys;
        let keys = vec![
            k.marker(),
            k.active(),
            k.prioritized(),
            k.delayed(),
            self.job_key(job_id),
            k.events(),
            k.meta(),
            k.stalled(),
            k.wait(),
            k.limiter(),
            k.pc(),
        ];

        let token = lock_token(token);
        let prefix = k.key_prefix();
        let now = now_ms().to_string();
        let delay_str = delay.to_string();
        let fields = super::job::retry_fields(opts.failure.as_ref());
        let fields_to_update = pack::pack_fields_to_update(&fields);
        let packed = pack::pack_move_to_active_opts(
            token,
            opts.lock_duration,
            opts.worker_name.as_deref(),
            opts.limiter.as_ref(),
        );
        let args: Vec<&[u8]> = vec![
            prefix.as_bytes(),
            now.as_bytes(),
            job_id.as_bytes(),
            token.as_bytes(),
            delay_str.as_bytes(),
            flag(opts.skip_attempt).as_bytes(),
            &fields_to_update,
            flag(opts.fetch_next).as_bytes(),
            &packed,
        ];

        let result = self.run("moveToDelayed", &keys, &args).await?;
        check_script_code(&result)?;
        if opts.fetch_next {
            Ok(Some(parse_fetch_result(&result)?))
        } else {
            Ok(None)
        }
    }

    pub(super) async fn move_job_from_active_to_wait_impl(
        &self,
        job_id: &str,
        token: &str,
    ) -> Result<u64, Error> {
        let k = &self.keys;
        let keys = vec![
            k.active(),
            k.wait(),
            k.stalled(),
            k.paused(),
            k.meta(),
            k.limiter(),
            k.prioritized(),
            k.marker(),
            k.events(),
        ];
        let job_key = self.job_key(job_id);
        let result = self
            .run(
                "moveJobFromActiveToWait",
                &keys,
                &[
                    job_id.as_bytes(),
                    lock_token(token).as_bytes(),
                    job_key.as_bytes(),
                ],
            )
            .await?;
        match result {
            redis::Value::Int(code) if code < 0 => Err(Error::from_script_code(code)),
            redis::Value::Int(pttl) => Ok(pttl.max(0) as u64),
            _ => Ok(0),
        }
    }

    pub(super) async fn move_to_waiting_children_impl(
        &self,
        job_id: &str,
        token: &str,
        child_key: Option<&str>,
    ) -> Result<bool, Error> {
        let k = &self.keys;
        let job_key = self.job_key(job_id);
        let keys = vec![
            k.active(),
            k.waiting_children(),
            job_key.clone(),
            format!("{job_key}:dependencies"),
            format!("{job_key}:unsuccessful"),
            k.stalled(),
            k.events(),
        ];
        let timestamp = now_ms().to_string();
        let prefix = k.key_prefix();
        let result = self
            .run(
                "moveToWaitingChildren",
                &keys,
                &[
                    lock_token(token).as_bytes(),
                    child_key.unwrap_or("").as_bytes(),
                    timestamp.as_bytes(),
                    job_id.as_bytes(),
                    prefix.as_bytes(),
                ],
            )
            .await?;

        match result {
            redis::Value::Int(0) => Ok(true),
            redis::Value::Int(1) => Ok(false),
            redis::Value::Int(code) if code < 0 => Err(Error::from_script_code(code)),
            redis::Value::Int(code) => Err(Error::InvalidConfig(format!(
                "moveToWaitingChildren returned unexpected code: {}",
                code
            ))),
            _ => Err(Error::InvalidConfig(
                "moveToWaitingChildren returned unexpected value".to_string(),
            )),
        }
    }

    pub(super) async fn retry_job_impl(
        &self,
        job_id: &str,
        token: &str,
        lifo: bool,
        failure: Option<&FailureInfo>,
    ) -> Result<(), Error> {
        let k = &self.keys;
        let keys = vec![
            k.active(),
            k.wait(),
            k.paused(),
            self.job_key(job_id),
            k.meta(),
            k.events(),
            k.delayed(),
            k.prioritized(),
            k.pc(),
            k.marker(),
            k.stalled(),
        ];
        let prefix = k.key_prefix();
        let now = now_ms().to_string();
        let push_cmd = if lifo { "RPUSH" } else { "LPUSH" };
        let fields = super::job::retry_fields(failure);
        let fields_to_update = pack::pack_fields_to_update(&fields);
        let args: Vec<&[u8]> = vec![
            prefix.as_bytes(),
            now.as_bytes(),
            push_cmd.as_bytes(),
            job_id.as_bytes(),
            lock_token(token).as_bytes(),
            &fields_to_update,
        ];
        check_script_code(&self.run("retryJob", &keys, &args).await?)
    }

    pub(super) async fn retry_finished_job_impl(
        &self,
        job_id: &str,
        state: JobState,
        lifo: bool,
        opts: &RetryOptions,
    ) -> Result<(), Error> {
        let (state_name, prop_val) = match state {
            JobState::Failed => ("failed", "failedReason"),
            JobState::Completed => ("completed", "returnvalue"),
            other => {
                return Err(Error::InvalidConfig(format!(
                    "only completed or failed jobs can be retried, got {other}"
                )))
            }
        };
        let k = &self.keys;
        let keys = vec![
            self.job_key(job_id),
            k.events(),
            k.get(state_name),
            k.wait(),
            k.meta(),
            k.active(),
            k.marker(),
            k.prioritized(),
            k.pc(),
        ];
        let push_cmd = if lifo { "RPUSH" } else { "LPUSH" };
        let args: Vec<&[u8]> = vec![
            job_id.as_bytes(),
            push_cmd.as_bytes(),
            prop_val.as_bytes(),
            state_name.as_bytes(),
            flag(opts.reset_attempts_made).as_bytes(),
            flag(opts.reset_attempts_started).as_bytes(),
        ];

        match self.run("reprocessJob", &keys, &args).await? {
            redis::Value::Int(1) => Ok(()),
            redis::Value::Int(code) if code < 0 => Err(Error::from_script_code(code)),
            redis::Value::Int(code) => Err(Error::InvalidConfig(format!(
                "reprocessJob failed with code {}",
                code
            ))),
            _ => Err(Error::InvalidConfig(
                "reprocessJob: unexpected response".to_string(),
            )),
        }
    }

    pub(super) async fn move_stalled_jobs_to_wait_impl(
        &self,
        opts: &StalledOptions,
    ) -> Result<Vec<String>, Error> {
        let k = &self.keys;
        let keys = vec![
            k.stalled(),
            k.wait(),
            k.active(),
            k.stalled_check(),
            k.meta(),
            k.paused(),
            k.marker(),
            k.events(),
            k.repeat(),
        ];
        let max = opts.max_stalled_count.to_string();
        let prefix = k.key_prefix();
        let now = now_ms().to_string();
        let interval = opts.interval.to_string();
        let result = self
            .run(
                "moveStalledJobsToWait",
                &keys,
                &[
                    max.as_bytes(),
                    prefix.as_bytes(),
                    now.as_bytes(),
                    interval.as_bytes(),
                ],
            )
            .await?;

        // A flat list of ids, or a list whose first element is the list of ids.
        Ok(match &result {
            redis::Value::Array(arr) => match arr.first() {
                Some(nested @ redis::Value::Array(_)) => value_to_strings(nested),
                _ => arr.iter().filter_map(value_to_string).collect(),
            },
            _ => Vec::new(),
        })
    }

    pub(super) async fn wait_for_job_impl(&self, timeout: u64) -> Result<WaitResult, Error> {
        // BZPOPMIN takes a timeout in (fractional) seconds. Guard against a zero
        // timeout, which Redis interprets as "block forever".
        let timeout_secs = (timeout.max(1) as f64) / 1000.0;
        let blocking = self.blocking().await?;
        let popped = self
            .until_closed(blocking.managed_bzpopmin(&self.keys.marker(), timeout_secs))
            .await?;
        Ok(match popped {
            // The score of the marker is the time the next delayed job is due, or
            // 0 when a job is available now.
            Some((_, _, score)) => WaitResult {
                woken: true,
                next_delayed_at: if score > 0.0 { score as u64 } else { 0 },
            },
            None => WaitResult::default(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bulk(s: &str) -> redis::Value {
        redis::Value::BulkString(s.as_bytes().to_vec())
    }

    #[test]
    fn nil_means_nothing_to_fetch() {
        let fetched = parse_fetch_result(&redis::Value::Nil).unwrap();
        assert!(fetched.job.is_none());
        assert_eq!(fetched.rate_limit_delay, 0);
        assert_eq!(fetched.next_delayed_at, 0);
    }

    #[test]
    fn rate_limit_and_delay_hints_are_reported() {
        let reply = redis::Value::Array(vec![
            redis::Value::Array(vec![]),
            bulk("0"),
            redis::Value::Int(250),
            redis::Value::Int(1_700_000_000_000),
        ]);
        let fetched = parse_fetch_result(&reply).unwrap();
        assert!(fetched.job.is_none());
        assert_eq!(fetched.rate_limit_delay, 250);
        assert_eq!(fetched.next_delayed_at, 1_700_000_000_000);
    }

    #[test]
    fn fetched_job_is_parsed_from_the_hash() {
        let reply = redis::Value::Array(vec![
            redis::Value::Array(vec![
                bulk("name"),
                bulk("send"),
                bulk("data"),
                bulk("{\"a\":1}"),
                bulk("atm"),
                bulk("2"),
            ]),
            bulk("7"),
            redis::Value::Int(0),
            redis::Value::Int(0),
        ]);
        let record = parse_fetch_result(&reply).unwrap().job.unwrap();
        assert_eq!(record.id, "7");
        assert_eq!(record.name, "send");
        assert_eq!(record.attempts_made, 2);
        assert_eq!(record.data, serde_json::json!({"a": 1}));
    }

    #[test]
    fn negative_codes_are_script_errors() {
        let err = parse_fetch_result(&redis::Value::Int(-1)).unwrap_err();
        assert!(matches!(err, Error::Script { code: -1, .. }));
    }

    #[test]
    fn empty_tokens_skip_the_lock_check() {
        assert_eq!(lock_token(""), "0");
        assert_eq!(lock_token("abc"), "abc");
    }
}
