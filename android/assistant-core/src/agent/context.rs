use serde_json::Value;

use crate::agent::prompts::{
    AGENTIC_INSTRUCTIONS, AUTONOMOUS_SYSTEM_PROMPT, DEFAULT_IDENTITY, MEMORY_INSTRUCTIONS,
    SKILL_INSTRUCTIONS,
};
use crate::agent::tools::CHAT_MODE_EXCLUDED_SECTIONS;
use crate::memory::MemoryEngine;
use crate::storage::now_ms;
use crate::storage::sessions::SessionsStore;
use crate::storage::skills::SkillsStore;
use crate::text::truncate_chars;

pub fn format_active_goals(active_goals_json: &str) -> String {
    if active_goals_json.trim().is_empty() {
        return String::new();
    }
    let Ok(data) = serde_json::from_str::<Value>(active_goals_json) else {
        return String::new();
    };
    let Some(goals) = data.get("goals").and_then(Value::as_array) else {
        return String::new();
    };
    if goals.is_empty() {
        return String::new();
    }

    let mut lines = Vec::new();
    for g in goals {
        let gid = g.get("id").and_then(Value::as_str).unwrap_or("");
        let title = g.get("title").and_then(Value::as_str).unwrap_or("Untitled");
        let done = g.get("tasks_done").and_then(Value::as_i64).unwrap_or(0);
        let remaining = g
            .get("tasks_remaining")
            .and_then(Value::as_i64)
            .unwrap_or(0);
        let total = done + remaining;
        let pause = if g["paused"] == true {
            " (check-ins paused)"
        } else {
            ""
        };
        let dl_str = match g.get("deadline") {
            Some(Value::String(s)) if !s.is_empty() => format!(" — due {}", truncate_chars(s, 10)),
            Some(Value::Number(n)) => n
                .as_i64()
                .filter(|v| *v > 0)
                .and_then(chrono::DateTime::from_timestamp_millis)
                .map(|dt| format!(" — due {}", dt.to_rfc3339()))
                .unwrap_or_default(),
            _ => String::new(),
        };
        let user_status = g.get("user_status").and_then(Value::as_str).unwrap_or("");
        let status_str = if user_status.is_empty() {
            String::new()
        } else {
            format!(" | now: {user_status}")
        };
        lines.push(format!(
            "- [{gid}] {title}{pause} ({done}/{total}{dl_str}{status_str})"
        ));

        if let Some(tasks) = g.get("tasks").and_then(Value::as_array) {
            for t in tasks {
                let sym = match t.get("status").and_then(Value::as_str).unwrap_or("") {
                    "confirmed" | "done" => "✓",
                    "notified" | "checking" => "…",
                    "skipped" => "skipped",
                    "failed" => "failed",
                    _ if t["blocked"] == true => "blocked",
                    _ => "○",
                };
                let repeat = t
                    .get("repeat_interval_seconds")
                    .and_then(Value::as_i64)
                    .unwrap_or(0);
                let repeat_tag = if repeat >= 604_800 {
                    " ↻ weekly".to_string()
                } else if repeat >= 86_400 {
                    " ↻ daily".to_string()
                } else if repeat > 0 {
                    format!(" ↻ every {}m", repeat / 60)
                } else {
                    String::new()
                };
                let trigger_at = t.get("trigger_at").and_then(Value::as_str).unwrap_or("");
                let trigger_tag = if trigger_at.is_empty() {
                    String::new()
                } else {
                    format!(" @ {}", trigger_at)
                };
                lines.push(format!(
                    "    {sym} [{}] {}{repeat_tag}{trigger_tag}",
                    t.get("id").and_then(Value::as_str).unwrap_or(""),
                    t.get("title").and_then(Value::as_str).unwrap_or(""),
                ));
            }
        }
    }
    lines.join("\n")
}

pub fn build_context_query(user_message: &str) -> String {
    truncate_chars(user_message, 300).to_string()
}

pub fn resolve_profile_text(memory: &MemoryEngine, sessions: &SessionsStore) -> String {
    if memory.living_profile_enabled() {
        if let Ok((stored, _)) = sessions.get_stored_profile() {
            if !stored.is_empty() {
                return stored;
            }
        }
    }
    memory.structured_profile()
}

/// Assembles the system prompt split into `(static_prompt, dynamic_prompt)` to maximize
/// prompt cache hits across turns.
#[allow(clippy::too_many_arguments)]
pub fn build_system_prompt(
    memory: &MemoryEngine,
    sessions: &SessionsStore,
    skills: &SkillsStore,
    custom_system_prompt: &str,
    perception: &str,
    active_goals: &str,
    context_query: &str,
    mode: &str,
) -> (String, String) {
    let base = if custom_system_prompt.trim().is_empty() {
        DEFAULT_IDENTITY.to_string()
    } else {
        custom_system_prompt.trim().to_string()
    };

    let mut static_sections: Vec<(&str, String)> = vec![
        ("identity", base),
        ("agentic_instructions", AGENTIC_INSTRUCTIONS.to_string()),
        ("memory_instructions", MEMORY_INSTRUCTIONS.to_string()),
        ("skill_instructions", SKILL_INSTRUCTIONS.to_string()),
    ];

    if matches!(mode, "scheduled" | "reply") {
        if mode == "scheduled" {
            static_sections.retain(|(name, _)| *name == "identity");
        }
        static_sections.push((
            "autonomous_instructions",
            AUTONOMOUS_SYSTEM_PROMPT.to_string(),
        ));
    }
    if let Ok(enabled_skills) = skills.list_enabled_skill_index() {
        if !enabled_skills.is_empty() {
            let lines: Vec<String> = enabled_skills
                .into_iter()
                .map(|(id, title, desc)| {
                    format!("- ID: {id}\n  Title: {title}\n  Description: {desc}")
                })
                .collect();
            static_sections.push((
                "available_skills",
                format!(
                    "═══ AVAILABLE SKILLS ═══\n{}\n\nUse the description as the trigger. Call read_skill only when it clearly applies.",
                    lines.join("\n")
                ),
            ));
        }
    }

    if mode == "chat" {
        static_sections.retain(|(name, _)| !CHAT_MODE_EXCLUDED_SECTIONS.contains(name));
    }

    let mut dynamic_sections: Vec<(&str, String)> = Vec::new();

    // 1. User profile (living summary with structured fallback)
    let profile_text = resolve_profile_text(memory, sessions);
    if !profile_text.is_empty() {
        dynamic_sections.push((
            "user_profile",
            format!("\n═══ USER PROFILE ═══\n{profile_text}"),
        ));
    }

    // 2. Schedule & routines
    if let Ok(sched_items) = memory.get_all(Some("schedule_routines"), &[], 10) {
        let sched_lines: Vec<String> = sched_items
            .iter()
            .take(8)
            .filter_map(|m| m.get("memory").and_then(Value::as_str))
            .filter(|s| !s.is_empty())
            .map(|s| format!("- {s}"))
            .collect();
        if !sched_lines.is_empty() {
            dynamic_sections.push((
                "schedule_routines",
                format!(
                    "\n═══ USER SCHEDULE & ROUTINES ═══\n{}\n\nUse this to infer what the user is likely doing right now before reaching out. Don't interrupt if they're likely busy (class, work, sleeping). If unsure, a gentle check-in is fine.",
                    sched_lines.join("\n")
                ),
            ));
        }
    }

    // 3. Active notes
    if let Ok(notes_data) = sessions.list_notes() {
        if let Some(notes) = notes_data.get("notes").and_then(Value::as_array) {
            if !notes.is_empty() {
                let now = now_ms();
                let mut notes_lines = Vec::with_capacity(notes.len());
                for n in notes {
                    let nid = n.get("id").and_then(Value::as_str).unwrap_or("");
                    let content = n.get("content").and_then(Value::as_str).unwrap_or("");
                    let expires_at = n.get("expires_at").and_then(Value::as_i64).unwrap_or(0);
                    let expiry = if expires_at > 0 {
                        let diff = expires_at - now;
                        if diff < 3_600_000 {
                            format!("expires in {}min", diff / 60_000)
                        } else if diff < 86_400_000 {
                            format!("expires in {}h", diff / 3_600_000)
                        } else {
                            format!("expires in {}d", diff / 86_400_000)
                        }
                    } else {
                        "no expiry".to_string()
                    };
                    notes_lines.push(format!("[{nid}] {content} ({expiry})"));
                }
                let max_notes = notes_data.get("max").and_then(Value::as_i64).unwrap_or(10);
                dynamic_sections.push((
                    "active_notes",
                    format!(
                        "\n═══ ACTIVE NOTES ({}/{max_notes}) ═══\n{}\n\nRemove notes when they're no longer needed. Use list_notes to see full details.",
                        notes.len(),
                        notes_lines.join("\n")
                    ),
                ));
            }
        }
    }

    // 4. Active goals
    let goals_summary = format_active_goals(active_goals);
    if !goals_summary.is_empty() {
        dynamic_sections.push((
            "active_goals",
            format!(
                "\n═══ ACTIVE GOALS ═══\n{goals_summary}\n\n\
                 Goal IDs and task IDs are shown in brackets. Use them directly with \
                 update_task_status, add_task, manage_goal, or stop_autonomous. \
                 If the user mentions doing something listed above, mark it done — don't create a new goal for it. \
                 If they mention something new that fits an existing goal, add it as a task to that goal. \
                 If a goal is done or irrelevant, complete or abandon it. \
                 When the user tells you what they're currently doing, update the goal's \
                 user_status with update_goal so the autonomous check-in knows whether to interrupt. \
                 READ THIS LIST BEFORE calling create_goal. If a similar goal already exists here, use it."
            ),
        ));
    }

    // 5. Relevant memories
    if !context_query.is_empty() {
        let ctx = memory.context_search(context_query, 10);
        if let Some(mems) = ctx.get("memories").and_then(Value::as_array) {
            let lines: Vec<String> = mems
                .iter()
                .take(3)
                .filter_map(|m| {
                    let text = m.get("text").and_then(Value::as_str)?;
                    if text.is_empty() {
                        return None;
                    }
                    let id = m.get("id").and_then(Value::as_str).unwrap_or("");
                    let sec = m.get("section").and_then(Value::as_str).unwrap_or("");
                    let src = m
                        .get("source")
                        .and_then(Value::as_str)
                        .unwrap_or("explicit");
                    let created = truncate_chars(
                        m.get("created_at").and_then(Value::as_str).unwrap_or(""),
                        10,
                    );
                    let cos = m.get("cosine").and_then(Value::as_f64).unwrap_or(0.0);
                    Some(format!("- [{id}|{sec}|{src}|{created}|sim={cos}] {text}"))
                })
                .collect();
            if !lines.is_empty() {
                dynamic_sections.push((
                    "relevant_memories",
                    format!("\n═══ RELEVANT MEMORIES ═══\n{}", lines.join("\n")),
                ));
            }
        }
    }

    // 6. Perception
    if !perception.is_empty() {
        dynamic_sections.push((
            "current_context",
            format!("\n═══ CURRENT CONTEXT ═══\n{perception}\n"),
        ));
    }

    if mode == "chat" {
        dynamic_sections.retain(|(name, _)| !CHAT_MODE_EXCLUDED_SECTIONS.contains(name));
    }

    let static_prompt = static_sections
        .into_iter()
        .map(|(_, text)| text)
        .collect::<Vec<_>>()
        .join("\n");
    let dynamic_prompt = dynamic_sections
        .into_iter()
        .map(|(_, text)| text)
        .collect::<Vec<_>>()
        .join("\n");
    (static_prompt, dynamic_prompt)
}
