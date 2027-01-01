//! Worker discovery names.
//!
//! PostgreSQL keeps only printable ASCII in an `application_name`: from
//! version 16 it replaces every other byte with a `\xhh` escape, before that
//! with `?`. It then truncates the name to 63 bytes.

/// Whether PostgreSQL keeps byte `c` of an `application_name` as it is.
fn is_printable_ascii(c: u8) -> bool {
    (32..=126).contains(&c)
}

/// `name` as PostgreSQL 16+ stores it as an `application_name`, before
/// truncation.
fn escape_app_name(name: &str) -> String {
    let mut out = String::with_capacity(name.len());
    for &c in name.as_bytes() {
        if is_printable_ascii(c) {
            out.push(char::from(c));
        } else {
            out.push_str(&format!("\\x{c:02x}"));
        }
    }
    out
}

/// `name` as PostgreSQL 13-15 store it as an `application_name`, before
/// truncation.
fn legacy_app_name(name: &str) -> String {
    name.bytes()
        .map(|c| {
            if is_printable_ascii(c) {
                char::from(c)
            } else {
                '?'
            }
        })
        .collect()
}

fn lower_hex_digit(c: u8) -> Option<u8> {
    match c {
        b'0'..=b'9' => Some(c - b'0'),
        b'a'..=b'f' => Some(c - b'a' + 10),
        _ => None,
    }
}

/// Reverses [`escape_app_name`] for non-ASCII bytes, the UTF-8 of a name.
/// Other escapes, of control characters that would break the `CLIENT LIST`
/// format or cut short by the truncation, are kept as they are.
///
/// PostgreSQL keeps a literal `\xc3` in a name as it is, so it cannot be told
/// apart from the escape of byte 0xc3 and is decoded too. Names with such
/// sequences are vanishingly rare, while non-ASCII worker names are common.
fn unescape_app_name(s: &str) -> String {
    if !s.contains("\\x") {
        return s.to_string();
    }
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'\\' && i + 3 < bytes.len() && bytes[i + 1] == b'x' {
            if let (Some(hi), Some(lo)) =
                (lower_hex_digit(bytes[i + 2]), lower_hex_digit(bytes[i + 3]))
            {
                let c = hi << 4 | lo;
                if c >= 0x80 {
                    out.push(c);
                    i += 4;
                    continue;
                }
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Maps the `application_name` of a connection of the queue `queue`
/// (`{queue}`, `{queue}:w:{name}`, `{queue}:qe`, named by a Rust, Go or Node.js
/// client) back to the name its client set, undoing PostgreSQL's escaping, so
/// worker discovery matches it against `client_name`. A name PostgreSQL 13-15
/// stored with `?` gets the queue name back, but the rest keeps its `?`. Other
/// names are returned as they are.
pub(crate) fn client_name_as_set(queue: &str, server_major: i32, app_name: &str) -> String {
    if server_major >= 16 {
        if let Some(rest) = app_name.strip_prefix(&escape_app_name(queue)) {
            return format!("{queue}{}", unescape_app_name(rest));
        }
    } else if let Some(rest) = app_name.strip_prefix(&legacy_app_name(queue)) {
        return format!("{queue}{rest}");
    }
    app_name.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ascii_names_are_unchanged() {
        assert_eq!(client_name_as_set("q", 17, "q:w:worker-1"), "q:w:worker-1");
        assert_eq!(client_name_as_set("q", 14, "q:qe"), "q:qe");
        assert_eq!(client_name_as_set("q", 17, "other"), "other");
    }

    #[test]
    fn escaped_names_are_restored() {
        // "é" is 0xc3 0xa9 in UTF-8.
        assert_eq!(client_name_as_set("q", 17, "q:w:caf\\xc3\\xa9"), "q:w:café");
        assert_eq!(client_name_as_set("é", 17, "\\xc3\\xa9:qe"), "é:qe");
        assert_eq!(client_name_as_set("é", 14, "??:qe"), "é:qe");
        // Control characters stay escaped.
        assert_eq!(client_name_as_set("q", 17, "q:\\x01"), "q:\\x01");
    }
}
