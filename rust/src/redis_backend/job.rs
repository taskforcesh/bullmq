//! Job-level operations of the Redis backend.

use super::pack;
use super::parse::value_to_strings;
use super::{now_ms, RedisBackend};
use crate::backend::{Dependencies, DependenciesOptions, DependencyPage, FailureInfo, JobLock};
use crate::error::Error;
use crate::types::{DependenciesCount, JobProgress};
use std::collections::HashMap;

/// The processed, unprocessed, ignored and failed children of a parent.
type AllDependencies = (
    HashMap<String, String>,
    Vec<String>,
    HashMap<String, String>,
    Vec<String>,
);

/// Default size of a page of children.
const DEFAULT_PAGE_SIZE: u64 = 20;

/// The job fields a failure persists besides the failure reason.
pub(super) fn failure_fields(failure: &FailureInfo) -> Vec<(&'static str, String)> {
    if failure.stacktrace.is_empty() {
        return Vec::new();
    }
    vec![(
        "stacktrace",
        serde_json::to_string(&failure.stacktrace).unwrap_or_else(|_| "[]".to_string()),
    )]
}

/// The job fields to update when a job is retried or delayed after a failure.
pub(super) fn retry_fields(failure: Option<&FailureInfo>) -> Vec<(&'static str, String)> {
    let Some(failure) = failure else {
        return Vec::new();
    };
    let mut fields = vec![("failedReason", failure.reason.clone())];
    fields.extend(failure_fields(failure));
    fields
}

pub(super) fn serialize_progress_for_script(progress: &JobProgress) -> Result<String, Error> {
    match progress {
        // Match Node.js behavior: JSON.stringify(NaN/±Infinity) -> "null".
        JobProgress::Number(n) if !n.is_finite() => Ok("null".to_string()),
        _ => Ok(serde_json::to_string(progress)?),
    }
}

fn check_script_code(result: redis::Value) -> Result<(), Error> {
    match result {
        redis::Value::Int(code) if code < 0 => Err(Error::from_script_code(code)),
        _ => Ok(()),
    }
}

impl RedisBackend {
    pub(super) async fn update_data_impl(
        &self,
        job_id: &str,
        data: &serde_json::Value,
    ) -> Result<(), Error> {
        let data_json = serde_json::to_string(data).unwrap_or_default();
        let keys = vec![self.job_key(job_id)];
        check_script_code(
            self.run("updateData", &keys, &[data_json.as_bytes()])
                .await?,
        )
    }

    pub(super) async fn update_progress_impl(
        &self,
        job_id: &str,
        progress: &JobProgress,
    ) -> Result<(), Error> {
        let progress_json = serialize_progress_for_script(progress)?;
        let keys = vec![self.job_key(job_id), self.keys.events(), self.keys.meta()];
        check_script_code(
            self.run(
                "updateProgress",
                &keys,
                &[job_id.as_bytes(), progress_json.as_bytes()],
            )
            .await?,
        )
    }

    pub(super) async fn add_log_impl(
        &self,
        job_id: &str,
        row: &str,
        keep_logs: Option<u32>,
    ) -> Result<u64, Error> {
        let job_key = self.job_key(job_id);
        let logs_key = format!("{job_key}:logs");
        let keep = match keep_logs {
            Some(n) if n > 0 => n.to_string(),
            _ => String::new(),
        };
        let keys = vec![job_key, logs_key];
        let result = self
            .run(
                "addLog",
                &keys,
                &[job_id.as_bytes(), row.as_bytes(), keep.as_bytes()],
            )
            .await?;
        match result {
            redis::Value::Int(code) if code < 0 => Err(Error::from_script_code(code)),
            redis::Value::Int(count) => Ok(count as u64),
            _ => Ok(0),
        }
    }

    pub(super) async fn clear_logs_impl(
        &self,
        job_id: &str,
        keep_logs: Option<u32>,
    ) -> Result<(), Error> {
        let logs_key = format!("{}:logs", self.job_key(job_id));
        let mut conn = self.live_connection()?;
        match keep_logs {
            Some(n) if n > 0 => {
                redis::cmd("LTRIM")
                    .arg(&logs_key)
                    .arg(-(n as i64))
                    .arg(-1)
                    .query_async::<()>(&mut conn)
                    .await?;
            }
            _ => {
                redis::cmd("DEL")
                    .arg(&logs_key)
                    .query_async::<()>(&mut conn)
                    .await?;
            }
        }
        Ok(())
    }

    pub(super) async fn get_job_logs_impl(
        &self,
        job_id: &str,
        start: i64,
        end: i64,
    ) -> Result<(Vec<String>, u64), Error> {
        let logs_key = format!("{}:logs", self.job_key(job_id));
        let mut conn = self.live_connection()?;
        let (logs, count): (Vec<String>, u64) = redis::pipe()
            .cmd("LRANGE")
            .arg(&logs_key)
            .arg(start)
            .arg(end)
            .cmd("LLEN")
            .arg(&logs_key)
            .query_async(&mut conn)
            .await?;
        Ok((logs, count))
    }

    pub(super) async fn change_delay_impl(&self, job_id: &str, delay: u64) -> Result<(), Error> {
        let k = &self.keys;
        let keys = vec![k.delayed(), k.meta(), k.marker(), k.events()];
        let delay_str = delay.to_string();
        let now_str = now_ms().to_string();
        let job_key = self.job_key(job_id);
        check_script_code(
            self.run(
                "changeDelay",
                &keys,
                &[
                    delay_str.as_bytes(),
                    now_str.as_bytes(),
                    job_id.as_bytes(),
                    job_key.as_bytes(),
                ],
            )
            .await?,
        )
    }

    pub(super) async fn change_priority_impl(
        &self,
        job_id: &str,
        priority: u32,
        lifo: bool,
    ) -> Result<(), Error> {
        let k = &self.keys;
        let keys = vec![
            k.wait(),
            k.paused(),
            k.meta(),
            k.prioritized(),
            k.active(),
            k.pc(),
            k.marker(),
        ];
        let priority_str = priority.to_string();
        let prefix = k.key_prefix();
        let lifo_str = if lifo { "1" } else { "0" };
        check_script_code(
            self.run(
                "changePriority",
                &keys,
                &[
                    priority_str.as_bytes(),
                    prefix.as_bytes(),
                    job_id.as_bytes(),
                    lifo_str.as_bytes(),
                ],
            )
            .await?,
        )
    }

    pub(super) async fn promote_impl(&self, job_id: &str) -> Result<(), Error> {
        let k = &self.keys;
        let keys = vec![
            k.delayed(),
            k.wait(),
            k.paused(),
            k.meta(),
            k.prioritized(),
            k.active(),
            k.pc(),
            k.events(),
            k.marker(),
        ];
        let prefix = k.key_prefix();
        check_script_code(
            self.run("promote", &keys, &[prefix.as_bytes(), job_id.as_bytes()])
                .await?,
        )
    }

    pub(super) async fn extend_lock_impl(
        &self,
        job_id: &str,
        token: &str,
        duration: u64,
    ) -> Result<(), Error> {
        let keys = vec![
            format!("{}:lock", self.job_key(job_id)),
            self.keys.stalled(),
        ];
        let duration = duration.to_string();
        let result = self
            .run(
                "extendLock",
                &keys,
                &[token.as_bytes(), duration.as_bytes(), job_id.as_bytes()],
            )
            .await?;
        match result {
            redis::Value::Int(1) => Ok(()),
            _ => Err(Error::JobLockNotExist(job_id.to_string())),
        }
    }

    pub(super) async fn extend_locks_impl(
        &self,
        locks: &[JobLock],
        duration: u64,
    ) -> Result<Vec<String>, Error> {
        if locks.is_empty() {
            return Ok(Vec::new());
        }
        let tokens: Vec<&str> = locks.iter().map(|l| l.token.as_str()).collect();
        let ids: Vec<&str> = locks.iter().map(|l| l.job_id.as_str()).collect();
        let tokens = pack::pack_string_array(&tokens);
        let ids = pack::pack_string_array(&ids);
        let prefix = self.keys.key_prefix();
        let duration = duration.to_string();
        let keys = vec![self.keys.stalled()];
        let result = self
            .run(
                "extendLocks",
                &keys,
                &[prefix.as_bytes(), &tokens, &ids, duration.as_bytes()],
            )
            .await?;
        Ok(value_to_strings(&result))
    }

    pub(super) async fn remove_child_dependency_impl(
        &self,
        job_id: &str,
        parent_key: &str,
    ) -> Result<bool, Error> {
        let keys = vec![self.keys.key_prefix()];
        let job_key = self.job_key(job_id);
        let result = self
            .run(
                "removeChildDependency",
                &keys,
                &[job_key.as_bytes(), parent_key.as_bytes()],
            )
            .await?;

        match result {
            redis::Value::Int(0) => Ok(true),
            redis::Value::Int(1) => Ok(false),
            redis::Value::Int(-1) => Err(Error::InvalidConfig(format!(
                "Missing key for job {}. removeChildDependency",
                job_id
            ))),
            redis::Value::Int(-5) => Err(Error::InvalidConfig(format!(
                "Missing key for parent job {}. removeChildDependency",
                parent_key
            ))),
            _ => Ok(false),
        }
    }

    pub(super) async fn get_dependency_counts_impl(
        &self,
        job_id: &str,
    ) -> Result<DependenciesCount, Error> {
        let job_key = self.job_key(job_id);
        let mut conn = self.live_connection()?;
        let (processed, unprocessed, ignored, failed): (u64, u64, u64, u64) = redis::pipe()
            .cmd("HLEN")
            .arg(format!("{job_key}:processed"))
            .cmd("SCARD")
            .arg(format!("{job_key}:dependencies"))
            .cmd("HLEN")
            .arg(format!("{job_key}:failed"))
            .cmd("ZCARD")
            .arg(format!("{job_key}:unsuccessful"))
            .query_async(&mut conn)
            .await?;

        Ok(DependenciesCount {
            processed,
            unprocessed,
            ignored,
            failed,
        })
    }

    pub(super) async fn get_dependencies_impl(
        &self,
        job_id: &str,
        opts: Option<&DependenciesOptions>,
    ) -> Result<Dependencies, Error> {
        let job_key = self.job_key(job_id);
        let processed_key = format!("{job_key}:processed");
        let pending_key = format!("{job_key}:dependencies");
        let ignored_key = format!("{job_key}:failed");
        let failed_key = format!("{job_key}:unsuccessful");
        let mut conn = self.live_connection()?;

        let Some(opts) = opts else {
            let (processed, unprocessed, ignored, failed): AllDependencies = redis::pipe()
                .cmd("HGETALL")
                .arg(&processed_key)
                .cmd("SMEMBERS")
                .arg(&pending_key)
                .cmd("HGETALL")
                .arg(&ignored_key)
                .cmd("ZRANGE")
                .arg(&failed_key)
                .arg(0)
                .arg(-1)
                .query_async(&mut conn)
                .await?;
            return Ok(Dependencies {
                processed: Some(processed),
                unprocessed: Some(unprocessed),
                ignored: Some(ignored),
                failed: Some(failed),
                ..Default::default()
            });
        };

        let page_size = |page: &DependencyPage| {
            if page.count == 0 {
                DEFAULT_PAGE_SIZE
            } else {
                page.count
            }
        };
        let mut deps = Dependencies::default();

        if let Some(page) = &opts.processed {
            let (cursor, flat): (u64, Vec<String>) = redis::cmd("HSCAN")
                .arg(&processed_key)
                .arg(page.cursor)
                .arg("COUNT")
                .arg(page_size(page))
                .query_async(&mut conn)
                .await?;
            deps.processed = Some(pairs(flat));
            deps.next_processed_cursor = cursor;
        }
        if let Some(page) = &opts.unprocessed {
            let (cursor, members): (u64, Vec<String>) = redis::cmd("SSCAN")
                .arg(&pending_key)
                .arg(page.cursor)
                .arg("COUNT")
                .arg(page_size(page))
                .query_async(&mut conn)
                .await?;
            deps.unprocessed = Some(members);
            deps.next_unprocessed_cursor = cursor;
        }
        if let Some(page) = &opts.ignored {
            let (cursor, flat): (u64, Vec<String>) = redis::cmd("HSCAN")
                .arg(&ignored_key)
                .arg(page.cursor)
                .arg("COUNT")
                .arg(page_size(page))
                .query_async(&mut conn)
                .await?;
            deps.ignored = Some(pairs(flat));
            deps.next_ignored_cursor = cursor;
        }
        if let Some(page) = &opts.failed {
            // The sorted set has no scan cursor: the cursor is the offset of the
            // next page.
            let size = page_size(page);
            let members: Vec<String> = redis::cmd("ZRANGE")
                .arg(&failed_key)
                .arg(page.cursor)
                .arg(page.cursor.saturating_add(size).saturating_sub(1))
                .query_async(&mut conn)
                .await?;
            deps.next_failed_cursor = if members.len() as u64 == size {
                page.cursor + size
            } else {
                0
            };
            deps.failed = Some(members);
        }

        Ok(deps)
    }
}

fn pairs(flat: Vec<String>) -> HashMap<String, String> {
    let mut map = HashMap::new();
    let mut iter = flat.into_iter();
    while let (Some(k), Some(v)) = (iter.next(), iter.next()) {
        map.insert(k, v);
    }
    map
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn serializes_non_finite_numbers_as_null() {
        for value in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY] {
            let serialized = serialize_progress_for_script(&JobProgress::Number(value)).unwrap();
            assert_eq!(serialized, "null");
        }
    }

    #[test]
    fn serializes_regular_values_as_json() {
        let serialized = serialize_progress_for_script(&JobProgress::Number(42.0)).unwrap();
        assert_eq!(serialized, "42.0");
    }

    #[test]
    fn retry_fields_carry_the_failure_reason() {
        assert!(retry_fields(None).is_empty());
        let failure = FailureInfo {
            reason: "boom".to_string(),
            stacktrace: vec!["at x".to_string()],
        };
        let fields = retry_fields(Some(&failure));
        assert_eq!(fields[0], ("failedReason", "boom".to_string()));
        assert_eq!(fields[1].0, "stacktrace");
    }
}
