//! Job Scheduler — repeatable/cron-based job scheduling.
//!
//! Provides the ability to schedule jobs that repeat on a cron pattern or at
//! fixed intervals. Schedulers are persisted by the backend and survive
//! restarts. The cron arithmetic stays client-side; storing the schedulers and
//! their next job is the job of [`Backend`](crate::Backend).

use crate::error::Error;
use chrono::{TimeZone, Utc};
use serde::{Deserialize, Serialize};

/// Options for configuring a job scheduler's repeat behavior.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RepeatOptions {
    /// Cron pattern (e.g., `"*/5 * * * * *"` for every 5 seconds).
    /// Mutually exclusive with `every`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub pattern: Option<String>,

    /// Repeat every N milliseconds. Mutually exclusive with `pattern`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub every: Option<u64>,

    /// Maximum number of iterations before stopping.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub limit: Option<u64>,

    /// Whether to run the first iteration immediately (cron only).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub immediately: Option<bool>,

    /// Offset in milliseconds to adjust next iteration time.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub offset: Option<u64>,

    /// Start date (Unix timestamp in ms). First execution won't happen before this.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub start_date: Option<u64>,

    /// End date (Unix timestamp in ms). No executions after this.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub end_date: Option<u64>,

    /// IANA timezone string (e.g., `"America/New_York"`).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tz: Option<String>,

    /// Current iteration count (internal).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub count: Option<u64>,
}

/// JSON representation of a job scheduler (returned by get methods).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct JobSchedulerJson {
    /// The scheduler ID.
    pub key: String,
    /// The job name.
    pub name: String,
    /// Current iteration count.
    #[serde(default)]
    pub iteration_count: u64,
    /// Maximum iterations limit.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub limit: Option<u64>,
    /// Start date (Unix ms).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub start_date: Option<u64>,
    /// End date (Unix ms).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub end_date: Option<u64>,
    /// Timezone.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tz: Option<String>,
    /// Cron pattern.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub pattern: Option<String>,
    /// Repeat every (ms).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub every: Option<u64>,
    /// Next execution time (Unix ms).
    #[serde(default)]
    pub next: Option<u64>,
    /// Offset in ms.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub offset: Option<u64>,
    /// Template data.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<serde_json::Value>,
    /// Template options.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub opts: Option<serde_json::Value>,
}

/// Compute the next execution time for a cron pattern.
///
/// Returns the next millisecond timestamp after `now_ms`.
pub fn next_cron_millis(
    pattern: &str,
    now_ms: u64,
    tz: Option<&str>,
    start_date: Option<u64>,
) -> Result<Option<u64>, Error> {
    use croner::parser::{CronParser, Seconds};

    let cron = CronParser::builder()
        .seconds(Seconds::Optional)
        .build()
        .parse(pattern)
        .map_err(|e| Error::InvalidConfig(format!("invalid cron pattern '{}': {}", pattern, e)))?;

    // Determine the reference time
    let reference_ms = match start_date {
        Some(sd) if sd > now_ms => sd,
        _ => now_ms,
    };

    let next = if let Some(tz_str) = tz {
        let tz: chrono_tz::Tz = tz_str
            .parse()
            .map_err(|_| Error::InvalidConfig(format!("invalid timezone: {}", tz_str)))?;
        let dt = tz
            .timestamp_millis_opt(reference_ms as i64)
            .single()
            .ok_or_else(|| {
                Error::InvalidConfig("ambiguous or invalid timestamp for timezone".to_string())
            })?;
        cron.find_next_occurrence(&dt, false)
            .map_err(|e| Error::InvalidConfig(format!("cron iteration error: {}", e)))?
            .timestamp_millis() as u64
    } else {
        let dt = Utc
            .timestamp_millis_opt(reference_ms as i64)
            .single()
            .ok_or_else(|| Error::InvalidConfig("invalid timestamp".to_string()))?;
        cron.find_next_occurrence(&dt, false)
            .map_err(|e| Error::InvalidConfig(format!("cron iteration error: {}", e)))?
            .timestamp_millis() as u64
    };

    Ok(Some(next))
}
