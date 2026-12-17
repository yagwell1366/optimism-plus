use std::collections::HashMap;

use serde_json::{json, Value};
use url::form_urlencoded;

use crate::agent::{process_message_sync, ChatRequest};
use crate::config::{validate_endpoint_base, ProviderId};
use crate::error::{CoreError, Result};
use crate::llm::catalog::ModelKind;
use crate::memory::lifecycle::run_maintenance;
use crate::runtime::AssistantRuntime;

/// Dispatches all local in-process REST-style operations cleanly with zero HTTP sockets.
pub fn dispatch(
    runtime: &AssistantRuntime,
    method: &str,
    raw_path: &str,
    body: &str,
) -> Result<Value> {
    let (path, query_str) = match raw_path.split_once('?') {
        Some((p, q)) => (p, q),
        None => (raw_path, ""),
    };
    let query: HashMap<String, String> = form_urlencoded::parse(query_str.as_bytes())
        .into_owned()
        .collect();
    let payload: Value = if body.trim().is_empty() {
        json!({})
    } else {
        serde_json::from_str(body)?
    };

    let segments: Vec<&str> = path.split('/').filter(|s| !s.is_empty()).collect();

    match (method, segments.as_slice()) {
        // ─── Model & Chat ───
        ("POST", ["v2", "chat"]) => {
            let req: ChatRequest = serde_json::from_value(payload)?;
            let deps = runtime.agent_deps();
            process_message_sync(&deps, req, None)
        }
        ("POST", ["v2", "models"]) => {
            let provider = ProviderId::parse(
                payload
                    .get("provider")
                    .and_then(Value::as_str)
                    .ok_or_else(|| CoreError::Validation("provider is required".into()))?,
            )?;
            let api_key = payload.get("api_key").and_then(Value::as_str).unwrap_or("");
            let kind = ModelKind::parse(
                payload
                    .get("kind")
                    .and_then(Value::as_str)
                    .unwrap_or("chat"),
            )?;
            let raw_base = payload
                .get("device_base")
                .and_then(Value::as_str)
                .unwrap_or("");
            let base_url = if raw_base.trim().is_empty() {
                provider.default_base_url().to_string()
            } else {
                validate_endpoint_base(raw_base)?
            };
            runtime.catalog.fetch_models(
                runtime.transport.as_ref(),
                provider,
                &base_url,
                api_key,
                kind,
            )
        }

        // ─── Goals & Tasks ───
        ("GET", ["goals"]) => {
            let mut snapshot = runtime.goals.get_active_goals_json(false)?;
            for goal in snapshot["goals"].as_array_mut().into_iter().flatten() {
                goal["paused"] = json!(runtime
                    .scheduler
                    .paused(goal["id"].as_str().unwrap_or(""))?);
            }
            Ok(snapshot)
        }
        ("POST", ["goals", id, "check_ins"]) => {
            match payload["paused"].as_bool() {
                Some(true) => runtime.scheduler.pause_goal(id)?,
                Some(false) => runtime.scheduler.resume_goal(id)?,
                None => return Err(CoreError::Validation("paused is required".into())),
            }
            Ok(json!({"success":true}))
        }
        ("POST", ["goals", gid, "tasks", id, "action"]) => {
            let task = runtime.goals.apply_action(
                gid,
                id,
                payload["revision"].as_i64().unwrap_or(-1),
                payload["action"].as_str().unwrap_or(""),
            )?;
            Ok(json!({"accepted":task.is_some()}))
        }
        ("POST", ["device", "outreach"]) => {
            let gid = payload["goal"].as_str().unwrap_or("");
            if runtime.scheduler.paused(gid)? {
                return Ok(json!({"accepted":false}));
            }
            let mut revision = Value::Null;
            let accepted = if let Some(id) = payload["task_id"].as_str() {
                runtime
                    .goals
                    .record_outreach(gid, id, payload["revision"].as_i64().unwrap_or(-1))?
                    .inspect(|task| revision = task["updated_at"].clone())
                    .is_some()
            } else {
                let state = runtime.goals.get_full_state(gid)?;
                state["goal"]["status"] == "active" && state["tasks"] == json!([])
            };
            if accepted {
                runtime.scheduler.defer("outreach", 600)?;
            }
            Ok(json!({"accepted":accepted,"revision":revision}))
        }
        ("POST", ["goals"]) => {
            let title = payload
                .get("title")
                .and_then(Value::as_str)
                .ok_or_else(|| CoreError::Validation("title is required".into()))?;
            let description = payload
                .get("description")
                .and_then(Value::as_str)
                .unwrap_or("");
            let deadline = payload.get("deadline").and_then(Value::as_i64).unwrap_or(0);
            runtime
                .goals
                .create_goal(title, description, deadline, None)
        }
        ("POST", ["goals", "migrate"]) => {
            let goal = payload.get("goal").cloned().unwrap_or_else(|| json!({}));
            let tasks = payload
                .get("tasks")
                .and_then(Value::as_array)
                .cloned()
                .unwrap_or_default();
            runtime.goals.migrate_goal(&goal, &tasks)
        }
        ("GET", ["goals", goal_id]) => runtime.goals.get_full_state(goal_id),
        ("PUT", ["goals", goal_id]) => {
            if let Some(st) = payload.get("status").and_then(Value::as_str) {
                runtime.goals.update_goal_status(goal_id, st)?;
            }
            runtime
                .goals
                .update_goal(
                    goal_id,
                    payload.get("title").and_then(Value::as_str),
                    payload.get("description").and_then(Value::as_str),
                    payload.get("deadline").and_then(Value::as_i64),
                    None,
                )?
                .ok_or_else(|| CoreError::NotFound("Goal not found".into()))
        }
        ("DELETE", ["goals", goal_id]) => {
            if !runtime.goals.delete_goal(goal_id)? {
                return Err(CoreError::NotFound("Goal not found".into()));
            }
            Ok(json!({ "success": true }))
        }
        ("POST", ["goals", goal_id, "tasks"]) => {
            let title = payload
                .get("title")
                .and_then(Value::as_str)
                .ok_or_else(|| CoreError::Validation("title is required".into()))?;
            let deps: Vec<String> = payload
                .get("depends_on")
                .and_then(Value::as_array)
                .map(|a| {
                    a.iter()
                        .filter_map(Value::as_str)
                        .map(ToOwned::to_owned)
                        .collect()
                })
                .unwrap_or_default();
            runtime
                .goals
                .add_task(
                    goal_id,
                    title,
                    payload
                        .get("description")
                        .and_then(Value::as_str)
                        .unwrap_or(""),
                    payload
                        .get("priority")
                        .and_then(Value::as_str)
                        .unwrap_or("normal"),
                    payload
                        .get("check_after_seconds")
                        .and_then(Value::as_i64)
                        .unwrap_or(300),
                    &deps,
                    None,
                    payload
                        .get("repeat_interval_seconds")
                        .and_then(Value::as_i64)
                        .unwrap_or(0),
                    payload
                        .get("trigger_at")
                        .and_then(Value::as_str)
                        .unwrap_or(""),
                )?
                .ok_or_else(|| CoreError::NotFound("Goal not found".into()))
        }
        ("PUT", ["goals", goal_id, "tasks", task_id]) => {
            let Some(existing) = runtime.goals.get_task(task_id)? else {
                return Err(CoreError::NotFound("Task not found".into()));
            };
            if existing["goal_id"].as_str() != Some(*goal_id) {
                return Err(CoreError::NotFound("Task not found".into()));
            }
            if payload.get("status").is_some_and(|v| !v.is_null())
                || payload.get("user_response").is_some_and(|v| !v.is_null())
            {
                let status = payload
                    .get("status")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .unwrap_or("planned");
                runtime.goals.update_task_status(
                    task_id,
                    status,
                    payload.get("user_response").and_then(Value::as_str),
                )?;
            }
            runtime
                .goals
                .update_task(
                    task_id,
                    payload.get("title").and_then(Value::as_str),
                    payload.get("description").and_then(Value::as_str),
                    payload.get("priority").and_then(Value::as_str),
                    payload.get("check_after_seconds").and_then(Value::as_i64),
                    payload.get("max_retries").and_then(Value::as_i64),
                    payload
                        .get("repeat_interval_seconds")
                        .and_then(Value::as_i64),
                    payload.get("order_index").and_then(Value::as_i64),
                    payload.get("trigger_at").and_then(Value::as_str),
                )?
                .ok_or_else(|| CoreError::NotFound("Task not found".into()))
        }
        ("DELETE", ["goals", goal_id, "tasks", task_id]) => {
            let Some(existing) = runtime.goals.get_task(task_id)? else {
                return Err(CoreError::NotFound("Task not found".into()));
            };
            if existing["goal_id"].as_str() != Some(*goal_id)
                || !runtime.goals.remove_task(task_id)?
            {
                return Err(CoreError::NotFound("Task not found".into()));
            }
            Ok(json!({ "success": true }))
        }

        // ─── Notes ───
        ("GET", ["notes"]) => runtime.sessions.list_notes(),
        ("POST", ["notes"]) => {
            let content = payload.get("content").and_then(Value::as_str).unwrap_or("");
            let tags: Vec<String> = payload
                .get("tags")
                .and_then(Value::as_array)
                .map(|a| {
                    a.iter()
                        .filter_map(Value::as_str)
                        .map(ToOwned::to_owned)
                        .collect()
                })
                .unwrap_or_default();
            let tags_ref = if tags.is_empty() {
                None
            } else {
                Some(tags.as_slice())
            };
            runtime.sessions.create_note(
                content,
                payload.get("expires_in").and_then(Value::as_str),
                tags_ref,
            )
        }
        ("PUT", ["notes", note_id]) => runtime.sessions.update_note(
            note_id,
            payload.get("content").and_then(Value::as_str),
            payload.get("expires_in").and_then(Value::as_str),
        ),
        ("DELETE", ["notes", note_id]) => runtime.sessions.delete_note(note_id),

        // ─── Sessions ───
        ("GET", ["sessions"]) => runtime.sessions.list_sessions(),
        ("POST", ["sessions"]) => runtime
            .sessions
            .create_session(payload.get("title").and_then(Value::as_str)),
        ("GET", ["sessions", session_id]) => runtime.sessions.get_session(session_id),
        ("PUT", ["sessions", session_id]) => runtime.sessions.update_session(
            session_id,
            payload.get("title").and_then(Value::as_str),
            payload.get("updated_at").and_then(Value::as_i64),
        ),
        ("POST", ["sessions", session_id, "messages"]) => {
            let messages = payload
                .get("messages")
                .and_then(Value::as_array)
                .cloned()
                .unwrap_or_default();
            runtime.sessions.append_messages(session_id, &messages)
        }
        ("DELETE", ["sessions", session_id]) => runtime.sessions.delete_session(session_id),

        // ─── Skills & Proposals ───
        ("GET", ["skills"]) => Ok(json!({ "skills": runtime.skills.list_skills(false)? })),
        ("POST", ["skills"]) => runtime.skills.create_skill(
            payload
                .get("title")
                .and_then(Value::as_str)
                .ok_or_else(|| CoreError::Validation("title is required".into()))?,
            payload
                .get("description")
                .and_then(Value::as_str)
                .ok_or_else(|| CoreError::Validation("description is required".into()))?,
            payload
                .get("instructions")
                .and_then(Value::as_str)
                .ok_or_else(|| CoreError::Validation("instructions is required".into()))?,
            payload
                .get("enabled")
                .and_then(Value::as_bool)
                .unwrap_or(true),
        ),
        ("GET", ["skills", skill_id]) => runtime.skills.get_skill(skill_id),
        ("PUT", ["skills", skill_id]) => runtime.skills.update_skill(
            skill_id,
            payload.get("title").and_then(Value::as_str),
            payload.get("description").and_then(Value::as_str),
            payload.get("instructions").and_then(Value::as_str),
            payload.get("enabled").and_then(Value::as_bool),
        ),
        ("DELETE", ["skills", skill_id]) => {
            runtime.skills.delete_skill(skill_id)?;
            Ok(json!({ "status": "ok" }))
        }
        ("GET", ["skill-proposals"]) => Ok(json!({
            "proposals": runtime.skills.list_proposals(query.get("status").map(String::as_str))?
        })),
        ("GET", ["skill-proposals", proposal_id]) => runtime.skills.get_proposal(proposal_id),
        ("PUT", ["skill-proposals", proposal_id]) => runtime.skills.update_proposal(
            proposal_id,
            payload.get("proposed_title").and_then(Value::as_str),
            payload.get("proposed_description").and_then(Value::as_str),
            payload.get("proposed_instructions").and_then(Value::as_str),
            payload.get("reason").and_then(Value::as_str),
            payload.get("base_updated_at").and_then(Value::as_i64),
        ),
        ("POST", ["skill-proposals", proposal_id, "approve"]) => {
            let skill = runtime.skills.approve_proposal(proposal_id)?;
            Ok(json!({ "status": "approved", "skill": skill }))
        }
        ("POST", ["skill-proposals", proposal_id, "reject"]) => {
            let proposal = runtime.skills.reject_proposal(proposal_id)?;
            Ok(json!({ "status": "rejected", "proposal": proposal }))
        }

        // ─── Scheduler, Memory Inspection & Maintenance ───
        ("POST", ["device", "next_wake"]) => {
            let secs = payload
                .get("next_wake_seconds")
                .and_then(Value::as_i64)
                .ok_or_else(|| CoreError::Validation("next_wake_seconds is required".into()))?;
            if let Some(id) = payload["goal_id"].as_str().filter(|s| !s.is_empty()) {
                if runtime.goals.get_goal(id)?.is_none() {
                    return Err(CoreError::NotFound("Goal not found".into()));
                }
                runtime.scheduler.defer(id, secs)?;
            } else {
                runtime.scheduler.record_next_wake(secs)?;
            }
            Ok(json!({ "success": true }))
        }
        ("GET", ["memories", "profile"]) => {
            let (profile, updated_at) = runtime.sessions.get_stored_profile()?;
            Ok(json!({ "profile": profile, "updated_at": updated_at }))
        }
        ("GET", ["memories", "sections"]) => runtime.memory.section_counts(),
        ("POST", ["memories", "remember"]) => {
            let content = payload.get("content").and_then(Value::as_str).unwrap_or("");
            let section = payload
                .get("section")
                .and_then(Value::as_str)
                .unwrap_or("who");
            let tags: Vec<String> = payload
                .get("tags")
                .and_then(Value::as_array)
                .map(|a| {
                    a.iter()
                        .filter_map(Value::as_str)
                        .map(ToOwned::to_owned)
                        .collect()
                })
                .unwrap_or_default();
            let source = payload
                .get("source")
                .and_then(Value::as_str)
                .unwrap_or("explicit");
            runtime
                .memory
                .add_fact(content, section, &tags, source, None)
        }
        ("POST", ["memories", "context"]) => {
            let q = payload.get("query").and_then(Value::as_str).unwrap_or("");
            let top_k = payload.get("top_k").and_then(Value::as_u64).unwrap_or(10) as usize;
            Ok(runtime.memory.context_search(q, top_k))
        }
        ("POST", ["memories", "recall"]) => {
            if !runtime.memory.has_embedder() {
                return Ok(json!({
                    "error": "Use the automatically supplied context or browse a section."
                }));
            }
            let q = payload.get("query").and_then(Value::as_str).unwrap_or("");
            let top_k = payload.get("top_k").and_then(Value::as_u64).unwrap_or(5) as usize;
            let tags: Vec<String> = payload
                .get("tags")
                .and_then(Value::as_array)
                .map(|a| {
                    a.iter()
                        .filter_map(Value::as_str)
                        .map(ToOwned::to_owned)
                        .collect()
                })
                .unwrap_or_default();
            let res = runtime.memory.search(
                q,
                payload.get("section").and_then(Value::as_str),
                &tags,
                top_k,
            )?;
            runtime.memory.touch_access(&res);
            Ok(json!({ "results": res }))
        }
        ("PUT", ["memories", memory_id]) => {
            let new_content = payload.get("content").and_then(Value::as_str).unwrap_or("");
            runtime.memory.update_content(memory_id, new_content)
        }
        ("DELETE", ["memories", memory_id]) => runtime.memory.delete_fact(memory_id),
        ("POST", ["lifecycle", "run"]) => Ok(run_maintenance(
            &runtime.memory,
            runtime.transport.as_ref(),
            None,
        )),

        _ => Err(CoreError::Validation("Unknown device operation".into())),
    }
}
