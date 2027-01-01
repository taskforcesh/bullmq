//! The SQL shared by every BullMQ port, embedded at build time.
//!
//! `src/postgres/migrations/*.sql` and `src/postgres/commands/*.sql` are
//! copies of the files in the `src/postgres` directory of the BullMQ
//! repository (the single source of truth of every runtime). Each command is
//! one parameterized statement with no schema reference: the search path of
//! the connection selects the schema.

macro_rules! commands {
    ($($konst:ident => $file:literal),* $(,)?) => {
        $(
            pub(crate) const $konst: &str =
                include_str!(concat!("commands/", $file, ".sql"));
        )*

        /// Every embedded command, by file name without extension.
        #[cfg(test)]
        pub(crate) const ALL: &[(&str, &str)] = &[$(($file, $konst)),*];
    };
}

// Not every embedded command is used by the queue backend (the relay ones
// belong to the pub/sub relay of other ports); they are kept so the embedded
// set mirrors the shared one.
#[allow(dead_code)]
pub(crate) mod cmd {
    commands! {
        ADD_FLOW => "add_flow",
        ADD_JOB => "add_job",
        ADD_JOB_SCHEDULER => "add_job_scheduler",
        ADD_JOBS_BULK => "add_jobs_bulk",
        ADD_LOG => "add_log",
        CHANGE_DELAY => "change_delay",
        CHANGE_PRIORITY => "change_priority",
        CLEAN => "clean",
        CLEAR_LOGS => "clear_logs",
        COLLECT_METRICS => "collect_metrics",
        DELETE_DEDUPLICATION_KEY => "delete_deduplication_key",
        DRAIN => "drain",
        EXTEND_LOCK => "extend_lock",
        EXTEND_LOCKS => "extend_locks",
        GET_CLIENT_LIST => "get_client_list",
        GET_COUNTS => "get_counts",
        GET_COUNTS_PER_PRIORITY => "get_counts_per_priority",
        GET_DEDUPLICATION_JOB_ID => "get_deduplication_job_id",
        GET_DELAYED_COUNT => "get_delayed_count",
        GET_DEPENDENCIES => "get_dependencies",
        GET_DEPENDENCIES_PAGE => "get_dependencies_page",
        GET_DEPENDENCY_COUNTS => "get_dependency_counts",
        GET_IGNORED_CHILDREN_FAILURES => "get_ignored_children_failures",
        GET_JOB_DATA => "get_job_data",
        GET_JOB_LOGS_ASC => "get_job_logs_asc",
        GET_JOB_LOGS_COUNT => "get_job_logs_count",
        GET_JOB_LOGS_DESC => "get_job_logs_desc",
        GET_JOB_SCHEDULER => "get_job_scheduler",
        GET_JOB_SCHEDULERS_COUNT => "get_job_schedulers_count",
        GET_JOB_SCHEDULERS_RANGE => "get_job_schedulers_range",
        GET_METRICS => "get_metrics",
        GET_PROCESSED_CHILDREN_VALUES => "get_processed_children_values",
        GET_QUEUE_META => "get_queue_meta",
        GET_QUEUE_META_FIELD => "get_queue_meta_field",
        GET_QUEUE_META_FIELDS => "get_queue_meta_fields",
        GET_RANGE => "get_range",
        GET_RATE_LIMIT_TTL => "get_rate_limit_ttl",
        GET_STATE => "get_state",
        HAS_QUEUE_META_FIELD => "has_queue_meta_field",
        HAS_WAITING_JOB => "has_waiting_job",
        IS_FINISHED => "is_finished",
        IS_JOB_IN_STATE => "is_job_in_state",
        IS_JOB_IN_WAIT => "is_job_in_wait",
        IS_JOB_PRIORITIZED => "is_job_prioritized",
        IS_JOB_SCHEDULER => "is_job_scheduler",
        IS_MAXED => "is_maxed",
        LISTEN_EVENTS => "listen_events",
        LISTEN_JOBS => "listen_jobs",
        LISTEN_RELAY => "listen_relay",
        MOVE_ACTIVE_TO_WAIT => "move_active_to_wait",
        MOVE_STALLED_JOBS_TO_WAIT => "move_stalled_jobs_to_wait",
        MOVE_TO_ACTIVE => "move_to_active",
        MOVE_TO_COMPLETED => "move_to_completed",
        MOVE_TO_COMPLETED_FETCH => "move_to_completed_fetch",
        MOVE_TO_DELAYED => "move_to_delayed",
        MOVE_TO_FAILED => "move_to_failed",
        MOVE_TO_FAILED_FETCH => "move_to_failed_fetch",
        MOVE_TO_WAITING_CHILDREN => "move_to_waiting_children",
        NEXT_DELAY => "next_delay",
        NEXT_SIGNAL => "next_signal",
        OBLITERATE => "obliterate",
        PAGINATE_DEPENDENCIES => "paginate_dependencies",
        PAUSE => "pause",
        PROMOTE => "promote",
        PROMOTE_JOBS => "promote_jobs",
        PUBLISH_EVENT => "publish_event",
        READ_EVENTS => "read_events",
        READ_EVENTS_MAX => "read_events_max",
        RELAY_DELETE_RETAINED => "relay_delete_retained",
        RELAY_GET_COUNTS => "relay_get_counts",
        RELAY_GET_NAMESPACES => "relay_get_namespaces",
        RELAY_GET_NODE_CONNECTIONS => "relay_get_node_connections",
        RELAY_GET_NODES => "relay_get_nodes",
        RELAY_GET_PATTERNS => "relay_get_patterns",
        RELAY_GET_RETAINED => "relay_get_retained",
        RELAY_GET_SUBSCRIPTIONS => "relay_get_subscriptions",
        RELAY_HEARTBEAT => "relay_heartbeat",
        RELAY_PUBLISH => "relay_publish",
        RELAY_READ_INBOX => "relay_read_inbox",
        RELAY_REGISTER_NODE => "relay_register_node",
        RELAY_REMOVE_ENDPOINT => "relay_remove_endpoint",
        RELAY_SUBSCRIBE => "relay_subscribe",
        RELAY_SWEEP => "relay_sweep",
        RELAY_TRIM_INBOX => "relay_trim_inbox",
        RELAY_UNREGISTER_NODE => "relay_unregister_node",
        REMOVE => "remove",
        REMOVE_CHILD_DEPENDENCY => "remove_child_dependency",
        REMOVE_DEDUPLICATION_KEY => "remove_deduplication_key",
        REMOVE_JOB_SCHEDULER => "remove_job_scheduler",
        REMOVE_QUEUE_META_FIELDS => "remove_queue_meta_fields",
        REMOVE_RATE_LIMIT => "remove_rate_limit",
        REMOVE_UNPROCESSED_CHILDREN => "remove_unprocessed_children",
        REPROCESS_JOB => "reprocess_job",
        RETRY_JOB => "retry_job",
        RETRY_JOBS => "retry_jobs",
        SET_QUEUE_META => "set_queue_meta",
        SET_RATE_LIMIT => "set_rate_limit",
        TRIM_LOGS => "trim_logs",
        UPDATE_DATA => "update_data",
        UPDATE_JOB_SCHEDULER => "update_job_scheduler",
        UPDATE_PROGRESS => "update_progress",
    }
}

/// One bundled schema migration.
#[derive(Debug, Clone, Copy)]
pub(crate) struct Migration {
    /// Numeric version, the file name prefix.
    pub version: i32,
    /// File name without its extension, as every runtime records it in the
    /// ledger.
    pub name: &'static str,
    /// The migration SQL.
    pub sql: &'static str,
}

macro_rules! migrations {
    ($(($version:literal, $name:literal)),* $(,)?) => {
        /// The bundled migrations, ordered by version.
        pub(crate) const MIGRATIONS: &[Migration] = &[$(
            Migration {
                version: $version,
                name: $name,
                sql: include_str!(concat!("migrations/", $name, ".sql")),
            }
        ),*];
    };
}

migrations! {
    (1, "0001_schema"),
    (2, "0002_functions"),
    (3, "0003_dedup_stale_key"),
    (4, "0004_relay"),
    (5, "0005_flow_parent_release"),
    (6, "0006_dedup_reschedule"),
    (7, "0007_obliterate_dedup_lock_order"),
    (8, "0008_bulk_dedup_lock_order"),
    (9, "0009_obliterate_bounded_dedup_locks"),
    (10, "0010_obliterate_finalization_lock"),
    (11, "0011_obliterate_producer_lock"),
    (12, "0012_move_active_to_wait_lock_check"),
    (13, "0013_get_range_ascending"),
    (14, "0014_scheduler_lock"),
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeSet;
    use std::path::Path;

    fn stems(dir: &str) -> BTreeSet<String> {
        let path = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("src/postgres")
            .join(dir);
        std::fs::read_dir(path)
            .expect("embedded SQL directory")
            .filter_map(|entry| {
                let name = entry.ok()?.file_name().into_string().ok()?;
                name.strip_suffix(".sql").map(str::to_string)
            })
            .collect()
    }

    #[test]
    fn every_command_file_is_embedded() {
        let embedded: BTreeSet<String> = cmd::ALL.iter().map(|(n, _)| n.to_string()).collect();
        assert_eq!(embedded, stems("commands"));
        assert!(cmd::ALL.iter().all(|(_, sql)| !sql.trim().is_empty()));
    }

    #[test]
    fn every_migration_file_is_embedded_in_order() {
        let embedded: BTreeSet<String> = MIGRATIONS.iter().map(|m| m.name.to_string()).collect();
        assert_eq!(embedded, stems("migrations"));
        for (i, m) in MIGRATIONS.iter().enumerate() {
            assert_eq!(m.version as usize, i + 1);
            assert!(m.name.starts_with(&format!("{:04}_", m.version)));
        }
    }
}
