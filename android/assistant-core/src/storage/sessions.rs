use std::path::Path;

use parking_lot::Mutex;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use uuid::Uuid;

use crate::config::MAX_NOTES;
use crate::error::{CoreError, Result};
use crate::storage::{now_ms, open_sqlite};

/// Manages `sessions.db`: chat sessions, messages, living user profile, and short-term notes.
pub struct SessionsStore {
    conn: Mutex<Connection>,
}

impl SessionsStore {
    pub fn open(path: &Path) -> Result<Self> {
        let conn = open_sqlite(path, false)?;
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS sessions (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL DEFAULT 'New Chat',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
            );
            CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id);
            CREATE TABLE IF NOT EXISTS profile (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                content TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            );
            INSERT OR IGNORE INTO profile (id, content, updated_at) VALUES (1, '', 0);
            CREATE TABLE IF NOT EXISTS notes (
                id TEXT PRIMARY KEY,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER,
                expires_at INTEGER NOT NULL DEFAULT 0,
                tags TEXT
            );",
        )?;
        Ok(Self {
            conn: Mutex::new(conn),
        })
    }

    // ─── Sessions ───

    pub fn list_sessions(&self) -> Result<Value> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare_cached(
            "SELECT s.id, s.title, s.created_at, s.updated_at,
                    (SELECT COUNT(*) FROM messages WHERE session_id = s.id) AS message_count
             FROM sessions s
             ORDER BY s.updated_at DESC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(json!({
                "id": row.get::<_, String>(0)?,
                "title": row.get::<_, String>(1)?,
                "createdAt": row.get::<_, i64>(2)?,
                "updatedAt": row.get::<_, i64>(3)?,
                "messageCount": row.get::<_, i64>(4)?,
            }))
        })?;
        let mut sessions = Vec::new();
        for row in rows {
            sessions.push(row?);
        }
        Ok(json!({ "sessions": sessions }))
    }

    pub fn create_session(&self, title: Option<&str>) -> Result<Value> {
        let title = title
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("New Chat");
        let session_id = Uuid::new_v4().to_string();
        let now = now_ms();
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO sessions (id, title, created_at, updated_at) VALUES (?1, ?2, ?3, ?4)",
            params![session_id, title, now, now],
        )?;
        Ok(json!({
            "id": session_id,
            "title": title,
            "createdAt": now,
            "updatedAt": now,
            "messageCount": 0,
        }))
    }

    pub fn get_session(&self, session_id: &str) -> Result<Value> {
        let conn = self.conn.lock();
        let session = conn
            .query_row(
                "SELECT id, title, created_at, updated_at FROM sessions WHERE id = ?1",
                params![session_id],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, i64>(2)?,
                        row.get::<_, i64>(3)?,
                    ))
                },
            )
            .optional()?
            .ok_or_else(|| CoreError::NotFound("Session not found".into()))?;

        let mut stmt = conn.prepare_cached(
            "SELECT role, content FROM messages WHERE session_id = ?1 ORDER BY id ASC",
        )?;
        let rows = stmt.query_map(params![session_id], |row| {
            Ok(json!({
                "role": row.get::<_, String>(0)?,
                "content": row.get::<_, String>(1)?,
            }))
        })?;
        let mut messages = Vec::new();
        for row in rows {
            messages.push(row?);
        }
        Ok(json!({
            "id": session.0,
            "title": session.1,
            "createdAt": session.2,
            "updatedAt": session.3,
            "messageCount": messages.len(),
            "messages": messages,
        }))
    }

    pub fn update_session(
        &self,
        session_id: &str,
        title: Option<&str>,
        updated_at: Option<i64>,
    ) -> Result<Value> {
        let updated = updated_at.unwrap_or_else(now_ms);
        let conn = self.conn.lock();
        let changed = conn.execute(
            "UPDATE sessions SET title = COALESCE(?1, title), updated_at = ?2 WHERE id = ?3",
            params![title, updated, session_id],
        )?;
        if changed == 0 {
            return Err(CoreError::NotFound("Session not found".into()));
        }
        Ok(json!({ "status": "ok" }))
    }

    pub fn append_messages(&self, session_id: &str, messages: &[Value]) -> Result<Value> {
        if messages.is_empty() {
            return Ok(json!({ "status": "ok", "appended": 0 }));
        }
        let now = now_ms();
        let mut conn = self.conn.lock();
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM sessions WHERE id = ?1",
                params![session_id],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(CoreError::NotFound("Session not found".into()));
        }

        let tx = conn.transaction()?;
        {
            let mut stmt = tx.prepare_cached(
                "INSERT INTO messages (session_id, role, content, created_at) VALUES (?1, ?2, ?3, ?4)",
            )?;
            for msg in messages {
                let role = msg
                    .get("role")
                    .and_then(Value::as_str)
                    .ok_or_else(|| CoreError::Validation("Message role is required".into()))?;
                let content = msg
                    .get("content")
                    .and_then(Value::as_str)
                    .unwrap_or_default();
                stmt.execute(params![session_id, role, content, now])?;
            }
        }
        tx.execute(
            "UPDATE sessions SET updated_at = ?1 WHERE id = ?2",
            params![now, session_id],
        )?;
        tx.commit()?;
        Ok(json!({ "status": "ok", "appended": messages.len() }))
    }

    pub fn delete_session(&self, session_id: &str) -> Result<Value> {
        let mut conn = self.conn.lock();
        let tx = conn.transaction()?;
        tx.execute(
            "DELETE FROM messages WHERE session_id = ?1",
            params![session_id],
        )?;
        let changed = tx.execute("DELETE FROM sessions WHERE id = ?1", params![session_id])?;
        if changed == 0 {
            return Err(CoreError::NotFound("Session not found".into()));
        }
        tx.commit()?;
        Ok(json!({ "status": "ok" }))
    }

    // ─── Living Profile ───

    pub fn get_stored_profile(&self) -> Result<(String, i64)> {
        let conn = self.conn.lock();
        let row: Option<(String, i64)> = conn
            .query_row(
                "SELECT content, updated_at FROM profile WHERE id = 1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        Ok(match row {
            Some((content, ts)) if !content.is_empty() => (content, ts),
            _ => (String::new(), 0),
        })
    }

    pub fn clear_stored_profile(&self) -> Result<()> {
        let conn = self.conn.lock();
        conn.execute(
            "UPDATE profile SET content = '', updated_at = 0 WHERE id = 1",
            [],
        )?;
        Ok(())
    }

    /// Atomically updates the living profile only if no newer write occurred after `started_ms`.
    pub fn write_profile_if_fresh(&self, content: &str, started_ms: i64) -> Result<(String, i64)> {
        let now = now_ms();
        let mut conn = self.conn.lock();
        let tx = conn.transaction()?;
        let current_updated: i64 =
            tx.query_row("SELECT updated_at FROM profile WHERE id = 1", [], |r| {
                r.get(0)
            })?;
        if current_updated > started_ms {
            let existing: String =
                tx.query_row("SELECT content FROM profile WHERE id = 1", [], |r| r.get(0))?;
            return Ok((existing, current_updated));
        }
        tx.execute(
            "UPDATE profile SET content = ?1, updated_at = ?2 WHERE id = 1",
            params![content, now],
        )?;
        tx.commit()?;
        Ok((content.to_string(), now))
    }

    // ─── Short-Term Notes ───

    pub fn list_notes(&self) -> Result<Value> {
        let conn = self.conn.lock();
        purge_expired_notes(&conn)?;
        let mut stmt = conn.prepare_cached(
            "SELECT id, content, created_at, updated_at, expires_at, tags
             FROM notes ORDER BY created_at ASC",
        )?;
        let rows = stmt.query_map([], |row| {
            let tags_raw: Option<String> = row.get(5)?;
            let tags: Value = tags_raw
                .as_deref()
                .and_then(|s| serde_json::from_str(s).ok())
                .unwrap_or_else(|| json!([]));
            Ok(json!({
                "id": row.get::<_, String>(0)?,
                "content": row.get::<_, String>(1)?,
                "created_at": row.get::<_, i64>(2)?,
                "updated_at": row.get::<_, Option<i64>>(3)?.unwrap_or(0),
                "expires_at": row.get::<_, i64>(4)?,
                "tags": tags,
            }))
        })?;
        let mut notes = Vec::new();
        for row in rows {
            notes.push(row?);
        }
        Ok(json!({
            "success": true,
            "count": notes.len(),
            "max": MAX_NOTES,
            "notes": notes,
        }))
    }

    pub fn create_note(
        &self,
        content: &str,
        expires_in: Option<&str>,
        tags: Option<&[String]>,
    ) -> Result<Value> {
        let clean = content.trim();
        if clean.is_empty() {
            return Err(CoreError::Validation("Note content cannot be empty".into()));
        }
        let conn = self.conn.lock();
        purge_expired_notes(&conn)?;
        let count: i64 = conn.query_row("SELECT COUNT(*) FROM notes", [], |r| r.get(0))?;
        if count as usize >= MAX_NOTES {
            return Err(CoreError::Conflict {
                message: format!(
                    "Note limit reached ({MAX_NOTES}). Remove a note before adding another."
                ),
                current_updated_at: None,
            });
        }
        let note_id = Uuid::new_v4().simple().to_string()[..8].to_string();
        let now = now_ms();
        let expires_at = expires_in.map(parse_note_expiry).unwrap_or(0);
        let tags_json = match tags {
            Some(list) if !list.is_empty() => Some(serde_json::to_string(list)?),
            _ => None,
        };
        conn.execute(
            "INSERT INTO notes (id, content, created_at, expires_at, tags) VALUES (?1, ?2, ?3, ?4, ?5)",
            params![note_id, clean, now, expires_at, tags_json],
        )?;
        Ok(json!({
            "success": true,
            "note_id": note_id,
            "message": format!("Note saved. You have {}/{MAX_NOTES} notes.", count + 1),
        }))
    }

    pub fn update_note(
        &self,
        note_id: &str,
        content: Option<&str>,
        expires_in: Option<&str>,
    ) -> Result<Value> {
        let conn = self.conn.lock();
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM notes WHERE id = ?1",
                params![note_id],
                |r| r.get(0),
            )
            .optional()?;
        if exists.is_none() {
            return Err(CoreError::NotFound(format!("Note not found: {note_id}")));
        }

        let clean_content = content.map(str::trim).filter(|s| !s.is_empty());
        let has_expiry = expires_in.is_some();
        if clean_content.is_none() && !has_expiry {
            return Err(CoreError::Validation("No fields to update".into()));
        }

        let now = now_ms();
        if let Some(text) = clean_content {
            conn.execute(
                "UPDATE notes SET content = ?1, updated_at = ?2 WHERE id = ?3",
                params![text, now, note_id],
            )?;
        }
        if let Some(exp_str) = expires_in {
            let exp_ms = if exp_str.trim().is_empty() {
                0
            } else {
                parse_note_expiry(exp_str)
            };
            conn.execute(
                "UPDATE notes SET expires_at = ?1, updated_at = ?2 WHERE id = ?3",
                params![exp_ms, now, note_id],
            )?;
        }
        Ok(json!({ "success": true, "message": "Note updated." }))
    }

    pub fn delete_note(&self, note_id: &str) -> Result<Value> {
        let conn = self.conn.lock();
        let changed = conn.execute("DELETE FROM notes WHERE id = ?1", params![note_id])?;
        if changed == 0 {
            return Err(CoreError::NotFound(format!("Note not found: {note_id}")));
        }
        let count: i64 = conn.query_row("SELECT COUNT(*) FROM notes", [], |r| r.get(0))?;
        Ok(json!({
            "success": true,
            "message": format!("Note removed. {count}/{MAX_NOTES} notes remaining."),
        }))
    }
}

fn purge_expired_notes(conn: &Connection) -> Result<usize> {
    let now = now_ms();
    Ok(conn.execute(
        "DELETE FROM notes WHERE expires_at > 0 AND expires_at <= ?1",
        params![now],
    )?)
}

pub fn parse_note_expiry(expires_in: &str) -> i64 {
    let parts: Vec<&str> = expires_in.split_whitespace().collect();
    if parts.len() != 2 {
        return 0;
    }
    let Ok(amount) = parts[0].parse::<i64>() else {
        return 0;
    };
    let unit = parts[1].to_lowercase();
    let now = now_ms();
    if unit.starts_with("min") {
        now + amount * 60_000
    } else if unit.starts_with("hour") {
        now + amount * 3_600_000
    } else if unit.starts_with("day") {
        now + amount * 86_400_000
    } else if unit.starts_with("week") {
        now + amount * 604_800_000
    } else {
        0
    }
}
