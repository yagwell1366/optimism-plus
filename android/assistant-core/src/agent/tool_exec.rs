use std::collections::HashMap;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, OnceLock};

use regex::Regex;
use serde_json::{json, Value};

use crate::config::LlmConfig;
use crate::llm::{check_cancelled, LlmTransport};
use crate::memory::profile::schedule_profile_refresh;
use crate::memory::MemoryEngine;
use crate::storage::goals::GoalsStore;
use crate::storage::parse_iso_to_ms;
use crate::storage::scheduler::SchedulerStore;
use crate::storage::sessions::SessionsStore;
use crate::storage::skills::SkillsStore;

pub fn is_local_tool(name: &str) -> bool {
    matches!(
        name,
        "recall"
            | "browse"
            | "remember"
            | "revise"
            | "delete"
            | "add_note"
            | "update_note"
            | "remove_note"
            | "list_notes"
            | "read_skill"
            | "propose_new_skill"
            | "propose_skill_edit"
            | "create_goal"
            | "update_goal"
            | "get_goal_state"
            | "manage_goal"
            | "add_task"
            | "update_task"
            | "update_task_status"
            | "remove_task"
            | "manage_dependency"
            | "stop_autonomous"
    )
}

pub fn normalize_tool_name(name: &str) -> String {
    static IDENT_RE: OnceLock<Regex> = OnceLock::new();
    let re = IDENT_RE.get_or_init(|| Regex::new(r"^([a-zA-Z_][a-zA-Z0-9_]*)").unwrap());
    let clean = re
        .captures(name)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str())
        .unwrap_or(name);

    let mapped = match clean {
        "create_goals" | "new_goal" | "add_goals" => "create_goal",
        "add_tasks" | "new_task" => "add_task",
        "update_goals" | "edit_goal" => "update_goal",
        "get_goal" | "goal_state" => "get_goal_state",
        "complete_goals" | "finish_goal" | "done_goal" | "complete_goal" | "abandon_goals"
        | "abandon_goal" | "cancel_goal" | "delete_goal" => "manage_goal",
        "stop_auto" | "disarm" | "stop_agent" => "stop_autonomous",
        "update_tasks" | "edit_task" | "reorder_tasks" | "reorder_task" => "update_task",
        "update_task_statuses" | "change_task_status" | "set_task_status" => "update_task_status",
        "remove_tasks" | "delete_task" => "remove_task",
        "add_dependencies" | "add_dependency" | "remove_dependencies" | "remove_dependency" => {
            "manage_dependency"
        }
        "get_time" | "current_time" | "time" => "get_current_time",
        "add_notes" | "save_note" | "create_note" => "add_note",
        "update_notes" | "edit_note" => "update_note",
        "remove_notes" | "delete_note" => "remove_note",
        "list_note" | "get_notes" => "list_notes",
        "search_memory" | "search_memories" | "query_memory" => "recall",
        "browse_memory" | "browse_memories" | "list_memories" | "list_memory" => "browse",
        "save_memory" | "store_memory" | "add_memory" => "remember",
        "update_memory" | "edit_memory" | "modify_memory" => "revise",
        "delete_memory" | "remove_memory" => "delete",
        other => other,
    };
    mapped.to_string()
}

pub fn parse_tool_arguments(raw: &str) -> Value {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return json!({});
    }
    if let Ok(v) = serde_json::from_str::<Value>(trimmed) {
        if v.is_object() {
            return v;
        }
    }
    let mut fixed = trimmed.to_string();
    if fixed.starts_with('\'') || fixed.starts_with('"') {
        fixed.remove(0);
    }
    if fixed.ends_with('\'') || fixed.ends_with('"') {
        fixed.pop();
    }
    fixed = fixed.replace('\'', "\"").trim_end_matches(',').to_string();
    if let Ok(v) = serde_json::from_str::<Value>(&fixed) {
        if v.is_object() {
            return v;
        }
    }
    static TRAILING_OBJ: OnceLock<Regex> = OnceLock::new();
    static TRAILING_ARR: OnceLock<Regex> = OnceLock::new();
    let obj_re = TRAILING_OBJ.get_or_init(|| Regex::new(r",\s*\}").unwrap());
    let arr_re = TRAILING_ARR.get_or_init(|| Regex::new(r",\s*\]").unwrap());
    let step1 = obj_re.replace_all(&fixed, "}");
    let fixed2 = arr_re.replace_all(&step1, "]");
    serde_json::from_str::<Value>(&fixed2)
        .ok()
        .filter(Value::is_object)
        .unwrap_or_else(|| json!({}))
}

pub struct ToolContext<'a> {
    pub memory: &'a Arc<MemoryEngine>,
    pub sessions: &'a Arc<SessionsStore>,
    pub goals: &'a Arc<GoalsStore>,
    pub skills: &'a Arc<SkillsStore>,
    pub scheduler: &'a Arc<SchedulerStore>,
    pub transport: &'a Arc<dyn LlmTransport>,
    pub llm_config: &'a LlmConfig,
    pub cancel: Option<&'a AtomicBool>,
}

pub fn execute_local_tool(
    ctx: &ToolContext<'_>,
    raw_name: &str,
    args: &Value,
    loaded_skill_versions: &mut HashMap<String, i64>,
) -> String {
    if check_cancelled(ctx.cancel).is_err() {
        return json!({ "error": "Cancelled" }).to_string();
    }
    let name = normalize_tool_name(raw_name);
    match execute_local_tool_inner(ctx, &name, args, loaded_skill_versions) {
        Ok(val) => val.to_string(),
        Err(err) => json!({ "error": err.to_string() }).to_string(),
    }
}

fn str_arg<'a>(args: &'a Value, key: &str) -> &'a str {
    args.get(key).and_then(Value::as_str).unwrap_or("")
}

fn opt_str_arg<'a>(args: &'a Value, key: &str) -> Option<&'a str> {
    args.get(key).and_then(Value::as_str)
}

fn opt_i64_arg(args: &Value, key: &str) -> Option<i64> {
    args.get(key).and_then(Value::as_i64)
}

fn string_vec_arg(args: &Value, key: &str) -> Vec<String> {
    args.get(key)
        .and_then(Value::as_array)
        .map(|a| {
            a.iter()
                .filter_map(Value::as_str)
                .map(ToOwned::to_owned)
                .collect()
        })
        .unwrap_or_default()
}

fn execute_local_tool_inner(
    ctx: &ToolContext<'_>,
    name: &str,
    args: &Value,
    loaded_skill_versions: &mut HashMap<String, i64>,
) -> crate::error::Result<Value> {
    match name {
        // ─── Skills ───
        "read_skill" => {
            let skill_id = str_arg(args, "skill_id");
            if skill_id.is_empty() {
                return Ok(json!({ "error": "read_skill requires 'skill_id'" }));
            }
            let skill = ctx.skills.get_skill(skill_id)?;
            if !skill["enabled"].as_bool().unwrap_or(false) {
                return Ok(json!({ "error": "That skill is no longer enabled" }));
            }
            if let Some(updated_at) = skill["updated_at"].as_i64() {
                loaded_skill_versions.insert(skill_id.to_string(), updated_at);
            }
            Ok(json!({
                "id": skill["id"],
                "title": skill["title"],
                "description": skill["description"],
                "instructions": skill["instructions"],
            }))
        }
        "propose_new_skill" => {
            let proposal = ctx.skills.create_proposal(
                "create",
                str_arg(args, "title"),
                str_arg(args, "description"),
                str_arg(args, "instructions"),
                str_arg(args, "reason"),
                None,
                None,
            )?;
            Ok(json!({
                "status": "pending",
                "proposal_id": proposal["id"],
                "message": "New-skill proposal saved for Android review. It is not active.",
            }))
        }
        "propose_skill_edit" => {
            let skill_id = str_arg(args, "skill_id");
            if skill_id.is_empty() {
                return Ok(json!({ "error": "propose_skill_edit requires 'skill_id'" }));
            }
            let Some(&base_updated_at) = loaded_skill_versions.get(skill_id) else {
                return Ok(
                    json!({ "error": "Call read_skill for this skill before proposing an edit" }),
                );
            };
            let current = ctx.skills.get_skill(skill_id)?;
            if current["updated_at"].as_i64() != Some(base_updated_at) {
                return Ok(json!({
                    "error": "The skill changed after it was read. Call read_skill again before proposing an edit."
                }));
            }
            let proposal = ctx.skills.create_proposal(
                "edit",
                str_arg(args, "proposed_title"),
                str_arg(args, "proposed_description"),
                str_arg(args, "proposed_instructions"),
                str_arg(args, "reason"),
                Some(skill_id),
                Some(base_updated_at),
            )?;
            Ok(json!({
                "status": "pending",
                "proposal_id": proposal["id"],
                "message": "Skill-edit proposal saved for Android review. The active skill is unchanged.",
            }))
        }

        // ─── Goals & Tasks ───
        "create_goal" => {
            let deadline = match str_arg(args, "deadline") {
                "" => 0,
                value => match parse_iso_to_ms(value) {
                    Some(time) => time,
                    None => return Ok(json!({"error":"Invalid goal deadline"})),
                },
            };
            let title = str_arg(args, "title").trim().to_lowercase();
            if let Some(existing) = ctx.goals.get_active_goals()?.iter().find(|g| {
                g["title"]
                    .as_str()
                    .is_some_and(|s| s.trim().to_lowercase() == title)
            }) {
                return Ok(
                    json!({"error":"Active goal already exists. Inspect it before editing.","goal_id":existing["id"]}),
                );
            }
            let goal = ctx.goals.create_plan(
                str_arg(args, "title"),
                str_arg(args, "description"),
                deadline,
                args.get("metadata"),
                args.get("tasks"),
            )?;
            Ok(json!({
                "success": true,
                "goal_id": goal["id"],
                "title": goal["title"],
                "status": goal["status"],
                "created_at": goal["created_at"],
                "task_ids": goal["task_ids"],
            }))
        }
        "update_goal" => {
            let goal_id = str_arg(args, "goal_id");
            if goal_id.is_empty() {
                return Ok(json!({ "error": "update_goal requires 'goal_id'" }));
            }
            let deadline = match opt_str_arg(args, "deadline") {
                None => None,
                Some("") => Some(0),
                Some(value) => match parse_iso_to_ms(value) {
                    Some(time) => Some(time),
                    None => return Ok(json!({"error":"Invalid goal deadline"})),
                },
            };
            let mut metadata = args.get("metadata").cloned();
            if let Some(user_status) = opt_str_arg(args, "user_status") {
                let mut meta_obj = match metadata {
                    Some(Value::Object(m)) => m,
                    _ => ctx
                        .goals
                        .get_goal(goal_id)?
                        .and_then(|g| g["metadata"].as_object().cloned())
                        .unwrap_or_default(),
                };
                meta_obj.insert("user_status".into(), json!(user_status));
                metadata = Some(Value::Object(meta_obj));
            }
            let Some(goal) = ctx.goals.update_goal(
                goal_id,
                opt_str_arg(args, "title"),
                opt_str_arg(args, "description"),
                deadline,
                metadata.as_ref(),
            )?
            else {
                return Ok(json!({ "error": format!("Goal not found: {goal_id}") }));
            };
            Ok(json!({
                "success": true,
                "goal_id": goal["id"],
                "title": goal["title"],
                "status": goal["status"],
            }))
        }
        "get_goal_state" => {
            let goal_id = str_arg(args, "goal_id");
            if !goal_id.is_empty() {
                match ctx.goals.get_full_state(goal_id) {
                    Ok(v) => Ok(v),
                    Err(_) => Ok(json!({ "error": "Goal not found" })),
                }
            } else {
                ctx.goals.get_active_goals_json(false)
            }
        }
        "manage_goal" => {
            let goal_id = str_arg(args, "goal_id");
            let action = str_arg(args, "action");
            if goal_id.is_empty() || action.is_empty() {
                return Ok(json!({ "error": "manage_goal requires 'action' and 'goal_id'" }));
            }
            let status = match action {
                "pause" | "resume" => {
                    if ctx.goals.get_goal(goal_id)?.is_none() {
                        return Ok(json!({"error":"Goal not found"}));
                    }
                    if action == "pause" {
                        ctx.scheduler.pause_goal(goal_id)?;
                    } else {
                        ctx.scheduler.resume_goal(goal_id)?;
                    }
                    return Ok(
                        json!({"success":true, "paused":action=="pause", "goal_id":goal_id}),
                    );
                }
                "complete" => "completed",
                "abandon" => "abandoned",
                _ => return Ok(json!({"error":"Unknown goal action"})),
            };
            let success = ctx.goals.update_goal_status(goal_id, status)?;
            let mut result = json!({
                "success": success,
                "goal_id": goal_id,
                "status": status,
            });
            if action == "abandon" {
                if let Some(reason) = opt_str_arg(args, "reason").filter(|s| !s.is_empty()) {
                    result["reason"] = json!(reason);
                }
            }
            if !success {
                result["error"] = json!("Goal not found");
            }
            Ok(result)
        }
        "add_task" => {
            let goal_id = str_arg(args, "goal_id");
            if goal_id.is_empty() {
                return Ok(json!({ "error": "add_task requires 'goal_id'" }));
            }
            if let Some(deps) = args.get("depends_on") {
                if deps
                    .as_array()
                    .is_none_or(|a| a.iter().any(|v| !v.is_string()))
                {
                    return Ok(json!({"error":"depends_on must contain task IDs"}));
                }
            }
            let deps = string_vec_arg(args, "depends_on");
            let Some(mut task) = ctx.goals.add_task(
                goal_id,
                str_arg(args, "title"),
                str_arg(args, "description"),
                opt_str_arg(args, "priority").unwrap_or("normal"),
                opt_i64_arg(args, "check_after_seconds").unwrap_or(300),
                &deps,
                opt_i64_arg(args, "order_index"),
                opt_i64_arg(args, "repeat_interval_seconds").unwrap_or(0),
                str_arg(args, "trigger_at"),
            )?
            else {
                return Ok(json!({ "error": format!("Goal not found: {goal_id}") }));
            };
            task["success"] = json!(true);
            Ok(task)
        }
        "update_task" => {
            let task_id = str_arg(args, "task_id");
            if task_id.is_empty() {
                return Ok(json!({ "error": "update_task requires 'task_id'" }));
            }
            let Some(mut task) = ctx.goals.update_task(
                task_id,
                opt_str_arg(args, "title"),
                opt_str_arg(args, "description"),
                opt_str_arg(args, "priority"),
                opt_i64_arg(args, "check_after_seconds"),
                opt_i64_arg(args, "max_retries"),
                opt_i64_arg(args, "repeat_interval_seconds"),
                opt_i64_arg(args, "order_index"),
                opt_str_arg(args, "trigger_at"),
            )?
            else {
                return Ok(json!({ "error": format!("Task not found: {task_id}") }));
            };
            task["success"] = json!(true);
            Ok(task)
        }
        "update_task_status" => {
            let task_id = str_arg(args, "task_id");
            let status = str_arg(args, "status");
            if task_id.is_empty() || status.is_empty() {
                return Ok(
                    json!({ "error": "update_task_status requires 'task_id' and 'status'" }),
                );
            }
            let Some(mut task) = ctx.goals.update_task_status(
                task_id,
                status,
                opt_str_arg(args, "user_response"),
            )?
            else {
                return Ok(json!({ "error": format!("Task not found: {task_id}") }));
            };
            task["success"] = json!(true);
            Ok(task)
        }
        "remove_task" => {
            let task_id = str_arg(args, "task_id");
            if task_id.is_empty() {
                return Ok(json!({ "error": "remove_task requires 'task_id'" }));
            }
            let success = ctx.goals.remove_task(task_id)?;
            if success {
                Ok(json!({ "success": true, "task_id": task_id }))
            } else {
                Ok(json!({ "success": false, "task_id": task_id, "error": "Task not found" }))
            }
        }
        "manage_dependency" => {
            let action = str_arg(args, "action");
            let task_id = str_arg(args, "task_id");
            let dep_id = str_arg(args, "depends_on_task_id");
            if action.is_empty() || task_id.is_empty() || dep_id.is_empty() {
                return Ok(json!({
                    "error": "manage_dependency requires 'action', 'task_id', 'depends_on_task_id'"
                }));
            }
            if !matches!(action, "add" | "remove") {
                return Ok(json!({"error":"Unknown dependency action"}));
            }
            let task_opt = if action == "add" {
                ctx.goals.add_dependency(task_id, dep_id)?
            } else {
                ctx.goals.remove_dependency(task_id, dep_id)?
            };
            let Some(mut task) = task_opt else {
                return Ok(json!({ "error": format!("Task not found: {task_id}") }));
            };
            task["success"] = json!(true);
            Ok(task)
        }
        "stop_autonomous" => {
            let goal_id = str_arg(args, "goal_id");
            ctx.scheduler.pause_goal(goal_id)?;
            Ok(json!({
                "success": true,
                "goal_id": goal_id,
                "message": "Autonomous agent stopped.",
            }))
        }

        // ─── Memory & Notes ───
        "recall" => {
            let query = str_arg(args, "query");
            if query.is_empty() {
                return Ok(json!({ "error": "recall requires 'query'" }));
            }
            if !ctx.memory.has_embedder() {
                return Ok(json!({
                    "error": "Use the automatically supplied context or browse a section."
                }));
            }
            let tags = string_vec_arg(args, "tags");
            let results = ctx
                .memory
                .search(query, opt_str_arg(args, "section"), &tags, 5)?;
            ctx.memory.touch_access(&results);
            Ok(json!({ "results": results }))
        }
        "browse" => {
            let section = str_arg(args, "section");
            if section.is_empty() {
                return Ok(json!({ "error": "browse requires 'section'" }));
            }
            let memories = ctx.memory.get_all(Some(section), &[], 20)?;
            Ok(json!({ "memories": memories }))
        }
        "remember" => {
            let content = str_arg(args, "content");
            if content.is_empty() {
                return Ok(json!({ "error": "remember requires 'content'" }));
            }
            let section = opt_str_arg(args, "section").unwrap_or("who");
            let tags = string_vec_arg(args, "tags");
            let source = opt_str_arg(args, "source").unwrap_or("explicit");
            let res = ctx.memory.add_fact(content, section, &tags, source, None)?;
            if matches!(res["event"].as_str(), Some("ADD" | "UPDATE")) {
                schedule_profile_refresh(
                    Arc::clone(ctx.memory),
                    Arc::clone(ctx.sessions),
                    Arc::clone(ctx.transport),
                    Some(ctx.llm_config.clone()),
                );
            }
            Ok(res)
        }
        "revise" => {
            let memory_id = str_arg(args, "memory_id");
            let new_content = str_arg(args, "new_content");
            if memory_id.is_empty() || new_content.is_empty() {
                return Ok(json!({ "error": "revise requires 'memory_id' and 'new_content'" }));
            }
            let res = ctx.memory.update_content(memory_id, new_content)?;
            schedule_profile_refresh(
                Arc::clone(ctx.memory),
                Arc::clone(ctx.sessions),
                Arc::clone(ctx.transport),
                Some(ctx.llm_config.clone()),
            );
            Ok(res)
        }
        "delete" => {
            let memory_id = str_arg(args, "memory_id");
            if memory_id.is_empty() {
                return Ok(json!({ "error": "delete requires 'memory_id'" }));
            }
            let res = ctx.memory.delete_fact(memory_id)?;
            schedule_profile_refresh(
                Arc::clone(ctx.memory),
                Arc::clone(ctx.sessions),
                Arc::clone(ctx.transport),
                Some(ctx.llm_config.clone()),
            );
            Ok(res)
        }
        "add_note" => {
            let content = str_arg(args, "content");
            if content.is_empty() {
                return Ok(json!({ "error": "add_note requires 'content'" }));
            }
            let tags = string_vec_arg(args, "tags");
            let tags_slice = if tags.is_empty() {
                None
            } else {
                Some(tags.as_slice())
            };
            ctx.sessions
                .create_note(content, opt_str_arg(args, "expires_in"), tags_slice)
        }
        "update_note" => {
            let note_id = str_arg(args, "note_id");
            if note_id.is_empty() {
                return Ok(json!({ "error": "update_note requires 'note_id'" }));
            }
            let content = opt_str_arg(args, "content").filter(|s| !s.is_empty());
            let expires_in = opt_str_arg(args, "expires_in").filter(|s| !s.is_empty());
            ctx.sessions.update_note(note_id, content, expires_in)
        }
        "remove_note" => {
            let note_id = str_arg(args, "note_id");
            if note_id.is_empty() {
                return Ok(json!({ "error": "remove_note requires 'note_id'" }));
            }
            ctx.sessions.delete_note(note_id)
        }
        "list_notes" => ctx.sessions.list_notes(),
        other => Ok(json!({ "error": format!("Unknown local tool: {other}") })),
    }
}
