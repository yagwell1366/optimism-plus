use std::path::Path;

use chrono::{DateTime, Utc};
use parking_lot::Mutex;
use rusqlite::{params, Connection, OptionalExtension, Row};
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use uuid::Uuid;

use crate::error::{CoreError, Result};
use crate::storage::{now_ms, open_sqlite};

fn invalid(message: &str) -> CoreError {
    CoreError::Validation(message.into())
}

fn validate_task(
    title: &str,
    priority: &str,
    delay: i64,
    repeat: i64,
    trigger: &str,
) -> Result<()> {
    if title.trim().is_empty() || !matches!(priority, "high" | "normal" | "low") {
        return Err(invalid(
            "Provide a task title and high, normal or low priority",
        ));
    }
    if !(0..=315360000).contains(&delay) || !(0..=315360000).contains(&repeat) {
        return Err(invalid("Timing must be between 0 and 315360000 seconds"));
    }
    if !trigger.is_empty() && DateTime::parse_from_rfc3339(trigger).is_err() {
        return Err(invalid("Use an ISO 8601 trigger with a timezone"));
    }
    Ok(())
}

fn validate_dependencies(
    conn: &Connection,
    gid: &str,
    target: &str,
    deps: &[String],
) -> Result<()> {
    if deps.is_empty() {
        return Ok(());
    }
    let mut pending = deps.to_vec();
    let mut visited = HashSet::new();
    let mut query = conn.prepare_cached(
        "SELECT depends_on, repeat_interval_seconds FROM tasks WHERE id=?1 AND goal_id=?2",
    )?;
    while let Some(id) = pending.pop() {
        if id == target {
            return Err(invalid("Circular task dependency"));
        }
        if !visited.insert(id.clone()) {
            continue;
        }
        let (parents, repeat): (String, i64) = query
            .query_row(params![id, gid], |r| Ok((r.get(0)?, r.get(1)?)))
            .optional()?
            .ok_or_else(|| invalid("Prerequisite must belong to this goal"))?;
        if repeat > 0 {
            return Err(invalid("A repeating task cannot be a prerequisite"));
        }
        pending.extend(
            parents
                .split(',')
                .filter(|id| !id.is_empty())
                .map(str::to_owned),
        );
    }
    Ok(())
}

fn ensure_no_dependents(conn: &Connection, id: &str) -> Result<()> {
    if conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM tasks WHERE instr(','||depends_on||',', ','||?1||',')>0)",
        [id],
        |r| r.get::<_, bool>(0),
    )? {
        return Err(invalid("Remove dependent links first"));
    }
    Ok(())
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct PlanStep {
    title: String,
    #[serde(default)]
    description: String,
    priority: Option<String>,
    check_after_seconds: Option<i64>,
    repeat_interval_seconds: Option<i64>,
    #[serde(default)]
    trigger_at: String,
    #[serde(default)]
    after: Vec<usize>,
}

/// Manages `goals.db`: goals, DAG tasks, task events, and recurring trigger calculation.
pub struct GoalsStore {
    conn: Mutex<Connection>,
}

impl GoalsStore {
    pub fn open(path: &Path) -> Result<Self> {
        let conn = open_sqlite(path, false)?;
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS goals (
                id           TEXT PRIMARY KEY,
                title        TEXT NOT NULL,
                description  TEXT NOT NULL DEFAULT '',
                status       TEXT NOT NULL DEFAULT 'active',
                created_at   INTEGER NOT NULL,
                deadline     INTEGER NOT NULL DEFAULT 0,
                completed_at INTEGER NOT NULL DEFAULT 0,
                metadata     TEXT NOT NULL DEFAULT '{}'
            );
            CREATE TABLE IF NOT EXISTS tasks (
                id                      TEXT PRIMARY KEY,
                goal_id                 TEXT NOT NULL REFERENCES goals(id) ON DELETE CASCADE,
                title                   TEXT NOT NULL,
                description             TEXT NOT NULL DEFAULT '',
                status                  TEXT NOT NULL DEFAULT 'planned',
                priority                TEXT NOT NULL DEFAULT 'normal',
                order_index             INTEGER NOT NULL DEFAULT 0,
                depends_on              TEXT NOT NULL DEFAULT '',
                check_after_seconds     INTEGER NOT NULL DEFAULT 300,
                repeat_interval_seconds INTEGER NOT NULL DEFAULT 0,
                notified_at             INTEGER NOT NULL DEFAULT 0,
                checked_at              INTEGER NOT NULL DEFAULT 0,
                retry_count             INTEGER NOT NULL DEFAULT 0,
                max_retries             INTEGER NOT NULL DEFAULT 3,
                user_response           TEXT NOT NULL DEFAULT '',
                trigger_at              TEXT NOT NULL DEFAULT '',
                created_at              INTEGER NOT NULL,
                updated_at              INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS snooze_anchors (
                task_id TEXT PRIMARY KEY REFERENCES tasks(id) ON DELETE CASCADE,
                trigger_at TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS task_events (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id    TEXT NOT NULL,
                event_type TEXT NOT NULL,
                event_data TEXT NOT NULL DEFAULT '{}',
                timestamp  INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_tasks_goal_id ON tasks(goal_id);
            CREATE INDEX IF NOT EXISTS idx_tasks_status ON tasks(status);
            CREATE INDEX IF NOT EXISTS idx_task_events_task_id ON task_events(task_id);
            CREATE INDEX IF NOT EXISTS idx_goals_status ON goals(status);",
        )?;
        // Migration for legacy databases missing trigger_at.
        let _ = conn.execute(
            "ALTER TABLE tasks ADD COLUMN trigger_at TEXT NOT NULL DEFAULT ''",
            [],
        );
        Ok(Self {
            conn: Mutex::new(conn),
        })
    }

    pub fn create_goal(
        &self,
        title: &str,
        description: &str,
        deadline: i64,
        metadata: Option<&Value>,
    ) -> Result<Value> {
        self.create_plan(title, description, deadline, metadata, None)
    }

    /// Resolve step numbers to durable task IDs before committing any part of a new plan.
    pub fn create_plan(
        &self,
        title: &str,
        description: &str,
        deadline: i64,
        metadata: Option<&Value>,
        steps: Option<&Value>,
    ) -> Result<Value> {
        if title.trim().is_empty() {
            return Err(invalid("Goal title required"));
        }
        let steps: Vec<PlanStep> = steps
            .map(|s| serde_json::from_value(s.clone()))
            .transpose()?
            .unwrap_or_default();
        if steps.len() > 64 {
            return Err(invalid("Use at most 64 steps per plan"));
        }
        let mut conn = self.conn.lock();
        let tx = conn.transaction()?;
        let goal_id = Uuid::new_v4().to_string();
        let now = now_ms();
        let meta_str = metadata
            .map(serde_json::to_string)
            .transpose()?
            .unwrap_or_else(|| "{}".into());
        tx.execute("INSERT INTO goals(id,title,description,created_at,deadline,metadata) VALUES(?1,?2,?3,?4,?5,?6)",
            params![goal_id,title.trim(),description,now,deadline,meta_str])?;
        let mut ids: Vec<String> = Vec::new();
        let mut titles = HashSet::new();
        for (index, step) in steps.iter().enumerate() {
            let priority = step.priority.as_deref().unwrap_or("normal");
            let delay = step.check_after_seconds.unwrap_or(300);
            let repeat = step.repeat_interval_seconds.unwrap_or(0);
            validate_task(&step.title, priority, delay, repeat, &step.trigger_at)?;
            if !titles.insert((step.title.trim().to_lowercase(), &step.trigger_at)) {
                return Err(invalid("Give each step a distinct title or time"));
            }
            let mut deps = Vec::new();
            for &n in &step.after {
                if n == 0 || n > index || steps[n - 1].repeat_interval_seconds.unwrap_or(0) > 0 {
                    return Err(invalid(
                        "Use earlier one-time step numbers in after, starting at 1",
                    ));
                }
                if !deps.contains(&ids[n - 1]) {
                    deps.push(ids[n - 1].clone());
                }
            }
            let id = Uuid::new_v4().to_string();
            tx.execute("INSERT INTO tasks(id,goal_id,title,description,priority,order_index,depends_on,check_after_seconds,repeat_interval_seconds,trigger_at,created_at,updated_at)
                VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?11)",
                params![id,goal_id,step.title.trim(),step.description,priority,index as i64,deps.join(","),delay,repeat,step.trigger_at,now])?;
            log_event(
                &tx,
                &id,
                "created",
                &json!({"title": step.title, "depends_on": deps}),
            )?;
            ids.push(id);
        }
        let mut goal =
            get_goal_inner(&tx, &goal_id)?.ok_or_else(|| invalid("Goal was not saved"))?;
        goal["task_ids"] = json!(ids);
        tx.commit()?;
        Ok(goal)
    }

    pub fn get_goal(&self, goal_id: &str) -> Result<Option<Value>> {
        let conn = self.conn.lock();
        get_goal_inner(&conn, goal_id)
    }

    pub fn get_active_goals(&self) -> Result<Vec<Value>> {
        let conn = self.conn.lock();
        get_active_goals_inner(&conn)
    }

    pub fn update_goal_status(&self, goal_id: &str, status: &str) -> Result<bool> {
        let now = now_ms();
        let conn = self.conn.lock();
        if !matches!(status, "active" | "completed" | "abandoned") {
            return Err(invalid("Invalid goal status"));
        }
        let changed = if status == "completed" {
            if conn.query_row("SELECT EXISTS(SELECT 1 FROM tasks WHERE goal_id=?1 AND status NOT IN ('confirmed','skipped'))",[goal_id],|row|row.get::<_,bool>(0))? {
                return Err(invalid("Resolve all outstanding tasks before completing the goal"));
            }
            conn.execute(
                "UPDATE goals SET status = ?1, completed_at = ?2 WHERE id = ?3",
                params![status, now, goal_id],
            )?
        } else {
            conn.execute(
                "UPDATE goals SET status = ?1,completed_at=0 WHERE id = ?2",
                params![status, goal_id],
            )?
        };
        Ok(changed > 0)
    }

    pub fn update_goal(
        &self,
        goal_id: &str,
        title: Option<&str>,
        description: Option<&str>,
        deadline: Option<i64>,
        metadata: Option<&Value>,
    ) -> Result<Option<Value>> {
        let conn = self.conn.lock();
        let Some(existing) = get_goal_inner(&conn, goal_id)? else {
            return Ok(None);
        };
        if title.is_none() && description.is_none() && deadline.is_none() && metadata.is_none() {
            return Ok(Some(existing));
        }
        let next_title = title.unwrap_or_else(|| existing["title"].as_str().unwrap_or(""));
        let next_desc =
            description.unwrap_or_else(|| existing["description"].as_str().unwrap_or(""));
        let next_deadline = deadline.unwrap_or_else(|| existing["deadline"].as_i64().unwrap_or(0));
        let next_meta = match metadata {
            Some(m) => serde_json::to_string(m)?,
            None => serde_json::to_string(&existing["metadata"])?,
        };
        conn.execute(
            "UPDATE goals SET title = ?1, description = ?2, deadline = ?3, metadata = ?4 WHERE id = ?5",
            params![next_title, next_desc, next_deadline, next_meta, goal_id],
        )?;
        get_goal_inner(&conn, goal_id)
    }

    pub fn delete_goal(&self, goal_id: &str) -> Result<bool> {
        let mut conn = self.conn.lock();
        let tx = conn.transaction()?;
        tx.execute(
            "DELETE FROM task_events WHERE task_id IN (SELECT id FROM tasks WHERE goal_id = ?1)",
            params![goal_id],
        )?;
        tx.execute("DELETE FROM tasks WHERE goal_id = ?1", params![goal_id])?;
        let changed = tx.execute("DELETE FROM goals WHERE id = ?1", params![goal_id])?;
        tx.commit()?;
        Ok(changed > 0)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn add_task(
        &self,
        goal_id: &str,
        title: &str,
        description: &str,
        priority: &str,
        check_after_seconds: i64,
        depends_on: &[String],
        order_index: Option<i64>,
        repeat_interval_seconds: i64,
        trigger_at: &str,
    ) -> Result<Option<Value>> {
        let mut conn = self.conn.lock();
        if get_goal_inner(&conn, goal_id)?.is_none() {
            return Ok(None);
        }
        validate_task(
            title,
            priority,
            check_after_seconds,
            repeat_interval_seconds,
            trigger_at,
        )?;
        validate_dependencies(&conn, goal_id, "", depends_on)?;
        let task_id = Uuid::new_v4().to_string();
        let now = now_ms();
        let deps_str = depends_on.join(",");
        let idx = match order_index {
            Some(i) => i,
            None => next_order_index(&conn, goal_id)?,
        };
        let tx = conn.transaction()?;
        tx.execute(
            "INSERT INTO tasks
             (id, goal_id, title, description, status, priority, order_index,
              depends_on, check_after_seconds, repeat_interval_seconds,
              notified_at, checked_at, retry_count, max_retries, user_response,
              trigger_at, created_at, updated_at)
             VALUES (?1, ?2, ?3, ?4, 'planned', ?5, ?6, ?7, ?8, ?9, 0, 0, 0, 3, '', ?10, ?11, ?12)",
            params![
                task_id,
                goal_id,
                title,
                description,
                priority,
                idx,
                deps_str,
                check_after_seconds,
                repeat_interval_seconds,
                trigger_at,
                now,
                now
            ],
        )?;
        let event_data = if repeat_interval_seconds > 0 {
            json!({
                "title": title,
                "order_index": idx,
                "depends_on": depends_on,
                "repeat_interval_seconds": repeat_interval_seconds,
            })
        } else {
            json!({
                "title": title,
                "order_index": idx,
                "depends_on": depends_on,
            })
        };
        log_event(&tx, &task_id, "created", &event_data)?;
        tx.commit()?;
        get_task_inner(&conn, &task_id)
    }

    pub fn get_task(&self, task_id: &str) -> Result<Option<Value>> {
        let conn = self.conn.lock();
        get_task_inner(&conn, task_id)
    }

    pub fn get_tasks_for_goal(&self, goal_id: &str) -> Result<Vec<Value>> {
        let conn = self.conn.lock();
        get_tasks_for_goal_inner(&conn, goal_id)
    }

    pub fn update_task_status(
        &self,
        task_id: &str,
        status: &str,
        user_response: Option<&str>,
    ) -> Result<Option<Value>> {
        self.transition(task_id, status, user_response, None)
    }

    pub fn record_outreach(
        &self,
        goal_id: &str,
        task_id: &str,
        revision: i64,
    ) -> Result<Option<Value>> {
        self.transition(task_id, "", None, Some((goal_id, revision)))
    }

    pub fn apply_action(
        &self,
        goal_id: &str,
        task_id: &str,
        revision: i64,
        action: &str,
    ) -> Result<Option<Value>> {
        if !matches!(action, "confirmed" | "snooze") {
            return Err(invalid("Unknown check-in action"));
        }
        self.transition(task_id, action, None, Some((goal_id, revision)))
    }

    fn transition(
        &self,
        task_id: &str,
        status: &str,
        user_response: Option<&str>,
        expected: Option<(&str, i64)>,
    ) -> Result<Option<Value>> {
        let mut conn = self.conn.lock();
        let Some(existing) = get_task_inner(&conn, task_id)? else {
            return Ok(None);
        };
        let status = if let Some((gid, rev)) = expected {
            if existing["goal_id"] != gid
                || existing["updated_at"] != rev
                || get_goal_inner(&conn, gid)?.is_none_or(|g| g["status"] != "active")
            {
                return Ok(None);
            }
            let all = get_tasks_for_goal_inner(&conn, gid)?;
            let done = completed_ids(&all);
            if !status.is_empty() {
                if !unblocked(&existing, &done)
                    || !matches!(
                        existing["status"].as_str(),
                        Some("planned" | "notified" | "checking")
                    )
                {
                    return Ok(None);
                }
                if status == "snooze" {
                    let tx = conn.transaction()?;
                    let now = now_ms().max(rev.saturating_add(1));
                    let next = compute_next_trigger("", 900, now);
                    // A snooze moves this occurrence only, preserving a habit's original cadence.
                    tx.execute("INSERT OR IGNORE INTO snooze_anchors(task_id,trigger_at)
                        SELECT id,trigger_at FROM tasks WHERE id=?1 AND repeat_interval_seconds>0 AND trigger_at<>''", [task_id])?;
                    tx.execute("UPDATE tasks SET trigger_at=?1, status='planned', retry_count=0, checked_at=0, notified_at=0, updated_at=?2 WHERE id=?3",params![next,now,task_id])?;
                    log_event(&tx, task_id, "snoozed", &json!({"trigger_at":next}))?;
                    tx.commit()?;
                    return get_task_inner(&conn, task_id);
                }
                status
            } else if action_at(&existing, &done).is_none_or(|due| due > now_ms()) {
                return Ok(None);
            } else if existing["status"] == "planned" {
                "notified"
            } else {
                "checking"
            }
        } else {
            status
        };
        if !matches!(
            status,
            "planned" | "notified" | "checking" | "confirmed" | "skipped" | "failed"
        ) {
            return Err(invalid("Unknown task status"));
        }
        let now = now_ms().max(
            existing["updated_at"]
                .as_i64()
                .unwrap_or(0)
                .saturating_add(1),
        );
        let repeat = existing["repeat_interval_seconds"].as_i64().unwrap_or(0);
        let tx = conn.transaction()?;

        if status == "confirmed" && repeat > 0 {
            let anchor: Option<String> = tx
                .query_row(
                    "SELECT trigger_at FROM snooze_anchors WHERE task_id=?1",
                    [task_id],
                    |row| row.get(0),
                )
                .optional()?;
            let base = anchor
                .as_deref()
                .or_else(|| existing["trigger_at"].as_str())
                .unwrap_or("");
            let next_trigger = compute_next_trigger(base, repeat, now);
            tx.execute("DELETE FROM snooze_anchors WHERE task_id=?1", [task_id])?;
            tx.execute(
                "UPDATE tasks SET
                    status = 'planned', check_after_seconds = ?1,
                    notified_at = ?2, checked_at = 0, retry_count = 0,
                    user_response = ?3, trigger_at = ?4, updated_at = ?5
                 WHERE id = ?6",
                params![
                    existing["check_after_seconds"].as_i64().unwrap_or(300),
                    0,
                    user_response.unwrap_or(""),
                    next_trigger,
                    now,
                    task_id
                ],
            )?;
            let ev = if let Some(resp) = user_response.filter(|s| !s.is_empty()) {
                json!({ "user_response": resp, "repeat_interval_seconds": repeat })
            } else {
                json!({ "repeat_interval_seconds": repeat })
            };
            log_event(&tx, task_id, "confirmed_and_repeating", &ev)?;
        } else {
            let mut notified_at = existing["notified_at"].as_i64().unwrap_or(0);
            let mut checked_at = existing["checked_at"].as_i64().unwrap_or(0);
            let mut retry_count = existing["retry_count"].as_i64().unwrap_or(0);
            let next_resp =
                user_response.unwrap_or_else(|| existing["user_response"].as_str().unwrap_or(""));

            if status == "planned" {
                notified_at = 0;
                checked_at = 0;
                retry_count = 0;
            }
            if status == "notified" {
                notified_at = now;
            }
            if status == "checking" {
                checked_at = now;
                retry_count += 1;
            }
            tx.execute(
                "UPDATE tasks SET status = ?1, user_response = ?2, notified_at = ?3,
                                  checked_at = ?4, retry_count = ?5, updated_at = ?6
                 WHERE id = ?7",
                params![
                    status,
                    next_resp,
                    notified_at,
                    checked_at,
                    retry_count,
                    now,
                    task_id
                ],
            )?;
            let ev = if let Some(resp) = user_response.filter(|s| !s.is_empty()) {
                json!({ "user_response": resp, "retry_count": retry_count })
            } else {
                json!({ "retry_count": retry_count })
            };
            log_event(&tx, task_id, status, &ev)?;
        }
        tx.commit()?;
        get_task_inner(&conn, task_id)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn update_task(
        &self,
        task_id: &str,
        title: Option<&str>,
        description: Option<&str>,
        priority: Option<&str>,
        check_after_seconds: Option<i64>,
        max_retries: Option<i64>,
        repeat_interval_seconds: Option<i64>,
        order_index: Option<i64>,
        trigger_at: Option<&str>,
    ) -> Result<Option<Value>> {
        let mut conn = self.conn.lock();
        let Some(existing) = get_task_inner(&conn, task_id)? else {
            return Ok(None);
        };
        let now = now_ms().max(
            existing["updated_at"]
                .as_i64()
                .unwrap_or(0)
                .saturating_add(1),
        );
        validate_task(
            title.unwrap_or(existing["title"].as_str().unwrap_or("")),
            priority.unwrap_or(existing["priority"].as_str().unwrap_or("normal")),
            check_after_seconds.unwrap_or(existing["check_after_seconds"].as_i64().unwrap_or(300)),
            repeat_interval_seconds
                .unwrap_or(existing["repeat_interval_seconds"].as_i64().unwrap_or(0)),
            trigger_at.unwrap_or(existing["trigger_at"].as_str().unwrap_or("")),
        )?;
        if repeat_interval_seconds.is_some_and(|r| r > 0) {
            ensure_no_dependents(&conn, task_id)?;
        }
        if max_retries.is_some_and(|n| !(0..=10).contains(&n)) {
            return Err(invalid("Use 0 to 10 retries"));
        }
        let mut ev = Map::new();
        if let Some(v) = title {
            ev.insert("title".into(), json!(v));
        }
        if let Some(v) = priority {
            ev.insert("priority".into(), json!(v));
        }
        if let Some(v) = check_after_seconds {
            ev.insert("check_after_seconds".into(), json!(v));
        }
        if let Some(v) = max_retries {
            ev.insert("max_retries".into(), json!(v));
        }
        if let Some(v) = repeat_interval_seconds {
            ev.insert("repeat_interval_seconds".into(), json!(v));
        }
        if let Some(v) = order_index {
            ev.insert("new_order_index".into(), json!(v));
        }
        if let Some(v) = trigger_at {
            ev.insert("trigger_at".into(), json!(v));
        }

        let tx = conn.transaction()?;
        tx.execute(
            "UPDATE tasks SET
                title = ?1, description = ?2, priority = ?3,
                check_after_seconds = ?4, max_retries = ?5,
                repeat_interval_seconds = ?6, order_index = ?7,
                trigger_at = ?8, updated_at = ?9
             WHERE id = ?10",
            params![
                title.unwrap_or_else(|| existing["title"].as_str().unwrap_or("")),
                description.unwrap_or_else(|| existing["description"].as_str().unwrap_or("")),
                priority.unwrap_or_else(|| existing["priority"].as_str().unwrap_or("normal")),
                check_after_seconds
                    .unwrap_or_else(|| existing["check_after_seconds"].as_i64().unwrap_or(300)),
                max_retries.unwrap_or_else(|| existing["max_retries"].as_i64().unwrap_or(3)),
                repeat_interval_seconds
                    .unwrap_or_else(|| existing["repeat_interval_seconds"].as_i64().unwrap_or(0)),
                order_index.unwrap_or_else(|| existing["order_index"].as_i64().unwrap_or(0)),
                trigger_at.unwrap_or_else(|| existing["trigger_at"].as_str().unwrap_or("")),
                now,
                task_id
            ],
        )?;
        if trigger_at.is_some() || repeat_interval_seconds.is_some() {
            tx.execute("DELETE FROM snooze_anchors WHERE task_id=?1", [task_id])?;
        }
        if trigger_at.is_some() {
            tx.execute("UPDATE tasks SET status='planned', notified_at=0, checked_at=0, retry_count=0 WHERE id=?1 AND status IN ('checking','notified')",[task_id])?;
        }
        if !ev.is_empty() {
            log_event(&tx, task_id, "modified", &Value::Object(ev))?;
        }
        tx.commit()?;
        get_task_inner(&conn, task_id)
    }

    pub fn remove_task(&self, task_id: &str) -> Result<bool> {
        let mut conn = self.conn.lock();
        let tx = conn.transaction()?;
        ensure_no_dependents(&tx, task_id)?;
        tx.execute(
            "DELETE FROM task_events WHERE task_id = ?1",
            params![task_id],
        )?;
        let changed = tx.execute("DELETE FROM tasks WHERE id = ?1", params![task_id])?;
        tx.commit()?;
        Ok(changed > 0)
    }

    pub fn add_dependency(&self, task_id: &str, depends_on_task_id: &str) -> Result<Option<Value>> {
        let mut conn = self.conn.lock();
        let Some(existing) = get_task_inner(&conn, task_id)? else {
            return Ok(None);
        };
        let mut deps: Vec<String> = existing["depends_on"]
            .as_array()
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .map(ToOwned::to_owned)
                    .collect()
            })
            .unwrap_or_default();
        if !deps.iter().any(|d| d == depends_on_task_id) {
            deps.push(depends_on_task_id.to_string());
            validate_dependencies(
                &conn,
                existing["goal_id"].as_str().unwrap_or(""),
                task_id,
                &deps,
            )?;
            let tx = conn.transaction()?;
            tx.execute(
                "UPDATE tasks SET depends_on = ?1, updated_at = ?2 WHERE id = ?3",
                params![deps.join(","), now_ms(), task_id],
            )?;
            log_event(
                &tx,
                task_id,
                "dependency_added",
                &json!({ "depends_on": depends_on_task_id }),
            )?;
            tx.commit()?;
        }
        get_task_inner(&conn, task_id)
    }

    pub fn remove_dependency(
        &self,
        task_id: &str,
        depends_on_task_id: &str,
    ) -> Result<Option<Value>> {
        let mut conn = self.conn.lock();
        let Some(existing) = get_task_inner(&conn, task_id)? else {
            return Ok(None);
        };
        let deps: Vec<String> = existing["depends_on"]
            .as_array()
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .filter(|d| *d != depends_on_task_id)
                    .map(ToOwned::to_owned)
                    .collect()
            })
            .unwrap_or_default();
        let tx = conn.transaction()?;
        tx.execute(
            "UPDATE tasks SET depends_on = ?1, updated_at = ?2 WHERE id = ?3",
            params![deps.join(","), now_ms(), task_id],
        )?;
        log_event(
            &tx,
            task_id,
            "dependency_removed",
            &json!({ "depends_on": depends_on_task_id }),
        )?;
        tx.commit()?;
        get_task_inner(&conn, task_id)
    }

    pub fn get_ready_tasks(&self, goal_id: &str) -> Result<Vec<Value>> {
        let tasks = self.get_tasks_for_goal(goal_id)?;
        Ok(filter_ready_tasks(&tasks))
    }

    pub fn get_full_state(&self, goal_id: &str) -> Result<Value> {
        let conn = self.conn.lock();
        let Some(goal) = get_goal_inner(&conn, goal_id)? else {
            return Err(CoreError::NotFound("Goal not found".into()));
        };
        let tasks = get_tasks_for_goal_inner(&conn, goal_id)?;
        let ready = filter_ready_tasks(&tasks);
        let ready_ids: Vec<&str> = ready.iter().filter_map(|t| t["id"].as_str()).collect();
        let events = get_goal_history_inner(&conn, goal_id)?;
        Ok(json!({
            "goal": goal,
            "tasks": tasks,
            "events": events,
            "ready_tasks": ready_ids,
        }))
    }

    pub fn get_active_goals_json(&self, _filter_upcoming: bool) -> Result<Value> {
        let conn = self.conn.lock();
        let goals = get_active_goals_inner(&conn)?;
        let mut result = Vec::with_capacity(goals.len());
        for g in goals {
            let gid = g["id"].as_str().unwrap_or("");
            let tasks = get_tasks_for_goal_inner(&conn, gid)?;
            let done_count = tasks
                .iter()
                .filter(|t| t["status"].as_str() == Some("confirmed"))
                .count();
            let completed = completed_ids(&tasks);
            // Prefer a step that unlocks more work when urgency and priority tie.
            let mut unlocks = HashMap::new();
            for task in tasks.iter().filter(|t| t["status"] == "planned") {
                let mut waiting = task["depends_on"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(Value::as_str)
                    .filter(|d| !completed.contains(d));
                if let (Some(only), None) = (waiting.next(), waiting.next()) {
                    *unlocks.entry(only).or_insert(0usize) += 1;
                }
            }
            let visible_tasks: Vec<Value> = tasks
                .iter()
                .map(|t| {
                    json!({
                        "id": t["id"],
                        "title": t["title"],
                        "status": t["status"],
                        "priority": t["priority"],
                        "blocked": !unblocked(t, &completed),
                        "unlocks": unlocks.get(t["id"].as_str().unwrap_or("")).copied().unwrap_or(0),
                        "next_action_at": action_at(t,&completed),
                        "updated_at": t["updated_at"],
                        "retry_count": t["retry_count"],
                        "repeat_interval_seconds": t["repeat_interval_seconds"],
                        "trigger_at": t["trigger_at"],
                    })
                })
                .collect();
            let user_status = g["metadata"]
                .get("user_status")
                .and_then(Value::as_str)
                .unwrap_or("");
            result.push(json!({
                "id": g["id"],
                "title": g["title"],
                "description": g["description"],
                "status": g["status"],
                "created_at": g["created_at"],
                "deadline": g["deadline"],
                "user_status": user_status,
                "task_count": tasks.len(),
                "tasks_done": done_count,
                "tasks_remaining": tasks.len().saturating_sub(done_count),
                "tasks": visible_tasks,
            }));
        }
        Ok(json!({ "goals": result, "count": result.len() }))
    }

    pub fn migrate_goal(&self, goal_data: &Value, tasks_data: &[Value]) -> Result<Value> {
        let goal_id = goal_data
            .get("id")
            .and_then(Value::as_str)
            .ok_or_else(|| CoreError::Validation("Goal id is required".into()))?;
        let now = now_ms();
        let mut conn = self.conn.lock();
        let tx = conn.transaction()?;
        let meta = goal_data
            .get("metadata")
            .cloned()
            .unwrap_or_else(|| json!({}));
        tx.execute(
            "INSERT OR REPLACE INTO goals
             (id, title, description, status, created_at, deadline, completed_at, metadata)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
            params![
                goal_id,
                goal_data.get("title").and_then(Value::as_str).unwrap_or(""),
                goal_data
                    .get("description")
                    .and_then(Value::as_str)
                    .unwrap_or(""),
                goal_data
                    .get("status")
                    .and_then(Value::as_str)
                    .unwrap_or("active"),
                goal_data
                    .get("created_at")
                    .and_then(Value::as_i64)
                    .unwrap_or(now),
                goal_data
                    .get("deadline")
                    .and_then(Value::as_i64)
                    .unwrap_or(0),
                goal_data
                    .get("completed_at")
                    .and_then(Value::as_i64)
                    .unwrap_or(0),
                serde_json::to_string(&meta)?,
            ],
        )?;
        for t in tasks_data {
            let tid = t
                .get("id")
                .and_then(Value::as_str)
                .ok_or_else(|| CoreError::Validation("Task id is required".into()))?;
            let deps_str = match t.get("depends_on") {
                Some(Value::Array(arr)) => arr
                    .iter()
                    .filter_map(Value::as_str)
                    .collect::<Vec<_>>()
                    .join(","),
                Some(Value::String(s)) => s.clone(),
                _ => String::new(),
            };
            tx.execute(
                "INSERT OR REPLACE INTO tasks
                 (id, goal_id, title, description, status, priority, order_index,
                  depends_on, check_after_seconds, repeat_interval_seconds,
                  notified_at, checked_at, retry_count, max_retries, user_response,
                  trigger_at, created_at, updated_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18)",
                params![
                    tid,
                    goal_id,
                    t.get("title").and_then(Value::as_str).unwrap_or(""),
                    t.get("description").and_then(Value::as_str).unwrap_or(""),
                    t.get("status").and_then(Value::as_str).unwrap_or("planned"),
                    t.get("priority").and_then(Value::as_str).unwrap_or("normal"),
                    t.get("order_index").and_then(Value::as_i64).unwrap_or(0),
                    deps_str,
                    t.get("check_after_seconds").and_then(Value::as_i64).unwrap_or(300),
                    t.get("repeat_interval_seconds").and_then(Value::as_i64).unwrap_or(0),
                    t.get("notified_at").and_then(Value::as_i64).unwrap_or(0),
                    t.get("checked_at").and_then(Value::as_i64).unwrap_or(0),
                    t.get("retry_count").and_then(Value::as_i64).unwrap_or(0),
                    t.get("max_retries").and_then(Value::as_i64).unwrap_or(3),
                    t.get("user_response").and_then(Value::as_str).unwrap_or(""),
                    t.get("trigger_at").and_then(Value::as_str).unwrap_or(""),
                    t.get("created_at").and_then(Value::as_i64).unwrap_or(now),
                    t.get("updated_at").and_then(Value::as_i64).unwrap_or(now),
                ],
            )?;
        }
        tx.commit()?;
        Ok(json!({ "success": true, "goal_id": goal_id }))
    }
}

fn row_to_goal(row: &Row<'_>) -> rusqlite::Result<Value> {
    let raw_meta: String = row.get(7)?;
    let meta: Value = serde_json::from_str(&raw_meta).unwrap_or_else(|_| json!({}));
    Ok(json!({
        "id": row.get::<_, String>(0)?,
        "title": row.get::<_, String>(1)?,
        "description": row.get::<_, String>(2)?,
        "status": row.get::<_, String>(3)?,
        "created_at": row.get::<_, i64>(4)?,
        "deadline": row.get::<_, i64>(5)?,
        "completed_at": row.get::<_, i64>(6)?,
        "metadata": meta,
    }))
}

fn row_to_task(row: &Row<'_>) -> rusqlite::Result<Value> {
    let deps_raw: String = row.get(7)?;
    let deps: Vec<&str> = deps_raw
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect();
    Ok(json!({
        "id": row.get::<_, String>(0)?,
        "goal_id": row.get::<_, String>(1)?,
        "title": row.get::<_, String>(2)?,
        "description": row.get::<_, String>(3)?,
        "status": row.get::<_, String>(4)?,
        "priority": row.get::<_, String>(5)?,
        "order_index": row.get::<_, i64>(6)?,
        "depends_on": deps,
        "check_after_seconds": row.get::<_, i64>(8)?,
        "repeat_interval_seconds": row.get::<_, i64>(9)?,
        "notified_at": row.get::<_, i64>(10)?,
        "checked_at": row.get::<_, i64>(11)?,
        "retry_count": row.get::<_, i64>(12)?,
        "max_retries": row.get::<_, i64>(13)?,
        "user_response": row.get::<_, String>(14)?,
        "trigger_at": row.get::<_, String>(15)?,
        "created_at": row.get::<_, i64>(16)?,
        "updated_at": row.get::<_, i64>(17)?,
    }))
}

fn get_goal_inner(conn: &Connection, goal_id: &str) -> Result<Option<Value>> {
    Ok(conn
        .query_row(
            "SELECT id, title, description, status, created_at, deadline, completed_at, metadata
             FROM goals WHERE id = ?1",
            params![goal_id],
            row_to_goal,
        )
        .optional()?)
}

fn get_active_goals_inner(conn: &Connection) -> Result<Vec<Value>> {
    let mut stmt = conn.prepare_cached(
        "SELECT id, title, description, status, created_at, deadline, completed_at, metadata
         FROM goals WHERE status = 'active' ORDER BY created_at ASC",
    )?;
    let rows = stmt.query_map([], row_to_goal)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r?);
    }
    Ok(out)
}

fn get_task_inner(conn: &Connection, task_id: &str) -> Result<Option<Value>> {
    Ok(conn
        .query_row(
            "SELECT id, goal_id, title, description, status, priority, order_index,
                    depends_on, check_after_seconds, repeat_interval_seconds,
                    notified_at, checked_at, retry_count, max_retries, user_response,
                    trigger_at, created_at, updated_at
             FROM tasks WHERE id = ?1",
            params![task_id],
            row_to_task,
        )
        .optional()?)
}

fn get_tasks_for_goal_inner(conn: &Connection, goal_id: &str) -> Result<Vec<Value>> {
    let mut stmt = conn.prepare_cached(
        "SELECT id, goal_id, title, description, status, priority, order_index,
                depends_on, check_after_seconds, repeat_interval_seconds,
                notified_at, checked_at, retry_count, max_retries, user_response,
                trigger_at, created_at, updated_at
         FROM tasks WHERE goal_id = ?1 ORDER BY order_index ASC",
    )?;
    let rows = stmt.query_map(params![goal_id], row_to_task)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r?);
    }
    Ok(out)
}

fn get_goal_history_inner(conn: &Connection, goal_id: &str) -> Result<Vec<Value>> {
    let mut stmt = conn.prepare_cached(
        "SELECT e.id, e.task_id, e.event_type, e.event_data, e.timestamp
        FROM task_events e JOIN tasks t ON t.id=e.task_id WHERE t.goal_id=?1
        ORDER BY e.timestamp DESC,e.id DESC LIMIT 50",
    )?;
    let rows = stmt.query_map([goal_id], |row| {
        let raw: String = row.get(3)?;
        let data: Value = serde_json::from_str(&raw).unwrap_or_else(|_| json!({}));
        Ok(json!({
            "id": row.get::<_, i64>(0)?,
            "task_id": row.get::<_, String>(1)?,
            "event_type": row.get::<_, String>(2)?,
            "event_data": data,
            "timestamp": row.get::<_, i64>(4)?,
        }))
    })?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r?);
    }
    out.reverse();
    Ok(out)
}

fn next_order_index(conn: &Connection, goal_id: &str) -> Result<i64> {
    let max_idx: Option<i64> = conn.query_row(
        "SELECT MAX(order_index) FROM tasks WHERE goal_id = ?1",
        params![goal_id],
        |r| r.get(0),
    )?;
    Ok(max_idx.map(|m| m + 1).unwrap_or(0))
}

fn log_event(conn: &Connection, task_id: &str, event_type: &str, data: &Value) -> Result<()> {
    conn.execute(
        "INSERT INTO task_events (task_id, event_type, event_data, timestamp) VALUES (?1, ?2, ?3, ?4)",
        params![task_id, event_type, serde_json::to_string(data)?, now_ms()],
    )?;
    Ok(())
}

fn completed_ids(tasks: &[Value]) -> HashSet<&str> {
    tasks
        .iter()
        .filter(|t| matches!(t["status"].as_str(), Some("confirmed" | "skipped")))
        .filter_map(|t| t["id"].as_str())
        .collect()
}

fn unblocked(task: &Value, done: &HashSet<&str>) -> bool {
    task["depends_on"]
        .as_array()
        .is_none_or(|deps| deps.iter().all(|d| done.contains(d.as_str().unwrap_or(""))))
}

fn filter_ready_tasks(tasks: &[Value]) -> Vec<Value> {
    let done = completed_ids(tasks);
    tasks
        .iter()
        .filter(|t| t["status"] == "planned" && unblocked(t, &done))
        .cloned()
        .collect()
}

fn action_at(t: &Value, done: &HashSet<&str>) -> Option<i64> {
    if !unblocked(t, done) {
        return None;
    }
    let delay = t["check_after_seconds"].as_i64()?.clamp(0, 315360000) * 1000;
    match t["status"].as_str()? {
        "planned" => {
            let trigger = t["trigger_at"].as_str()?;
            if !trigger.is_empty() {
                return super::parse_iso_to_ms(trigger);
            }
            Some(
                t["created_at"]
                    .as_i64()?
                    .max(t["notified_at"].as_i64()?)
                    .saturating_add(delay),
            )
        }
        "notified" | "checking" => {
            let retry = t["retry_count"].as_i64()?.max(0);
            if retry >= t["max_retries"].as_i64()?.min(10) {
                return None;
            }
            let last = t["notified_at"].as_i64()?.max(t["checked_at"].as_i64()?);
            Some(last.saturating_add(delay.max(600000) * (1 << retry.min(4))))
        }
        _ => None,
    }
}

// Skip missed occurrences in one operation while preserving an explicit schedule's phase.
fn compute_next_trigger(current: &str, seconds: i64, now: i64) -> String {
    let interval = seconds.clamp(1, 315360000) * 1000;
    let base = super::parse_iso_to_ms(current).unwrap_or(now);
    let periods = now.saturating_sub(base).max(0) / interval + 1;
    DateTime::<Utc>::from_timestamp_millis(base.saturating_add(periods.saturating_mul(interval)))
        .unwrap_or_else(Utc::now)
        .to_rfc3339()
}
