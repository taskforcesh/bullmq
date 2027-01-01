//! Helpers that decode Redis replies.

use std::collections::HashMap;

pub(crate) fn value_to_string(value: &redis::Value) -> Option<String> {
    match value {
        redis::Value::BulkString(b) => Some(String::from_utf8_lossy(b).to_string()),
        redis::Value::SimpleString(s) => Some(s.clone()),
        redis::Value::Int(n) => Some(n.to_string()),
        _ => None,
    }
}

/// A non-negative integer, `0` for anything that is not a positive number.
pub(crate) fn value_as_u64(value: &redis::Value) -> u64 {
    match value {
        redis::Value::Int(n) => (*n).max(0) as u64,
        redis::Value::BulkString(b) => String::from_utf8_lossy(b).parse().unwrap_or(0),
        redis::Value::SimpleString(s) => s.parse().unwrap_or(0),
        _ => 0,
    }
}

/// The element at `index` of an array reply as a non-negative integer.
pub(crate) fn element_as_u64(arr: &[redis::Value], index: usize) -> u64 {
    arr.get(index).map(value_as_u64).unwrap_or(0)
}

/// Every string of an array reply, skipping anything else.
pub(crate) fn value_to_strings(value: &redis::Value) -> Vec<String> {
    match value {
        redis::Value::Array(items) => items.iter().filter_map(value_to_string).collect(),
        _ => Vec::new(),
    }
}

/// Parse a flat `[key, value, key, value, ...]` reply into a map.
pub(crate) fn flat_to_map(value: &redis::Value) -> HashMap<String, String> {
    let mut map = HashMap::new();
    if let redis::Value::Array(arr) = value {
        let mut iter = arr.iter();
        while let (Some(key), Some(val)) = (iter.next(), iter.next()) {
            let Some(key) = value_to_string(key) else {
                continue;
            };
            map.insert(key, value_to_string(val).unwrap_or_default());
        }
    }
    map
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bulk(s: &str) -> redis::Value {
        redis::Value::BulkString(s.as_bytes().to_vec())
    }

    #[test]
    fn flat_arrays_become_maps() {
        let map = flat_to_map(&redis::Value::Array(vec![
            bulk("a"),
            bulk("1"),
            bulk("b"),
            redis::Value::Int(2),
        ]));
        assert_eq!(map.get("a").map(String::as_str), Some("1"));
        assert_eq!(map.get("b").map(String::as_str), Some("2"));
    }
}
