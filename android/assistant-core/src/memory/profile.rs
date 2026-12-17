use std::sync::Arc;

use serde_json::{json, Value};

use crate::config::{is_loopback_base, LlmConfig};
use crate::llm::LlmTransport;
use crate::memory::MemoryEngine;
use crate::storage::now_ms;
use crate::storage::sessions::SessionsStore;

const PROFILE_PROMPT_PREFIX: &str = "\
You are writing a living profile summary for a personal AI assistant. \
Below are all stored memories about the user, organized by section. \
Write a comprehensive, natural-language profile that covers everything important: \
who they are, their situation, personality, health, goals, projects, relationships, \
habits, struggles, and current priorities. \
Be specific and factual — no fluff, no motivational language. \
Write in third person. Adjust the length based on how much you know — \
short if there's little info, detailed if there's a lot. Keep it under 1000 words. \
This profile will be read by the AI assistant every conversation to understand the user.\n\n\
MEMORIES:\n";

/// Synthesizes a living user profile from all stored memories into `sessions.db`.
/// Uses a start-timestamp guard so a stale background job never overwrites a newer profile.
pub fn regenerate_profile(
    memory: &MemoryEngine,
    sessions: &SessionsStore,
    transport: &dyn LlmTransport,
    llm_config: &LlmConfig,
) -> Value {
    let fallback = || {
        let (content, updated_at) = sessions.get_stored_profile().unwrap_or_default();
        json!({ "profile": content, "updated_at": updated_at })
    };
    if llm_config.base_url.is_empty() || llm_config.model.is_empty() {
        return fallback();
    }

    let started_ms = now_ms();
    let Ok(mems) = memory.get_all(None, &[], 200) else {
        return fallback();
    };
    if mems.is_empty() {
        let _ = sessions.clear_stored_profile();
        return json!({ "profile": "", "updated_at": 0 });
    }

    let mut lines = Vec::with_capacity(mems.len());
    for m in &mems {
        let text = m.get("memory").and_then(Value::as_str).unwrap_or("");
        let section = m
            .get("metadata")
            .and_then(|md| md.get("section"))
            .and_then(Value::as_str)
            .unwrap_or("unknown");
        if !text.is_empty() {
            lines.push(format!("[{section}] {text}"));
        }
    }
    if lines.is_empty() {
        let _ = sessions.clear_stored_profile();
        return json!({ "profile": "", "updated_at": 0 });
    }

    let prompt = format!("{PROFILE_PROMPT_PREFIX}{}", lines.join("\n"));
    let payload = json!({
        "model": llm_config.model,
        "messages": [{ "role": "user", "content": prompt }],
        "max_tokens": 1500,
        "temperature": 0.3,
    });
    let Ok(resp) = transport.post_chat_completion(llm_config, &payload, None) else {
        return fallback();
    };
    let summary = resp
        .get("choices")
        .and_then(Value::as_array)
        .and_then(|c| c.first())
        .and_then(|c| c.get("message"))
        .and_then(|m| m.get("content"))
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or("");
    if summary.is_empty() {
        return fallback();
    }

    match sessions.write_profile_if_fresh(summary, started_ms) {
        Ok((content, updated_at)) => json!({ "profile": content, "updated_at": updated_at }),
        Err(_) => fallback(),
    }
}

/// Spawns an asynchronous living-profile refresh thread when enabled and credentials are valid.
pub fn schedule_profile_refresh(
    memory: Arc<MemoryEngine>,
    sessions: Arc<SessionsStore>,
    transport: Arc<dyn LlmTransport>,
    llm_config: Option<LlmConfig>,
) {
    if !memory.living_profile_enabled() {
        return;
    }
    let Some(cfg) = llm_config else {
        return;
    };
    if cfg.base_url.is_empty() || cfg.model.is_empty() {
        return;
    }
    if cfg.api_key.is_empty() && !is_loopback_base(&cfg.base_url) {
        return;
    }
    let _ = std::thread::Builder::new()
        .name("profile-refresh".into())
        .spawn(move || {
            let _ = regenerate_profile(&memory, &sessions, transport.as_ref(), &cfg);
        });
}
