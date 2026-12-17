use serde_json::{json, Value};

use crate::config::LlmConfig;
use crate::llm::LlmTransport;
use crate::text::estimate_tokens;

const MAX_VERBATIM_MESSAGES: usize = 25;
const VERBATIM_TOKEN_BUDGET: usize = 10_000;
const COMPACTION_TOKEN_THRESHOLD: usize = 10_000;
const COMPACTION_INTERVAL: usize = 25;
const SUMMARY_MAX_TOKENS: usize = 1_000;

pub fn history_token_count(history: &[Value]) -> usize {
    history
        .iter()
        .map(|m| {
            let text = extract_text_content(m.get("content"));
            estimate_tokens(&text) + 4
        })
        .sum()
}

pub fn should_compact(history: &[Value], has_pending_tools: bool, summarized_count: usize) -> bool {
    if has_pending_tools {
        return false;
    }
    if history_token_count(history) <= COMPACTION_TOKEN_THRESHOLD {
        return false;
    }
    history.len().saturating_sub(summarized_count) >= COMPACTION_INTERVAL
}

pub fn compact_history(
    history: Vec<Value>,
    existing_summary: &str,
    llm_config: &LlmConfig,
    transport: &dyn LlmTransport,
    summarized_count: usize,
) -> (String, Vec<Value>, usize) {
    if history.len() <= 1 {
        return (existing_summary.to_string(), history, summarized_count);
    }
    let split = history.len().saturating_sub(MAX_VERBATIM_MESSAGES);
    let mut to_summarize = history[..split].to_vec();
    let mut recent = history[split..].to_vec();

    while recent.len() > 1 && history_token_count(&recent) > VERBATIM_TOKEN_BUDGET {
        to_summarize.push(recent.remove(0));
    }
    if to_summarize.is_empty() {
        return (existing_summary.to_string(), history, summarized_count);
    }

    let new_count = to_summarize.len();
    let new_summary =
        summarize_conversation(&to_summarize, existing_summary, llm_config, transport);
    if new_summary.is_empty() {
        return (existing_summary.to_string(), history, summarized_count);
    }
    (new_summary, recent, new_count)
}

pub fn build_summary_system_message(summary: &str) -> Option<Value> {
    if summary.is_empty() {
        return None;
    }
    Some(json!({
        "role": "system",
        "content": format!(
            "═══ PRIOR CONVERSATION SUMMARY ═══\n{summary}\n═══ END SUMMARY ═══\n\n\
             The summary above covers earlier parts of this conversation. \
             Use it for context but prioritize recent messages below for exact details."
        )
    }))
}

fn summarize_conversation(
    messages: &[Value],
    existing_summary: &str,
    llm_config: &LlmConfig,
    transport: &dyn LlmTransport,
) -> String {
    let conversation_text = format_messages_for_summary(messages);
    if conversation_text.is_empty() {
        return existing_summary.to_string();
    }
    if llm_config.base_url.is_empty() || llm_config.model.is_empty() {
        return String::new();
    }

    let prompt = if existing_summary.is_empty() {
        format!(
            "Summarize this conversation in detail, preserving:\n\
             - Key decisions, constraints, and reasoning behind them\n\
             - User preferences, personality insights, and important facts\n\
             - Open questions and pending tasks\n\
             - Important context needed for future turns\n\
             - Specific details: names, dates, numbers, plans\n\n\
             Do not be overly brief — capture the substance. A good summary lets a fresh reader pick up the conversation without missing anything important.\n\n\
             Conversation:\n{conversation_text}\n\n\
             Summary (up to {SUMMARY_MAX_TOKENS} tokens, third person):"
        )
    } else {
        format!(
            "You are maintaining a rolling conversation summary.\n\n\
             EXISTING SUMMARY:\n{existing_summary}\n\n\
             NEW TURNS SINCE LAST UPDATE:\n{conversation_text}\n\n\
             Update the summary by integrating the new information. Rules:\n\
             - Preserve all decisions, constraints, and key facts from the existing summary\n\
             - Add new decisions, preferences, and important details from the new turns\n\
             - Remove obsolete or superseded information\n\
             - Be detailed, not terse — capture substance, specific names, dates, numbers, and reasoning\n\
             - Use up to {SUMMARY_MAX_TOKENS} tokens if needed\n\
             - Write in third person (\"The user...\", \"The assistant...\")\n\n\
             Output only the updated summary, no preamble."
        )
    };

    let payload = json!({
        "model": llm_config.model,
        "messages": [{ "role": "user", "content": prompt }],
        "max_tokens": SUMMARY_MAX_TOKENS,
        "temperature": 0,
    });
    match transport.post_chat_completion(llm_config, &payload, None) {
        Ok(data) => data
            .get("choices")
            .and_then(Value::as_array)
            .and_then(|c| c.first())
            .and_then(|c| c.get("message"))
            .and_then(|m| m.get("content"))
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("")
            .to_string(),
        Err(_) => String::new(),
    }
}

fn format_messages_for_summary(messages: &[Value]) -> String {
    let mut lines = Vec::new();
    for m in messages {
        let role = m.get("role").and_then(Value::as_str).unwrap_or("unknown");
        let content = extract_text_content(m.get("content"));
        if content.trim().is_empty() {
            continue;
        }
        let mut chars = role.chars();
        let cap_role = match chars.next() {
            Some(first) => format!("{}{}", first.to_uppercase(), chars.as_str()),
            None => "Unknown".to_string(),
        };
        lines.push(format!("{cap_role}: {content}"));
    }
    lines.join("\n")
}

fn extract_text_content(val: Option<&Value>) -> String {
    match val {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Array(parts)) => parts
            .iter()
            .filter_map(|p| {
                if p.get("type").and_then(Value::as_str) == Some("text") {
                    p.get("text").and_then(Value::as_str)
                } else {
                    None
                }
            })
            .collect::<Vec<_>>()
            .join(" "),
        _ => String::new(),
    }
}
