use std::time::Instant;

use chrono::{DateTime, Utc};
use serde_json::{json, Map, Value};

use crate::config::LlmConfig;
use crate::llm::LlmTransport;
use crate::memory::MemoryEngine;

const DAILY_LOG_PROMPT: &str = "\
You are a memory compressor. The user's daily log entries are below. \
Extract only the notable events worth remembering long-term — important things that happened, \
decisions made, significant mood shifts, things to follow up on. \
Write a concise summary (2-4 sentences) capturing what mattered today. \
Skip routine details. If nothing notable happened, respond with just 'NOTHING_NOTABLE'.";

const EPISODE_PROMPT: &str = "\
You are a memory compressor. These are the user's episode memories from the past week. \
Summarize them into a concise entry (3-6 sentences) preserving: \
key facts, important decisions, outcomes, and emotional context. \
Drop routine details. Write in third person about the user.";

const HEALTH_PROMPT: &str = "\
You are a health data compressor. These are the user's health observations from over 30 days ago. \
Summarize them into trend statements (2-5 sentences) capturing: \
patterns in sleep, mood, energy, symptoms, workouts, and medication. \
Drop one-off events that didn't recur. Focus on trends and correlations. \
Write in third person about the user.";

/// Runs local memory maintenance: daily log promotion, episode/health compression,
/// and stale flagging. Originals are only removed via CAS (`delete_if_current`)
/// after a successful summary write.
pub fn run_maintenance(
    memory: &MemoryEngine,
    transport: &dyn LlmTransport,
    llm_config: Option<&LlmConfig>,
) -> Value {
    let t0 = Instant::now();
    let now = Utc::now();
    let mut daily_log_cleared = 0usize;
    let mut daily_log_promoted = 0usize;
    let mut episodes_compressed = 0usize;
    let mut health_compressed = 0usize;
    let mut stale_flagged = 0usize;

    let all_mems = memory.get_all(None, &[], 10_000).unwrap_or_default();
    let mut daily_log_mems = Vec::new();
    let mut episodes_to_compress = Vec::new();
    let mut health_to_compress = Vec::new();

    for mem in all_mems {
        let mem_id = mem.get("id").and_then(Value::as_str).unwrap_or("");
        let meta = mem.get("metadata");
        let section = meta
            .and_then(|m| m.get("section"))
            .and_then(Value::as_str)
            .unwrap_or("");
        let created_dt = meta
            .and_then(|m| m.get("created_at"))
            .and_then(Value::as_str)
            .and_then(parse_utc);
        let accessed_dt = meta
            .and_then(|m| m.get("last_accessed"))
            .and_then(Value::as_str)
            .and_then(parse_utc);
        let is_stale = meta
            .and_then(|m| m.get("stale"))
            .and_then(Value::as_bool)
            .unwrap_or(false);

        if section == "daily_log" {
            if let Some(cdt) = created_dt {
                if cdt.date_naive() < now.date_naive() {
                    daily_log_mems.push(mem);
                }
            }
            continue;
        }

        if section == "episodes" {
            if let Some(cdt) = created_dt {
                if (now - cdt).num_days() > 7 {
                    episodes_to_compress.push(mem.clone());
                }
            }
        }

        if section == "health" {
            if let Some(cdt) = created_dt {
                if (now - cdt).num_days() > 30 {
                    health_to_compress.push(mem.clone());
                }
            }
        }

        if !matches!(section, "who" | "preferences" | "projects" | "daily_log") && !is_stale {
            if let Some(adt) = accessed_dt {
                if (now - adt).num_days() > 30 {
                    let mut patch = Map::new();
                    patch.insert("stale".into(), json!(true));
                    if memory.update_metadata(mem_id, &patch).is_ok() {
                        stale_flagged += 1;
                    }
                }
            }
        }
    }

    // 1. Daily log promotion
    if !daily_log_mems.is_empty() {
        let combined = format_bullets(&daily_log_mems);
        let mut ok_to_clear = false;
        if !combined.is_empty() {
            if let Some(summary) = summarize(transport, llm_config, DAILY_LOG_PROMPT, &combined) {
                if summary == "NOTHING_NOTABLE" {
                    ok_to_clear = true;
                } else if let Ok(added) = memory.add_fact(
                    &summary,
                    "episodes",
                    &["daily-promoted".to_string()],
                    "inferred",
                    None,
                ) {
                    daily_log_promoted += 1;
                    ok_to_clear = matches!(added["event"].as_str(), Some("ADD" | "UPDATE"));
                }
            }
        }
        if ok_to_clear {
            daily_log_cleared += remove_originals(memory, &daily_log_mems);
        }
    }

    // 2. Episodes compression
    if !episodes_to_compress.is_empty() {
        let combined = format_bullets(&episodes_to_compress);
        let mut ok_to_clear = false;
        if !combined.is_empty() {
            if let Some(summary) = summarize(transport, llm_config, EPISODE_PROMPT, &combined) {
                let text = format!("[weekly summary] {summary}");
                if let Ok(added) = memory.add_fact(
                    &text,
                    "episodes",
                    &["weekly-summary".to_string()],
                    "inferred",
                    None,
                ) {
                    ok_to_clear = matches!(added["event"].as_str(), Some("ADD" | "UPDATE"));
                }
            }
        }
        if ok_to_clear {
            episodes_compressed += remove_originals(memory, &episodes_to_compress);
        }
    }

    // 3. Health compression
    if !health_to_compress.is_empty() {
        let combined = format_bullets(&health_to_compress);
        let mut ok_to_clear = false;
        if !combined.is_empty() {
            if let Some(summary) = summarize(transport, llm_config, HEALTH_PROMPT, &combined) {
                let text = format!("[health trends] {summary}");
                if let Ok(added) = memory.add_fact(
                    &text,
                    "health",
                    &["trend-summary".to_string()],
                    "inferred",
                    None,
                ) {
                    ok_to_clear = matches!(added["event"].as_str(), Some("ADD" | "UPDATE"));
                }
            }
        }
        if ok_to_clear {
            health_compressed += remove_originals(memory, &health_to_compress);
        }
    }

    let elapsed_s = (t0.elapsed().as_secs_f64() * 100.0).round() / 100.0;
    json!({
        "status": "ok",
        "stats": {
            "daily_log_cleared": daily_log_cleared,
            "daily_log_promoted": daily_log_promoted,
            "episodes_compressed": episodes_compressed,
            "health_compressed": health_compressed,
            "stale_flagged": stale_flagged,
        },
        "elapsed_s": elapsed_s,
    })
}

fn summarize(
    transport: &dyn LlmTransport,
    llm_config: Option<&LlmConfig>,
    system_prompt: &str,
    content: &str,
) -> Option<String> {
    let cfg = llm_config?;
    if cfg.base_url.is_empty() || cfg.model.is_empty() {
        return None;
    }
    let payload = json!({
        "model": cfg.model,
        "messages": [
            { "role": "system", "content": system_prompt },
            { "role": "user", "content": content },
        ],
        "max_tokens": 500,
        "temperature": 0.3,
    });
    let resp = transport.post_chat_completion(cfg, &payload, None).ok()?;
    let text = resp
        .get("choices")
        .and_then(Value::as_array)
        .and_then(|c| c.first())
        .and_then(|c| c.get("message"))
        .and_then(|m| m.get("content"))
        .and_then(Value::as_str)?
        .trim();
    if text.is_empty() {
        None
    } else {
        Some(text.to_string())
    }
}

fn format_bullets(items: &[Value]) -> String {
    items
        .iter()
        .filter_map(|m| m.get("memory").and_then(Value::as_str))
        .filter(|s| !s.is_empty())
        .map(|s| format!("- {s}"))
        .collect::<Vec<_>>()
        .join("\n")
}

fn remove_originals(memory: &MemoryEngine, items: &[Value]) -> usize {
    let mut removed = 0;
    for mem in items {
        let Some(id) = mem.get("id").and_then(Value::as_str) else {
            continue;
        };
        let Some(updated_at) = mem.get("updated_at").and_then(Value::as_str) else {
            continue;
        };
        if memory.delete_if_current(id, updated_at).unwrap_or(false) {
            removed += 1;
        }
    }
    removed
}

fn parse_utc(raw: &str) -> Option<DateTime<Utc>> {
    DateTime::parse_from_rfc3339(raw)
        .ok()
        .map(|dt| dt.with_timezone(&Utc))
}
