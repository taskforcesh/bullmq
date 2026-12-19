use crate::error::{error_code, Error};
use sqlx::postgres::PgDatabaseError;

/// SQLSTATE the shared commands raise for queue semantics errors. The DETAIL
/// carries the same numeric code the Lua commands return (-1 missing job,
/// -2 missing lock, ...).
pub(crate) const BULLMQ_SQLSTATE: &str = "BM001";

/// The backend identifier reported in [`Error::Backend`].
pub(crate) const BACKEND: &str = "postgres";

/// The numeric code of a `BM001` error raised by the shared SQL.
pub(crate) fn bullmq_code(err: &sqlx::Error) -> Option<i64> {
    let db = err.as_database_error()?;
    if db.code().as_deref() != Some(BULLMQ_SQLSTATE) {
        return None;
    }
    let pg = db.try_downcast_ref::<PgDatabaseError>()?;
    pg.detail()?.trim().parse::<i64>().ok()
}

/// SQLSTATE of a database error, when it is one.
pub(crate) fn sqlstate(err: &sqlx::Error) -> Option<String> {
    err.as_database_error()
        .and_then(|db| db.code().map(|c| c.into_owned()))
}

/// SQLSTATE 42P01.
pub(crate) fn is_undefined_table(err: &sqlx::Error) -> bool {
    sqlstate(err).as_deref() == Some("42P01")
}

/// SQLSTATE 42703.
pub(crate) fn is_undefined_column(err: &sqlx::Error) -> bool {
    sqlstate(err).as_deref() == Some("42703")
}

/// SQLSTATE 3F000.
pub(crate) fn is_undefined_schema(err: &sqlx::Error) -> bool {
    sqlstate(err).as_deref() == Some("3F000")
}

/// SQLSTATE 23503 (foreign key violation).
pub(crate) fn is_foreign_key_violation(err: &sqlx::Error) -> bool {
    sqlstate(err).as_deref() == Some("23503")
}

/// Whether `err` is a connectivity or server availability problem, or a
/// transaction the server aborted to resolve a conflict, all of which are
/// worth retrying.
fn is_transient_sqlx(err: &sqlx::Error) -> bool {
    match err {
        sqlx::Error::Io(_)
        | sqlx::Error::Tls(_)
        | sqlx::Error::PoolTimedOut
        | sqlx::Error::WorkerCrashed => true,
        sqlx::Error::Database(db) => match db.code() {
            Some(code) => {
                code.starts_with("08")
                    || matches!(
                        code.as_ref(),
                        "40001" | "40P01" | "53300" | "57P01" | "57P02" | "57P03"
                    )
            }
            None => false,
        },
        _ => false,
    }
}

/// Maps a `sqlx` error: `BM001` errors become script errors carrying the code
/// of the shared SQL, everything else becomes [`Error::Backend`].
pub(crate) fn map_sqlx(err: sqlx::Error) -> Error {
    if let Some(code) = bullmq_code(&err) {
        return Error::from_script_code(code);
    }
    match err {
        sqlx::Error::Configuration(e) => Error::InvalidConfig(e.to_string()),
        sqlx::Error::PoolClosed => Error::ConnectionClosed,
        other => Error::Backend {
            backend: BACKEND,
            message: other.to_string(),
            transient: is_transient_sqlx(&other),
        },
    }
}

/// A [`Error::Backend`] that is not transient.
pub(crate) fn backend_error(message: impl Into<String>) -> Error {
    Error::Backend {
        backend: BACKEND,
        message: message.into(),
        transient: false,
    }
}

/// Turns a negative status code returned or raised by a command that acts on
/// the job `job_id` into the error the Redis side reports: dedicated variants
/// for a missing job, a missing lock, a job in another state and a parent with
/// failed children, a script error with the code otherwise. `state` is the
/// state the job was expected to be in.
pub(crate) fn job_code_error(code: i64, job_id: &str, state: &str) -> Error {
    match code {
        error_code::JOB_NOT_EXIST => Error::JobNotFound(job_id.to_string()),
        error_code::JOB_LOCK_NOT_EXIST => Error::JobLockNotExist(job_id.to_string()),
        error_code::JOB_NOT_IN_STATE => Error::JobNotInState(job_id.to_string(), state.to_string()),
        error_code::JOB_HAS_FAILED_CHILDREN => Error::JobHasFailedChildren(job_id.to_string()),
        other => Error::from_script_code(other),
    }
}

/// Re-maps a script error returned by [`map_sqlx`] into the job specific
/// variants of [`job_code_error`].
pub(crate) fn for_job(err: Error, job_id: &str, state: &str) -> Error {
    match err {
        Error::Script { code, .. } => job_code_error(code, job_id, state),
        other => other,
    }
}

/// Whether `err` is worth retrying.
pub(crate) fn is_transient(err: &Error) -> bool {
    matches!(
        err,
        Error::Backend {
            transient: true,
            ..
        }
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn job_codes_map_to_dedicated_variants() {
        assert!(matches!(
            job_code_error(-1, "1", "active"),
            Error::JobNotFound(id) if id == "1"
        ));
        assert!(matches!(
            job_code_error(-2, "1", "active"),
            Error::JobLockNotExist(id) if id == "1"
        ));
        assert!(matches!(
            job_code_error(-3, "1", "active"),
            Error::JobNotInState(id, state) if id == "1" && state == "active"
        ));
        assert!(matches!(
            job_code_error(-9, "1", "active"),
            Error::JobHasFailedChildren(id) if id == "1"
        ));
        assert!(matches!(
            job_code_error(-6, "1", "active"),
            Error::Script { code: -6, .. }
        ));
    }

    #[test]
    fn transient_errors_are_flagged() {
        assert!(is_transient(&map_sqlx(sqlx::Error::PoolTimedOut)));
        assert!(!is_transient(&map_sqlx(sqlx::Error::RowNotFound)));
        assert!(matches!(
            map_sqlx(sqlx::Error::PoolClosed),
            Error::ConnectionClosed
        ));
    }
}
