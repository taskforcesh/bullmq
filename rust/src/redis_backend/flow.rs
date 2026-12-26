//! Flow insertion of the Redis backend.

use std::collections::{HashMap, HashSet};

use super::pack::{self, AddArgs, ParentArgs};
use super::queue::{add_job_keys, add_script_name};
use super::{now_ms, RedisBackend};
use crate::backend::FlowEntry;
use crate::error::{error_code, Error};
use crate::keys::{resolve_parent_queue_key, validate_prefix, validate_queue_name, QueueKeys};
use crate::options::ParentOptions;
use crate::scripts::LuaScript;

/// A flow entry resolved to the keys and parent the scripts need.
struct PreparedEntry {
    keys: QueueKeys,
    parent: Option<ParentArgs>,
    /// The entry has no parent inside the flow: it is the root of a tree.
    is_root: bool,
}

/// The names of the scripts a flow insert runs.
fn pipeline_script_names(entries: &[FlowEntry], has_release: bool) -> Vec<&'static str> {
    let mut names: Vec<&'static str> = entries
        .iter()
        .map(|entry| {
            if entry.waiting_children {
                "addParentJob"
            } else {
                add_script_name(&entry.job.opts)
            }
        })
        .collect();
    if has_release {
        names.push("releaseParentIfNoPendingDependencies");
    }
    names
}

fn evalsha(script: &LuaScript, keys: &[String], args: &[&[u8]]) -> redis::Cmd {
    let mut cmd = redis::cmd("EVALSHA");
    cmd.arg(script.sha.as_str()).arg(script.num_keys);
    for key in keys {
        cmd.arg(key.as_str());
    }
    for arg in args {
        cmd.arg(*arg);
    }
    cmd
}

fn extract_job_id(value: &redis::Value) -> Option<String> {
    match value {
        redis::Value::BulkString(bytes) => Some(String::from_utf8_lossy(bytes).to_string()),
        redis::Value::SimpleString(s) => Some(s.clone()),
        redis::Value::Int(n) if *n >= 0 => Some(n.to_string()),
        _ => None,
    }
}

/// Validate the reply of one flow entry and return the id it was stored under.
///
/// Only the root of a tree (`is_root`) is validated strictly: a negative code
/// there is a genuine failure (e.g. a missing external parent key). For
/// non-root entries, a `-5` ("missing parent key") is benign — it occurs when an
/// internal parent was deduplicated and its new key was never created, so those
/// children are intentionally not added. Any other negative code on a child
/// still surfaces as an error.
fn check_entry_result(
    value: &redis::Value,
    entry: &FlowEntry,
    prepared: &PreparedEntry,
) -> Result<String, Error> {
    if let redis::Value::Int(code) = value {
        if *code < 0 {
            if prepared.is_root {
                if *code == error_code::PARENT_JOB_NOT_EXIST {
                    return Err(Error::Script {
                        code: *code,
                        message: format!(
                            "Missing key for parent job {}. addJob",
                            prepared
                                .parent
                                .as_ref()
                                .map(|p| p.key.as_str())
                                .unwrap_or_default()
                        ),
                    });
                }
                return Err(Error::from_script_code(*code));
            }
            if *code != error_code::PARENT_JOB_NOT_EXIST {
                return Err(Error::from_script_code(*code));
            }
        }
    }
    Ok(extract_job_id(value).unwrap_or_else(|| entry.job_id.clone()))
}

/// Whether the entry at `index` has its parent, `parent_key`, among the entries
/// listed before it, so it can be a descendant of that parent in the flow.
fn parent_listed_earlier(
    flow_index: &HashMap<String, usize>,
    parent_key: &str,
    index: usize,
) -> bool {
    flow_index
        .get(parent_key)
        .is_some_and(|&position| position < index)
}

impl RedisBackend {
    /// The parent of a flow entry stored under `entry_prefix`.
    ///
    /// The parent queue is either bare (qualified with `entry_prefix`) or a
    /// qualified `{prefix}:{queue}` name, which flows use to reach a parent in
    /// another key prefix.
    pub(super) fn flow_parent_args(
        &self,
        entry_prefix: &str,
        parent: &ParentOptions,
    ) -> Result<ParentArgs, Error> {
        let queue_key = match parent.queue.split_once(':') {
            Some((prefix, queue)) => {
                validate_prefix(prefix)?;
                validate_queue_name(queue)?;
                parent.queue.clone()
            }
            None => {
                validate_queue_name(&parent.queue)?;
                format!("{entry_prefix}:{}", parent.queue)
            }
        };
        Ok(ParentArgs::new(queue_key, &parent.id))
    }

    fn prepare_flow(&self, entries: &[FlowEntry]) -> Result<Vec<PreparedEntry>, Error> {
        let keys: Vec<QueueKeys> = entries
            .iter()
            .map(|entry| self.resolve_queue(&entry.queue_name))
            .collect::<Result<_, _>>()?;
        // Where each job first appears in the flow. An entry whose parent is
        // listed after it is not a descendant of that parent: its parent has
        // to exist already, so it is validated like the root of a tree.
        let mut flow_index: HashMap<String, usize> = HashMap::with_capacity(entries.len());
        for (index, (entry, keys)) in entries.iter().zip(&keys).enumerate() {
            flow_index
                .entry(keys.job_key(&entry.job_id))
                .or_insert(index);
        }

        entries
            .iter()
            .zip(keys)
            .enumerate()
            .map(|(index, (entry, keys))| {
                let (parent, is_root) = match entry.job.opts.parent.as_ref() {
                    None => (None, true),
                    Some(parent) => {
                        let internal = self.flow_parent_args(keys.prefix(), parent)?;
                        // Only a child of the flow's own tree can be a descendant:
                        // a root naming an earlier entry as its parent has an
                        // existing parent, which is validated strictly.
                        if entry.parent_in_flow
                            && parent_listed_earlier(&flow_index, &internal.key, index)
                        {
                            (Some(internal), false)
                        } else {
                            // An external parent is resolved as the queue does.
                            let queue_key = resolve_parent_queue_key(keys.prefix(), &parent.queue)?;
                            (Some(ParentArgs::new(queue_key, &parent.id)), true)
                        }
                    }
                };
                Ok(PreparedEntry {
                    keys,
                    parent,
                    is_root,
                })
            })
            .collect()
    }

    pub(super) async fn add_flow_impl(&self, entries: &[FlowEntry]) -> Result<Vec<String>, Error> {
        if entries.is_empty() {
            return Ok(Vec::new());
        }
        let prepared = self.prepare_flow(entries)?;

        // Parents touched by the whole insert, deduplicated by key. A parent is
        // only validated for release once every entry has been queued: if two
        // trees reuse the same parent id, releasing it right after the first tree
        // (which may reference only an already-completed child) would let it run
        // before the second tree attaches its own, still-pending child — the
        // duplicate-parent insert path does not restore `waiting-children`, so the
        // parent would be stuck runnable with a pending dependency forever.
        let mut release_keys: HashSet<&str> = HashSet::new();
        let mut releases: Vec<&ParentArgs> = Vec::new();
        for parent in prepared.iter().filter_map(|p| p.parent.as_ref()) {
            if release_keys.insert(parent.key.as_str()) {
                releases.push(parent);
            }
        }

        let mut conn = self.live_connection()?;
        self.conn
            .scripts()
            .ensure_loaded(
                &mut conn,
                &pipeline_script_names(entries, !releases.is_empty()),
            )
            .await?;

        let mut pipe = redis::pipe();
        pipe.atomic();

        for (entry, prepared) in entries.iter().zip(&prepared) {
            let keys = &prepared.keys;
            let opts = &entry.job.opts;
            let argv1 = pack::pack_add_args(&AddArgs {
                key_prefix: &keys.key_prefix(),
                base_key: &keys.base(),
                job_id: &entry.job_id,
                name: &entry.job.name,
                timestamp: opts.timestamp.unwrap_or_else(now_ms),
                parent: prepared.parent.as_ref(),
                opts,
                defer_parent_release: true,
            });
            let argv2 = serde_json::to_string(&entry.job.data).unwrap_or_else(|_| "{}".to_string());
            let argv3 = pack::pack_job_opts(opts);
            let args: Vec<&[u8]> = vec![&argv1, argv2.as_bytes(), &argv3];

            let (script_name, script_keys) = if entry.waiting_children {
                (
                    "addParentJob",
                    vec![
                        keys.meta(),
                        keys.id(),
                        keys.delayed(),
                        keys.waiting_children(),
                        keys.completed(),
                        keys.events(),
                    ],
                )
            } else {
                let name = add_script_name(opts);
                (name, add_job_keys(keys, name))
            };
            let script = self.script(script_name)?;
            pipe.add_command(evalsha(script, &script_keys, &args));
        }

        let release_script = self.script("releaseParentIfNoPendingDependencies");
        for parent in &releases {
            let script = release_script.as_ref().map_err(|_| {
                Error::InvalidConfig(
                    "releaseParentIfNoPendingDependencies script not found".to_string(),
                )
            })?;
            let now = now_ms().to_string();
            let keys = vec![parent.key.clone(), parent.deps_key.clone()];
            let args: Vec<&[u8]> = vec![
                parent.queue_key.as_bytes(),
                parent.id.as_bytes(),
                now.as_bytes(),
            ];
            pipe.add_command(evalsha(script, &keys, &args));
        }

        // Execute the atomic pipeline.
        let results: Vec<redis::Value> = pipe.query_async(&mut conn).await?;

        // Commands were queued entry by entry; the trailing release replies are
        // not inspected.
        let mut ids = Vec::with_capacity(entries.len());
        for ((entry, prepared), result) in entries.iter().zip(&prepared).zip(&results) {
            ids.push(check_entry_result(result, entry, prepared)?);
        }
        Ok(ids)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::backend::NewJob;
    use crate::options::JobOptions;

    fn entry(job_id: &str, opts: JobOptions, waiting_children: bool) -> FlowEntry {
        FlowEntry {
            queue_name: "q".to_string(),
            job_id: job_id.to_string(),
            job: NewJob {
                name: "n".to_string(),
                data: serde_json::json!({}),
                opts,
            },
            waiting_children,
            parent_in_flow: false,
        }
    }

    fn prepared(is_root: bool, parent: Option<ParentArgs>) -> PreparedEntry {
        PreparedEntry {
            keys: QueueKeys::new("q", Some("bull")),
            parent,
            is_root,
        }
    }

    #[test]
    fn a_parent_listed_after_its_child_does_not_make_it_a_descendant() {
        let index: HashMap<String, usize> =
            [("bull:q:p".to_string(), 1), ("bull:q:c".to_string(), 0)]
                .into_iter()
                .collect();
        assert!(!parent_listed_earlier(&index, "bull:q:p", 0));
        assert!(parent_listed_earlier(&index, "bull:q:c", 1));
        assert!(!parent_listed_earlier(&index, "bull:q:other", 1));
        assert!(!parent_listed_earlier(&index, "bull:q:p", 1));
    }

    #[test]
    fn only_the_root_id_is_taken_from_a_positive_reply() {
        let e = entry("mine", JobOptions::default(), false);
        let id = check_entry_result(&redis::Value::Int(5), &e, &prepared(true, None)).unwrap();
        assert_eq!(id, "5");
    }

    #[test]
    fn root_negative_code_is_an_error() {
        let e = entry("mine", JobOptions::default(), false);
        let parent = ParentArgs::new("bull:q".to_string(), "p");
        let err = check_entry_result(&redis::Value::Int(-5), &e, &prepared(true, Some(parent)))
            .unwrap_err();
        match err {
            Error::Script { code, message } => {
                assert_eq!(code, -5);
                assert!(message.contains("Missing key for parent job bull:q:p"));
            }
            other => panic!("unexpected error: {other}"),
        }
        assert!(check_entry_result(&redis::Value::Int(-1), &e, &prepared(true, None)).is_err());
    }

    #[test]
    fn child_with_missing_parent_keeps_its_id() {
        let e = entry("mine", JobOptions::default(), false);
        let id = check_entry_result(&redis::Value::Int(-5), &e, &prepared(false, None)).unwrap();
        assert_eq!(id, "mine");
        assert!(check_entry_result(&redis::Value::Int(-3), &e, &prepared(false, None)).is_err());
    }

    #[test]
    fn deduplicated_child_reply_is_tolerated() {
        let e = entry("mine", JobOptions::default(), false);
        let reply = redis::Value::BulkString(b"existing".to_vec());
        let id = check_entry_result(&reply, &e, &prepared(false, None)).unwrap();
        assert_eq!(id, "existing");
    }

    #[test]
    fn script_names_include_the_final_parent_release_check() {
        let entries = vec![
            entry("p", JobOptions::default(), true),
            entry("c", JobOptions::default(), false),
        ];
        let names = pipeline_script_names(&entries, true);
        assert_eq!(
            names,
            vec![
                "addParentJob",
                "addStandardJob",
                "releaseParentIfNoPendingDependencies"
            ]
        );
        let delayed = JobOptions {
            delay: Some(10),
            ..Default::default()
        };
        let names = pipeline_script_names(&[entry("c", delayed, false)], false);
        assert_eq!(names, vec!["addDelayedJob"]);
    }
}
