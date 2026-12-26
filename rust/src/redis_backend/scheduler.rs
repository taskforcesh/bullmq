//! Job scheduler operations of the Redis backend.

use std::collections::HashMap;

use super::pack;
use super::parse::{flat_to_map, value_as_u64, value_to_string};
use super::{now_ms, RedisBackend};
use crate::backend::{JobSchedulerNext, NewJobScheduler};
use crate::error::Error;
use crate::job_scheduler::JobSchedulerJson;
use crate::options::JobOptions;

/// Build a scheduler from its `repeat:{id}` hash and the due time of its next
/// job.
pub(super) fn parse_scheduler_hash(
    id: &str,
    fields: &HashMap<String, String>,
    next_millis: Option<u64>,
) -> JobSchedulerJson {
    JobSchedulerJson {
        key: id.to_string(),
        name: fields.get("name").cloned().unwrap_or_default(),
        iteration_count: fields.get("ic").and_then(|v| v.parse().ok()).unwrap_or(0),
        limit: fields.get("limit").and_then(|v| v.parse().ok()),
        start_date: fields.get("startDate").and_then(|v| v.parse().ok()),
        end_date: fields.get("endDate").and_then(|v| v.parse().ok()),
        tz: fields.get("tz").cloned(),
        pattern: fields.get("pattern").cloned(),
        every: fields.get("every").and_then(|v| v.parse().ok()),
        next: next_millis,
        offset: fields.get("offset").and_then(|v| v.parse().ok()),
        data: fields
            .get("data")
            .and_then(|d| serde_json::from_str(d).ok()),
        opts: fields
            .get("opts")
            .and_then(|o| serde_json::from_str(o).ok()),
    }
}

fn template_json(data: Option<&serde_json::Value>) -> String {
    data.map(|d| serde_json::to_string(d).unwrap_or_else(|_| "{}".to_string()))
        .unwrap_or_else(|| "{}".to_string())
}

impl RedisBackend {
    pub(super) async fn add_job_scheduler_impl(
        &self,
        s: &NewJobScheduler,
    ) -> Result<(String, u64), Error> {
        let k = &self.keys;
        let now = now_ms();

        let scheduler_opts = pack::pack_scheduler_opts(s);
        let template_data = template_json(s.template_data.as_ref());
        let template_opts = pack::pack_template_opts(&s.template_opts.clone().unwrap_or_default());
        let delayed_job_opts = pack::pack_delayed_job_opts(&s.job_opts, now);

        let keys = vec![
            k.repeat(),      // KEYS[1]
            k.delayed(),     // KEYS[2]
            k.wait(),        // KEYS[3]
            k.paused(),      // KEYS[4]
            k.meta(),        // KEYS[5]
            k.prioritized(), // KEYS[6]
            k.marker(),      // KEYS[7]
            k.id(),          // KEYS[8]
            k.events(),      // KEYS[9]
            k.pc(),          // KEYS[10]
            k.active(),      // KEYS[11]
        ];

        let next_millis = s.next_millis.to_string();
        let timestamp = now.to_string();
        let prefix = k.key_prefix();
        let producer_key = s
            .producer_id
            .as_deref()
            .map(|id| self.job_key(id))
            .unwrap_or_default();

        let args: Vec<&[u8]> = vec![
            next_millis.as_bytes(),   // ARGV[1]
            &scheduler_opts,          // ARGV[2]
            s.id.as_bytes(),          // ARGV[3]
            template_data.as_bytes(), // ARGV[4]
            &template_opts,           // ARGV[5]
            &delayed_job_opts,        // ARGV[6]
            timestamp.as_bytes(),     // ARGV[7]
            prefix.as_bytes(),        // ARGV[8]
            producer_key.as_bytes(),  // ARGV[9]
        ];

        // The script returns [jobId, delay] on success.
        match self.run("addJobScheduler", &keys, &args).await? {
            redis::Value::Array(ref arr) if arr.len() >= 2 => {
                let job_id = value_to_string(&arr[0]).ok_or_else(|| {
                    Error::InvalidConfig(format!("unexpected addJobScheduler reply: {arr:?}"))
                })?;
                Ok((job_id, value_as_u64(&arr[1])))
            }
            redis::Value::Int(code) if code < 0 => Err(Error::from_script_code(code)),
            other => Err(Error::InvalidConfig(format!(
                "unexpected addJobScheduler reply: {other:?}"
            ))),
        }
    }

    pub(super) async fn update_job_scheduler_impl(
        &self,
        scheduler_id: &str,
        next_millis: u64,
        template_data: Option<&serde_json::Value>,
        job_opts: &JobOptions,
        producer_id: &str,
    ) -> Result<Option<String>, Error> {
        let k = &self.keys;
        let keys = vec![
            k.repeat(),
            k.delayed(),
            k.wait(),
            k.paused(),
            k.meta(),
            k.prioritized(),
            k.marker(),
            k.id(),
            k.events(),
            k.pc(),
            self.job_key(producer_id),
            k.active(),
        ];

        let next_millis = next_millis.to_string();
        let template = template_json(template_data);
        let packed = pack::pack_update_scheduler_opts(job_opts);
        let now = now_ms().to_string();
        let prefix = k.key_prefix();
        let args: Vec<&[u8]> = vec![
            next_millis.as_bytes(),  // ARGV[1] nextMillis
            scheduler_id.as_bytes(), // ARGV[2] jobSchedulerId
            template.as_bytes(),     // ARGV[3] template data (JSON)
            &packed,                 // ARGV[4] msgpacked opts
            now.as_bytes(),          // ARGV[5] timestamp
            prefix.as_bytes(),       // ARGV[6] prefix key
            producer_id.as_bytes(),  // ARGV[7] producerId
        ];

        // The script returns the next job ID on success, or nil if the scheduler
        // was removed or does not exist: both are valid outcomes.
        let result = self.run("updateJobScheduler", &keys, &args).await?;
        Ok(match result {
            redis::Value::BulkString(_) | redis::Value::SimpleString(_) => value_to_string(&result),
            _ => None,
        })
    }

    pub(super) async fn remove_job_scheduler_impl(
        &self,
        scheduler_id: &str,
    ) -> Result<bool, Error> {
        let keys = vec![self.keys.repeat(), self.keys.delayed(), self.keys.events()];
        let prefix = self.keys.key_prefix();
        let result = self
            .run(
                "removeJobScheduler",
                &keys,
                &[scheduler_id.as_bytes(), prefix.as_bytes()],
            )
            .await?;
        // 0 = success (removed), 1 = not found
        Ok(matches!(result, redis::Value::Int(0)))
    }

    pub(super) async fn get_job_scheduler_impl(
        &self,
        scheduler_id: &str,
    ) -> Result<Option<JobSchedulerJson>, Error> {
        let keys = vec![self.keys.repeat()];
        let result = self
            .run("getJobScheduler", &keys, &[scheduler_id.as_bytes()])
            .await?;

        // [hash_fields_array, score_string]
        match result {
            redis::Value::Array(ref arr) if arr.len() >= 2 => {
                let fields = flat_to_map(&arr[0]);
                if fields.is_empty() {
                    return Ok(None);
                }
                let next_millis = match &arr[1] {
                    redis::Value::BulkString(bytes) => {
                        String::from_utf8_lossy(bytes).parse::<u64>().ok()
                    }
                    redis::Value::SimpleString(s) => s.parse::<u64>().ok(),
                    redis::Value::Int(n) => Some(*n as u64),
                    _ => None,
                };
                Ok(Some(parse_scheduler_hash(
                    scheduler_id,
                    &fields,
                    next_millis,
                )))
            }
            _ => Ok(None),
        }
    }

    pub(super) async fn get_job_schedulers_range_impl(
        &self,
        start: i64,
        end: i64,
        asc: bool,
    ) -> Result<Vec<JobSchedulerNext>, Error> {
        let mut conn = self.live_connection()?;
        let results: Vec<(String, f64)> = redis::cmd(if asc { "ZRANGE" } else { "ZREVRANGE" })
            .arg(self.keys.repeat())
            .arg(start)
            .arg(end)
            .arg("WITHSCORES")
            .query_async(&mut conn)
            .await?;
        Ok(results
            .into_iter()
            .map(|(id, score)| JobSchedulerNext {
                id,
                next: score as u64,
            })
            .collect())
    }

    pub(super) async fn get_job_schedulers_count_impl(&self) -> Result<u64, Error> {
        let mut conn = self.live_connection()?;
        Ok(redis::cmd("ZCARD")
            .arg(self.keys.repeat())
            .query_async(&mut conn)
            .await?)
    }

    /// Only job schedulers store an iteration count, unlike legacy repeatable
    /// jobs.
    pub(super) async fn is_job_scheduler_impl(&self, id: &str) -> Result<bool, Error> {
        let mut conn = self.live_connection()?;
        Ok(redis::cmd("HEXISTS")
            .arg(format!("{}:{}", self.keys.repeat(), id))
            .arg("ic")
            .query_async(&mut conn)
            .await?)
    }
}
