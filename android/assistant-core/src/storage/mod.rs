pub mod goals;
pub mod scheduler;
pub mod sessions;
pub mod skills;

use std::path::Path;

use chrono::{DateTime, NaiveDateTime, TimeZone, Utc};
use rusqlite::Connection;

use crate::error::Result;

pub fn now_ms() -> i64 {
    Utc::now().timestamp_millis()
}

pub fn now_iso_utc() -> String {
    Utc::now().to_rfc3339()
}

/// Opens a SQLite database with production durability and concurrency pragmas.
pub fn open_sqlite(path: &Path, secure_delete: bool) -> Result<Connection> {
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)?;
        }
    }
    let conn = Connection::open(path)?;
    conn.busy_timeout(std::time::Duration::from_millis(5_000))?;
    conn.execute_batch(
        "PRAGMA journal_mode = WAL;
         PRAGMA synchronous = NORMAL;
         PRAGMA foreign_keys = ON;
         PRAGMA temp_store = MEMORY;",
    )?;
    if secure_delete {
        conn.execute_batch("PRAGMA secure_delete = ON;")?;
    }
    Ok(conn)
}

/// Parses ISO 8601 timestamps (with timezone, `Z`, or naive UTC) into epoch milliseconds.
pub fn parse_iso_to_ms(raw: &str) -> Option<i64> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Ok(dt) = DateTime::parse_from_rfc3339(trimmed) {
        return Some(dt.timestamp_millis());
    }
    for fmt in [
        "%Y-%m-%dT%H:%M:%S%.f%z",
        "%Y-%m-%dT%H:%M:%S%z",
        "%Y-%m-%dT%H:%M:%S%.f",
        "%Y-%m-%dT%H:%M:%S",
        "%Y-%m-%d %H:%M:%S",
    ] {
        if let Ok(dt) = DateTime::parse_from_str(trimmed, fmt) {
            return Some(dt.timestamp_millis());
        }
        if let Ok(ndt) = NaiveDateTime::parse_from_str(trimmed, fmt) {
            return Some(Utc.from_utc_datetime(&ndt).timestamp_millis());
        }
    }
    None
}
