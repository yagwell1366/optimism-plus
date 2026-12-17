use std::path::Path;

use parking_lot::Mutex;
use rusqlite::{params, Connection, OptionalExtension, Row, TransactionBehavior};
use serde_json::{json, Value};
use uuid::Uuid;

use crate::error::{CoreError, Result};
use crate::storage::{now_ms, open_sqlite};

/// Manages `skills.db`: approved skills and pending human-reviewed proposals with
/// optimistic-concurrency (`base_updated_at`) stale detection.
pub struct SkillsStore {
    conn: Mutex<Connection>,
}

impl SkillsStore {
    pub fn open(path: &Path) -> Result<Self> {
        let conn = open_sqlite(path, false)?;
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS skills (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                description TEXT NOT NULL,
                instructions TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS skill_proposals (
                id TEXT PRIMARY KEY,
                proposal_type TEXT NOT NULL CHECK (proposal_type IN ('create', 'edit')),
                target_skill_id TEXT,
                proposed_title TEXT NOT NULL,
                proposed_description TEXT NOT NULL,
                proposed_instructions TEXT NOT NULL,
                reason TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'approved', 'rejected')),
                base_updated_at INTEGER,
                created_at INTEGER NOT NULL,
                reviewed_at INTEGER
            );
            CREATE INDEX IF NOT EXISTS idx_skills_enabled_title ON skills (enabled, title);
            CREATE INDEX IF NOT EXISTS idx_skill_proposals_status_created
                ON skill_proposals (status, created_at DESC);",
        )?;
        Ok(Self {
            conn: Mutex::new(conn),
        })
    }

    pub fn list_skills(&self, include_instructions: bool) -> Result<Vec<Value>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare_cached(
            "SELECT id, title, description, instructions, enabled, created_at, updated_at
             FROM skills ORDER BY title COLLATE NOCASE ASC",
        )?;
        let rows = stmt.query_map([], |row| skill_from_row(row, include_instructions))?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn list_enabled_skill_index(&self) -> Result<Vec<(String, String, String)>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare_cached(
            "SELECT id, title, description
             FROM skills WHERE enabled = 1 ORDER BY title COLLATE NOCASE ASC",
        )?;
        let rows = stmt.query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn get_skill(&self, skill_id: &str) -> Result<Value> {
        let conn = self.conn.lock();
        get_skill_inner(&conn, skill_id)
    }

    pub fn create_skill(
        &self,
        title: &str,
        description: &str,
        instructions: &str,
        enabled: bool,
    ) -> Result<Value> {
        let title = require_text(title, "title")?;
        let description = require_text(description, "description")?;
        let instructions = require_text(instructions, "instructions")?;
        let skill_id = Uuid::new_v4().to_string();
        let now = now_ms();
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO skills (id, title, description, instructions, enabled, created_at, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
            params![skill_id, title, description, instructions, i64::from(enabled), now, now],
        )?;
        get_skill_inner(&conn, &skill_id)
    }

    pub fn update_skill(
        &self,
        skill_id: &str,
        title: Option<&str>,
        description: Option<&str>,
        instructions: Option<&str>,
        enabled: Option<bool>,
    ) -> Result<Value> {
        let title = title.map(|v| require_text(v, "title")).transpose()?;
        let description = description
            .map(|v| require_text(v, "description"))
            .transpose()?;
        let instructions = instructions
            .map(|v| require_text(v, "instructions"))
            .transpose()?;

        let conn = self.conn.lock();
        let existing = get_skill_inner(&conn, skill_id)?;
        if title.is_none() && description.is_none() && instructions.is_none() && enabled.is_none() {
            return Ok(existing);
        }
        let prev_updated = existing["updated_at"].as_i64().unwrap_or(0);
        let now = now_ms().max(prev_updated + 1);
        let next_title = title
            .as_deref()
            .unwrap_or_else(|| existing["title"].as_str().unwrap_or(""));
        let next_desc = description
            .as_deref()
            .unwrap_or_else(|| existing["description"].as_str().unwrap_or(""));
        let next_inst = instructions
            .as_deref()
            .unwrap_or_else(|| existing["instructions"].as_str().unwrap_or(""));
        let next_enabled = enabled.unwrap_or_else(|| existing["enabled"].as_bool().unwrap_or(true));

        conn.execute(
            "UPDATE skills SET title = ?1, description = ?2, instructions = ?3,
                               enabled = ?4, updated_at = ?5 WHERE id = ?6",
            params![
                next_title,
                next_desc,
                next_inst,
                i64::from(next_enabled),
                now,
                skill_id
            ],
        )?;
        get_skill_inner(&conn, skill_id)
    }

    pub fn delete_skill(&self, skill_id: &str) -> Result<()> {
        let conn = self.conn.lock();
        let changed = conn.execute("DELETE FROM skills WHERE id = ?1", params![skill_id])?;
        if changed == 0 {
            return Err(CoreError::NotFound(format!("Skill not found: {skill_id}")));
        }
        Ok(())
    }

    pub fn list_proposals(&self, status: Option<&str>) -> Result<Vec<Value>> {
        if let Some(st) = status {
            if !matches!(st, "pending" | "approved" | "rejected") {
                return Err(CoreError::Validation(
                    "status must be pending, approved, or rejected".into(),
                ));
            }
        }
        let conn = self.conn.lock();
        let mut out = Vec::new();
        if let Some(st) = status {
            let mut stmt = conn.prepare_cached(
                "SELECT id, proposal_type, target_skill_id, proposed_title, proposed_description,
                        proposed_instructions, reason, status, base_updated_at, created_at, reviewed_at
                 FROM skill_proposals WHERE status = ?1 ORDER BY created_at DESC",
            )?;
            let rows = stmt.query_map(params![st], proposal_from_row)?;
            for r in rows {
                out.push(r?);
            }
        } else {
            let mut stmt = conn.prepare_cached(
                "SELECT id, proposal_type, target_skill_id, proposed_title, proposed_description,
                        proposed_instructions, reason, status, base_updated_at, created_at, reviewed_at
                 FROM skill_proposals ORDER BY created_at DESC",
            )?;
            let rows = stmt.query_map([], proposal_from_row)?;
            for r in rows {
                out.push(r?);
            }
        }
        Ok(out)
    }

    pub fn get_proposal(&self, proposal_id: &str) -> Result<Value> {
        let conn = self.conn.lock();
        get_proposal_inner(&conn, proposal_id)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn create_proposal(
        &self,
        proposal_type: &str,
        proposed_title: &str,
        proposed_description: &str,
        proposed_instructions: &str,
        reason: &str,
        target_skill_id: Option<&str>,
        base_updated_at: Option<i64>,
    ) -> Result<Value> {
        if !matches!(proposal_type, "create" | "edit") {
            return Err(CoreError::Validation(
                "proposal_type must be create or edit".into(),
            ));
        }
        let proposed_title = require_text(proposed_title, "proposed_title")?;
        let proposed_description = require_text(proposed_description, "proposed_description")?;
        let proposed_instructions = require_text(proposed_instructions, "proposed_instructions")?;
        let reason = require_text(reason, "reason")?;

        let conn = self.conn.lock();
        let (final_target, final_base) = if proposal_type == "create" {
            (None, None)
        } else {
            let tid = target_skill_id.filter(|s| !s.is_empty()).ok_or_else(|| {
                CoreError::Validation("target_skill_id is required for edit proposals".into())
            })?;
            let target = get_skill_inner(&conn, tid)?;
            let base = base_updated_at.or_else(|| target["updated_at"].as_i64());
            (Some(tid.to_string()), base)
        };

        let proposal_id = Uuid::new_v4().to_string();
        let now = now_ms();
        conn.execute(
            "INSERT INTO skill_proposals (
                id, proposal_type, target_skill_id, proposed_title,
                proposed_description, proposed_instructions, reason,
                status, base_updated_at, created_at, reviewed_at
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 'pending', ?8, ?9, NULL)",
            params![
                proposal_id,
                proposal_type,
                final_target,
                proposed_title,
                proposed_description,
                proposed_instructions,
                reason,
                final_base,
                now
            ],
        )?;
        get_proposal_inner(&conn, &proposal_id)
    }

    pub fn update_proposal(
        &self,
        proposal_id: &str,
        proposed_title: Option<&str>,
        proposed_description: Option<&str>,
        proposed_instructions: Option<&str>,
        reason: Option<&str>,
        base_updated_at: Option<i64>,
    ) -> Result<Value> {
        let proposed_title = proposed_title
            .map(|v| require_text(v, "proposed_title"))
            .transpose()?;
        let proposed_description = proposed_description
            .map(|v| require_text(v, "proposed_description"))
            .transpose()?;
        let proposed_instructions = proposed_instructions
            .map(|v| require_text(v, "proposed_instructions"))
            .transpose()?;
        let reason = reason.map(|v| require_text(v, "reason")).transpose()?;

        let conn = self.conn.lock();
        let existing = get_proposal_inner(&conn, proposal_id)?;
        if proposed_title.is_none()
            && proposed_description.is_none()
            && proposed_instructions.is_none()
            && reason.is_none()
            && base_updated_at.is_none()
        {
            return Ok(existing);
        }
        if existing["status"].as_str() != Some("pending") {
            return Err(CoreError::Validation(
                "Only pending proposals can be edited".into(),
            ));
        }
        let next_title = proposed_title
            .as_deref()
            .unwrap_or_else(|| existing["proposed_title"].as_str().unwrap_or(""));
        let next_desc = proposed_description
            .as_deref()
            .unwrap_or_else(|| existing["proposed_description"].as_str().unwrap_or(""));
        let next_inst = proposed_instructions
            .as_deref()
            .unwrap_or_else(|| existing["proposed_instructions"].as_str().unwrap_or(""));
        let next_reason = reason
            .as_deref()
            .unwrap_or_else(|| existing["reason"].as_str().unwrap_or(""));
        let next_base = base_updated_at.or_else(|| existing["base_updated_at"].as_i64());

        conn.execute(
            "UPDATE skill_proposals
             SET proposed_title = ?1, proposed_description = ?2,
                 proposed_instructions = ?3, reason = ?4, base_updated_at = ?5
             WHERE id = ?6 AND status = 'pending'",
            params![
                next_title,
                next_desc,
                next_inst,
                next_reason,
                next_base,
                proposal_id
            ],
        )?;
        get_proposal_inner(&conn, proposal_id)
    }

    pub fn approve_proposal(&self, proposal_id: &str) -> Result<Value> {
        let mut conn = self.conn.lock();
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let proposal = get_proposal_inner(&tx, proposal_id)?;
        if proposal["status"].as_str() != Some("pending") {
            return Err(CoreError::Validation(
                "Only pending proposals can be approved".into(),
            ));
        }

        let mut now = now_ms();
        let skill_id = if proposal["proposal_type"].as_str() == Some("create") {
            let sid = Uuid::new_v4().to_string();
            tx.execute(
                "INSERT INTO skills (id, title, description, instructions, enabled, created_at, updated_at)
                 VALUES (?1, ?2, ?3, ?4, 1, ?5, ?6)",
                params![
                    sid,
                    proposal["proposed_title"].as_str().unwrap_or(""),
                    proposal["proposed_description"].as_str().unwrap_or(""),
                    proposal["proposed_instructions"].as_str().unwrap_or(""),
                    now,
                    now
                ],
            )?;
            sid
        } else {
            let sid = proposal["target_skill_id"]
                .as_str()
                .ok_or_else(|| CoreError::NotFound("Target skill not found".into()))?
                .to_string();
            let target = get_skill_inner(&tx, &sid)?;
            let current_updated_at = target["updated_at"].as_i64().unwrap_or(0);
            if Some(current_updated_at) != proposal["base_updated_at"].as_i64() {
                return Err(CoreError::Conflict {
                    message: "The target skill changed after this proposal was created".into(),
                    current_updated_at: Some(current_updated_at),
                });
            }
            now = now.max(current_updated_at + 1);
            tx.execute(
                "UPDATE skills SET title = ?1, description = ?2, instructions = ?3, updated_at = ?4
                 WHERE id = ?5",
                params![
                    proposal["proposed_title"].as_str().unwrap_or(""),
                    proposal["proposed_description"].as_str().unwrap_or(""),
                    proposal["proposed_instructions"].as_str().unwrap_or(""),
                    now,
                    sid
                ],
            )?;
            sid
        };

        tx.execute(
            "UPDATE skill_proposals SET status = 'approved', reviewed_at = ?1 WHERE id = ?2",
            params![now, proposal_id],
        )?;
        tx.commit()?;
        get_skill_inner(&conn, &skill_id)
    }

    pub fn reject_proposal(&self, proposal_id: &str) -> Result<Value> {
        let now = now_ms();
        let conn = self.conn.lock();
        let changed = conn.execute(
            "UPDATE skill_proposals SET status = 'rejected', reviewed_at = ?1
             WHERE id = ?2 AND status = 'pending'",
            params![now, proposal_id],
        )?;
        if changed == 0 {
            let existing = get_proposal_inner(&conn, proposal_id)?;
            if existing["status"].as_str() != Some("pending") {
                return Err(CoreError::Validation(
                    "Only pending proposals can be rejected".into(),
                ));
            }
        }
        get_proposal_inner(&conn, proposal_id)
    }
}

fn require_text(value: &str, field: &str) -> Result<String> {
    let clean = value.trim();
    if clean.is_empty() {
        return Err(CoreError::Validation(format!("{field} is required")));
    }
    Ok(clean.to_string())
}

fn skill_from_row(row: &Row<'_>, include_instructions: bool) -> rusqlite::Result<Value> {
    let mut obj = json!({
        "id": row.get::<_, String>(0)?,
        "title": row.get::<_, String>(1)?,
        "description": row.get::<_, String>(2)?,
        "enabled": row.get::<_, i64>(4)? != 0,
        "created_at": row.get::<_, i64>(5)?,
        "updated_at": row.get::<_, i64>(6)?,
    });
    if include_instructions {
        obj["instructions"] = json!(row.get::<_, String>(3)?);
    }
    Ok(obj)
}

fn proposal_from_row(row: &Row<'_>) -> rusqlite::Result<Value> {
    Ok(json!({
        "id": row.get::<_, String>(0)?,
        "proposal_type": row.get::<_, String>(1)?,
        "target_skill_id": row.get::<_, Option<String>>(2)?,
        "proposed_title": row.get::<_, String>(3)?,
        "proposed_description": row.get::<_, String>(4)?,
        "proposed_instructions": row.get::<_, String>(5)?,
        "reason": row.get::<_, String>(6)?,
        "status": row.get::<_, String>(7)?,
        "base_updated_at": row.get::<_, Option<i64>>(8)?,
        "created_at": row.get::<_, i64>(9)?,
        "reviewed_at": row.get::<_, Option<i64>>(10)?,
    }))
}

fn get_skill_inner(conn: &Connection, skill_id: &str) -> Result<Value> {
    conn.query_row(
        "SELECT id, title, description, instructions, enabled, created_at, updated_at
         FROM skills WHERE id = ?1",
        params![skill_id],
        |row| skill_from_row(row, true),
    )
    .optional()?
    .ok_or_else(|| CoreError::NotFound(format!("Skill not found: {skill_id}")))
}

fn get_proposal_inner(conn: &Connection, proposal_id: &str) -> Result<Value> {
    conn.query_row(
        "SELECT id, proposal_type, target_skill_id, proposed_title, proposed_description,
                proposed_instructions, reason, status, base_updated_at, created_at, reviewed_at
         FROM skill_proposals WHERE id = ?1",
        params![proposal_id],
        proposal_from_row,
    )
    .optional()?
    .ok_or_else(|| CoreError::NotFound(format!("Skill proposal not found: {proposal_id}")))
}
