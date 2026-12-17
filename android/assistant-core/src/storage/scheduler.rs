use std::collections::{HashMap, HashSet};
use std::path::Path;

use parking_lot::Mutex;
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde_json::{json, Value};

use crate::config::{GOAL_THROTTLE_MS, HEARTBEAT_INTERVAL_MS};
use crate::error::Result;
use crate::storage::goals::GoalsStore;
use crate::storage::{now_ms, open_sqlite};

/// Manages `scheduler.db`: paused goals, proactive check-in alarms, and global `next_wake`.
pub struct SchedulerStore {
    conn: Mutex<Connection>,
}

impl SchedulerStore {
    pub fn open(path: &Path) -> Result<Self> {
        let conn = open_sqlite(path, false)?;
        let default_heartbeat = now_ms() + HEARTBEAT_INTERVAL_MS;
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS next_wake (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                next_wake_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS paused(id TEXT PRIMARY KEY);
            CREATE TABLE IF NOT EXISTS alarms(id TEXT PRIMARY KEY, due INTEGER);",
        )?;
        conn.execute(
            "INSERT OR IGNORE INTO alarms VALUES ('heartbeat', ?1)",
            params![default_heartbeat],
        )?;
        Ok(Self {
            conn: Mutex::new(conn),
        })
    }

    pub fn record_next_wake(&self, next_wake_seconds: i64) -> Result<()> {
        let wake_at = now_ms() + next_wake_seconds.clamp(0, 604800) * 1000;
        let conn = self.conn.lock();
        conn.execute(
            "INSERT OR REPLACE INTO next_wake (id, next_wake_at) VALUES (1, ?1)",
            params![wake_at],
        )?;
        Ok(())
    }

    pub fn clear_next_wake(&self) -> Result<()> {
        let conn = self.conn.lock();
        conn.execute("DELETE FROM next_wake WHERE id = 1", [])?;
        Ok(())
    }

    pub fn pause_goal(&self, goal_id: &str) -> Result<()> {
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO paused VALUES (?1) ON CONFLICT DO NOTHING",
            params![goal_id],
        )?;
        Ok(())
    }

    pub fn resume_goal(&self, goal_id: &str) -> Result<()> {
        let conn = self.conn.lock();
        conn.execute("DELETE FROM paused WHERE id = ?1", params![goal_id])?;
        Ok(())
    }

    pub fn paused(&self, id: &str) -> Result<bool> {
        Ok(self.conn.lock().query_row(
            "SELECT EXISTS(SELECT 1 FROM paused WHERE id=?1)",
            [id],
            |r| r.get(0),
        )?)
    }

    pub fn defer(&self, id: &str, seconds: i64) -> Result<()> {
        self.conn.lock().execute(
            "INSERT OR REPLACE INTO alarms(id,due) VALUES(?1,?2)",
            params![id, now_ms() + seconds.clamp(60, 604800) * 1000],
        )?;
        Ok(())
    }

    pub fn plan(&self, goals: &GoalsStore, claim: bool) -> Result<Value> {
        self.plan_at(goals, claim, now_ms())
    }

    pub(crate) fn plan_at(&self, goals: &GoalsStore, claim: bool, now: i64) -> Result<Value> {
        let snapshot = goals.get_active_goals_json(false)?;
        let mut conn = self.conn.lock();
        let tx = conn.transaction_with_behavior(if claim {
            TransactionBehavior::Immediate
        } else {
            TransactionBehavior::Deferred
        })?;
        let legacy_wake: i64 = tx
            .query_row("SELECT next_wake_at FROM next_wake WHERE id=1", [], |r| {
                r.get(0)
            })
            .optional()?
            .unwrap_or(0);
        let paused: HashSet<String> = tx
            .prepare_cached("SELECT id FROM paused")?
            .query_map([], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        let alarms: HashMap<String, i64> = tx
            .prepare_cached("SELECT id,due FROM alarms")?
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<rusqlite::Result<_>>()?;
        let alarm = |id: &str| alarms.get(id).copied().unwrap_or(0);
        let mut heartbeat = alarm("heartbeat");
        let mut eligible = "";
        let mut selected = None;
        let mut timer = None::<i64>;
        for goal in snapshot["goals"].as_array().into_iter().flatten() {
            let gid = goal["id"].as_str().unwrap_or("");
            if paused.contains(gid) {
                continue;
            }
            let soft = alarm(gid).max(legacy_wake).max(alarm("outreach"));
            if goal["task_count"] == 0 && soft <= now && eligible.is_empty() {
                eligible = gid;
            }
            let deadline = goal["deadline"]
                .as_i64()
                .filter(|d| *d > 0)
                .unwrap_or(i64::MAX);
            for (index, t) in goal["tasks"].as_array().into_iter().flatten().enumerate() {
                let Some(mut due) = t["next_action_at"].as_i64() else {
                    continue;
                };
                let id = t["id"].as_str().unwrap_or("");
                let timed = t["status"] == "planned"
                    && t["trigger_at"].as_str().is_some_and(|s| !s.is_empty());
                let revision = t["updated_at"].as_i64().unwrap_or(0);
                let lease = format!("task:{id}:{revision}");
                if !timed {
                    due = due.max(soft);
                }
                due = due.max(alarm(&lease));
                if timed {
                    timer = Some(timer.unwrap_or(i64::MAX).min(due));
                }
                // Never move work before its due time. Rank only among currently eligible tasks.
                let priority = match t["priority"].as_str() {
                    Some("high") => 0,
                    Some("low") => 2,
                    _ => 1,
                };
                let rank = (
                    due.max(now),
                    !timed,
                    deadline > now.saturating_add(86400000),
                    priority,
                    deadline,
                    std::cmp::Reverse(t["unlocks"].as_u64().unwrap_or(0)),
                    due,
                    index,
                    id,
                );
                if selected
                    .as_ref()
                    .is_none_or(|(best, _, _, _, _, _)| rank < *best)
                {
                    selected = Some((rank, gid, t, lease, due, timed));
                }
            }
        }
        if heartbeat <= now && eligible.is_empty() {
            heartbeat = now + HEARTBEAT_INTERVAL_MS;
            if claim {
                tx.execute(
                    "INSERT OR REPLACE INTO alarms VALUES ('heartbeat',?1)",
                    [heartbeat],
                )?;
            }
        }
        let mut plan = json!({"goal":"","eligible":eligible,"ready":heartbeat<=now,"delay":(heartbeat-now).max(0),"reason":"heartbeat"});
        if let Some((_, gid, t, lease, due, timed)) =
            selected.filter(|(_, _, _, _, due, _)| *due <= heartbeat || *due <= now)
        {
            let reason = if timed {
                "scheduled"
            } else if t["status"] != "planned" {
                "follow_up"
            } else {
                "next_step"
            };
            plan = json!({"goal":gid,"task_id":t["id"],"revision":t["updated_at"],"title":t["title"],"reason":reason,"unlocks":t["unlocks"],"priority":t["priority"],
                "eligible":gid,"ready":due<=now,"delay":due.saturating_sub(now).max(0),"due_at":due});
            if claim && due <= now {
                tx.execute(
                    "INSERT OR REPLACE INTO alarms VALUES(?1,?2)",
                    params![lease, now + GOAL_THROTTLE_MS],
                )?;
                tx.execute(
                    "INSERT OR REPLACE INTO alarms VALUES(?1,?2)",
                    params![gid, now + GOAL_THROTTLE_MS],
                )?;
            }
        } else if claim && heartbeat <= now {
            tx.execute(
                "INSERT OR REPLACE INTO alarms VALUES('heartbeat',?1)",
                [now + HEARTBEAT_INTERVAL_MS],
            )?;
        }
        if claim {
            tx.execute(
                "DELETE FROM alarms WHERE due<=?1 AND id!='heartbeat'",
                [now],
            )?;
            tx.execute("DELETE FROM next_wake WHERE next_wake_at<=?1", [now])?;
        }
        if let Some(at) = timer {
            plan["timer_delay"] = json!(at.saturating_sub(now).max(0));
        }
        tx.commit()?;
        Ok(plan)
    }
}
