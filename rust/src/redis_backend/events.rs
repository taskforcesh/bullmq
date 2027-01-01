//! Event stream operations of the Redis backend.

use std::collections::HashMap;

use super::parse::value_to_string;
use super::RedisBackend;
use crate::backend::StreamEvent;
use crate::error::Error;

impl RedisBackend {
    pub(super) async fn last_event_id_impl(&self) -> Result<String, Error> {
        let mut conn = self.live_connection()?;
        let reply: redis::Value = redis::cmd("XREVRANGE")
            .arg(self.keys.events())
            .arg("+")
            .arg("-")
            .arg("COUNT")
            .arg(1)
            .query_async(&mut conn)
            .await?;

        // [[id, [field, value, ...]]]
        let id = match &reply {
            redis::Value::Array(entries) => match entries.first() {
                Some(redis::Value::Array(entry)) => entry.first().and_then(value_to_string),
                _ => None,
            },
            _ => None,
        };
        Ok(id.unwrap_or_else(|| "0-0".to_string()))
    }

    pub(super) async fn read_events_impl(
        &self,
        last_id: &str,
        block: u64,
    ) -> Result<Vec<StreamEvent>, Error> {
        let blocking = self.blocking().await?;
        let entries = self
            .until_closed(blocking.managed_xread(&self.keys.events(), last_id, block))
            .await?;
        Ok(entries
            .into_iter()
            .map(|(id, fields)| StreamEvent { id, fields })
            .collect())
    }

    pub(super) async fn trim_events_impl(&self, max_length: u64) -> Result<u64, Error> {
        let mut conn = self.live_connection()?;
        Ok(redis::cmd("XTRIM")
            .arg(self.keys.events())
            .arg("MAXLEN")
            .arg("~")
            .arg(max_length)
            .query_async(&mut conn)
            .await?)
    }

    pub(super) async fn publish_event_impl(
        &self,
        event: &str,
        fields: &HashMap<String, String>,
        max_events: u64,
    ) -> Result<String, Error> {
        let mut names: Vec<&String> = fields.keys().collect();
        names.sort();

        let mut cmd = redis::cmd("XADD");
        cmd.arg(self.keys.events())
            .arg("MAXLEN")
            .arg("~")
            .arg(max_events)
            .arg("*")
            .arg("event")
            .arg(event);
        for name in names {
            cmd.arg(name).arg(&fields[name]);
        }

        let mut conn = self.live_connection()?;
        Ok(cmd.query_async(&mut conn).await?)
    }
}
