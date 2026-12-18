pub mod compaction;
pub mod context;
mod image;
pub mod prompts;
pub mod tool_exec;
pub mod tools;

use std::collections::HashMap;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, OnceLock};

use regex::Regex;
use serde::Deserialize;
use serde_json::{json, Map, Value};

use crate::agent::compaction::{build_summary_system_message, compact_history, should_compact};
use crate::agent::context::{build_context_query, build_system_prompt, format_active_goals};
use crate::agent::prompts::{DEFAULT_IDENTITY, HEARTBEAT_SYSTEM_PROMPT};
use crate::agent::tool_exec::{
    execute_local_tool, is_local_tool, normalize_tool_name, parse_tool_arguments, ToolContext,
};
use crate::agent::tools::resolve_tools;
use crate::config::{
    LlmConfig, ProviderId, DEFAULT_LLM_MODEL, MAX_IMAGE_DATA_LEN, MAX_MD_BYTES, PROMPT_SEPARATOR,
};
use crate::error::{CoreError, Result};
use crate::llm::catalog::{effort_rank, CatalogCache, ModelKind, ReasoningCapabilities};
use crate::llm::{LlmTransport, StreamEvent, TransportError};
use crate::memory::MemoryEngine;
use crate::storage::goals::GoalsStore;
use crate::storage::now_iso_utc;
use crate::storage::scheduler::SchedulerStore;
use crate::storage::sessions::SessionsStore;
use crate::storage::skills::SkillsStore;
use crate::text::truncate_chars;

fn default_model() -> String {
    DEFAULT_LLM_MODEL.to_string()
}
fn default_reasoning_effort() -> String {
    "default".to_string()
}
fn default_mode() -> String {
    "default".to_string()
}

#[derive(Debug, Deserialize)]
pub struct ChatRequest {
    pub provider: String,
    #[serde(default)]
    pub device_base: String,
    #[serde(default)]
    pub api_key: String,
    #[serde(default)]
    pub user_message: String,
    #[serde(default)]
    pub conversation_history: String,
    #[serde(default)]
    pub tool_results: String,
    #[serde(default = "default_model")]
    pub model: String,
    #[serde(default)]
    pub assistant_message: String,
    #[serde(default)]
    pub image_data: String,
    #[serde(default)]
    pub image_id: Option<uuid::Uuid>,
    #[serde(default)]
    pub perception: String,
    #[serde(default)]
    pub md_content: String,
    #[serde(default)]
    pub md_name: String,
    #[serde(default)]
    pub custom_system_prompt: String,
    #[serde(default)]
    pub active_goals: String,
    #[serde(default)]
    pub previous_tool_messages: String,
    #[serde(default)]
    pub cached_system_prompt: String,
    #[serde(default)]
    pub session_id: String,
    #[serde(default = "default_reasoning_effort")]
    pub reasoning_effort: String,
    #[serde(default)]
    pub conversation_summary: String,
    #[serde(default)]
    pub summarized_count: usize,
    #[serde(default = "default_mode")]
    pub mode: String,
}

#[derive(Debug, Deserialize)]
pub struct AutonomousTickRequest {
    pub provider: String,
    #[serde(default)]
    pub device_base: String,
    #[serde(default)]
    pub api_key: String,
    #[serde(default)]
    pub task_state: String,
    #[serde(default)]
    pub conversation_history: String,
    #[serde(default = "default_model")]
    pub model: String,
    #[serde(default)]
    pub user_response: String,
    #[serde(default)]
    pub perception: String,
    #[serde(default)]
    pub custom_system_prompt: String,
    #[serde(default)]
    pub tool_results: String,
    #[serde(default)]
    pub assistant_message: String,
    #[serde(default)]
    pub active_goals: String,
    #[serde(default)]
    pub previous_tool_messages: String,
    #[serde(default)]
    pub session_id: String,
    #[serde(default)]
    pub conversation_summary: String,
    #[serde(default)]
    pub summarized_count: usize,
}

#[derive(Debug, Deserialize)]
pub struct HeartbeatRequest {
    pub provider: String,
    #[serde(default)]
    pub device_base: String,
    #[serde(default)]
    pub api_key: String,
    #[serde(default)]
    pub conversation_history: String,
    #[serde(default = "default_model")]
    pub model: String,
    #[serde(default)]
    pub perception: String,
    #[serde(default)]
    pub custom_system_prompt: String,
    #[serde(default)]
    pub active_goals: String,
    #[serde(default)]
    pub tool_results: String,
    #[serde(default)]
    pub assistant_message: String,
}

pub struct AgentDeps<'a> {
    pub image_dir: &'a std::path::Path,
    pub memory: &'a Arc<MemoryEngine>,
    pub sessions: &'a Arc<SessionsStore>,
    pub goals: &'a Arc<GoalsStore>,
    pub skills: &'a Arc<SkillsStore>,
    pub scheduler: &'a Arc<SchedulerStore>,
    pub transport: &'a Arc<dyn LlmTransport>,
    pub catalog: &'a CatalogCache,
}

fn image_data_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"^(?:data:image/(?:jpeg|png|webp|gif);base64,[A-Za-z0-9+/]+={0,2})?$").unwrap()
    })
}

pub fn validate_chat_request(deps: &AgentDeps<'_>, req: &ChatRequest) -> Result<LlmConfig> {
    let cfg = LlmConfig::resolve(&req.provider, &req.device_base, &req.model, &req.api_key)?;
    if req.image_data.len() > MAX_IMAGE_DATA_LEN
        || (req.image_id.is_some() && !req.image_data.is_empty())
        || !image_data_re().is_match(&req.image_data)
    {
        return Err(CoreError::Validation("Invalid image attachment".into()));
    }
    if req.md_content.len() > MAX_MD_BYTES || req.md_content.contains('\0') {
        return Err(CoreError::Validation(
            "Choose a UTF-8 text file up to 128 KiB".into(),
        ));
    }
    let has_image = req.image_id.is_some() || !req.image_data.is_empty();
    if has_image || !req.md_content.is_empty() {
        let catalog = deps.catalog.fetch_models(
            deps.transport.as_ref(),
            cfg.provider,
            &cfg.base_url,
            &cfg.api_key,
            ModelKind::Chat,
        )?;
        let inputs: Vec<&str> = catalog["models"]
            .as_array()
            .and_then(|models| {
                models
                    .iter()
                    .find(|m| m["id"].as_str() == Some(req.model.as_str()))
            })
            .and_then(|m| m["input_modalities"].as_array())
            .map(|a| a.iter().filter_map(Value::as_str).collect())
            .unwrap_or_default();
        if !inputs.contains(&"text") || (has_image && !inputs.contains(&"image")) {
            return Err(CoreError::Validation(
                "Choose a model that supports this attachment".into(),
            ));
        }
    }
    Ok(cfg)
}

pub fn parse_next_wake(text: &str) -> (String, Option<i64>) {
    static COMPLETE: OnceLock<Regex> = OnceLock::new();
    static TRUNCATED: OnceLock<Regex> = OnceLock::new();

    let complete = COMPLETE.get_or_init(|| Regex::new(r"\[NEXT_WAKE:\s*(\d+)\]").unwrap());
    if let Some(m) = complete.captures(text) {
        if let (Some(full), Some(num)) = (m.get(0), m.get(1)) {
            if let Ok(sec) = num.as_str().parse::<i64>() {
                return (text[..full.start()].trim_end().to_string(), Some(sec));
            }
        }
    }
    let truncated = TRUNCATED
        .get_or_init(|| Regex::new(r"(?:\[)?[A-Za-z_]{0,4}T_WAKE:\s*(\d{2,6})\]?").unwrap());
    if let Some(m) = truncated.captures(text) {
        if let (Some(full), Some(num)) = (m.get(0), m.get(1)) {
            if let Ok(sec) = num.as_str().parse::<i64>() {
                return (text[..full.start()].trim_end().to_string(), Some(sec));
            }
        }
    }
    (text.to_string(), None)
}

fn make_chat_response(
    text: &str,
    summary: Option<&str>,
    summarized_count: Option<usize>,
) -> String {
    let trimmed = text.trim();
    let (clean, wake) = if trimmed.is_empty() {
        (String::new(), None)
    } else {
        parse_next_wake(trimmed)
    };
    let mut obj = Map::new();
    if clean.is_empty() {
        obj.insert("type".into(), json!("empty"));
        obj.insert("text".into(), json!(""));
    } else {
        obj.insert("type".into(), json!("response"));
        obj.insert("text".into(), json!(clean));
    }
    if let Some(w) = wake {
        obj.insert("next_wake_seconds".into(), json!(w));
    }
    if let Some(s) = summary {
        obj.insert("conversation_summary".into(), json!(s));
    }
    if let Some(c) = summarized_count {
        obj.insert("summarized_count".into(), json!(c));
    }
    Value::Object(obj).to_string()
}

fn supports_cache_control(model: &str) -> bool {
    ["anthropic/", "claude-", "google/", "azure/"]
        .iter()
        .any(|p| model.starts_with(p))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ResolvedReasoning {
    Omit,
    ExcludeOnly,
    Toggle(bool),
    Effort(String),
}

fn clamp_effort(requested: &str, caps: &ReasoningCapabilities) -> Option<String> {
    if caps.supported_efforts.is_empty() {
        return None;
    }
    if requested == "none" {
        // Mandatory reasoning model: pick the lowest-cost supported effort.
        return caps
            .supported_efforts
            .iter()
            .min_by_key(|e| effort_rank(e).unwrap_or(usize::MAX))
            .cloned();
    }
    let target = effort_rank(requested)?;
    let positives: Vec<&String> = caps
        .supported_efforts
        .iter()
        .filter(|e| effort_rank(e).is_some_and(|r| r >= 1))
        .collect();
    if positives.is_empty() {
        return None;
    }
    let default_eff = caps.default_effort.as_deref();
    positives
        .into_iter()
        .min_by_key(|e| {
            let r = effort_rank(e).unwrap_or(usize::MAX);
            let dist = r.abs_diff(target);
            let prefer_default = usize::from(default_eff != Some(e.as_str()));
            (dist, prefer_default, r)
        })
        .cloned()
}

pub fn resolve_reasoning_request(
    requested: &str,
    caps: Option<&ReasoningCapabilities>,
) -> ResolvedReasoning {
    let raw = requested.trim().to_ascii_lowercase();
    let norm = match raw.as_str() {
        "" | "default" | "auto" => "default",
        "off" => "none",
        other => other,
    };

    if let Some(c) = caps {
        if !c.supported {
            return ResolvedReasoning::Omit;
        }
        if c.supported_efforts.is_empty() {
            if c.mandatory {
                return ResolvedReasoning::ExcludeOnly;
            }
            return match norm {
                "default" => ResolvedReasoning::Omit,
                "none" => ResolvedReasoning::Toggle(false),
                "on" => ResolvedReasoning::Toggle(true),
                other if effort_rank(other).is_some_and(|r| r >= 1) => {
                    ResolvedReasoning::Toggle(true)
                }
                _ => ResolvedReasoning::Omit,
            };
        }
        if norm == "default" {
            return ResolvedReasoning::Omit;
        }
        if norm == "on" {
            if let Some(def) = c
                .default_effort
                .as_deref()
                .filter(|d| *d != "none" && c.supported_efforts.iter().any(|e| e == d))
            {
                return ResolvedReasoning::Effort(def.to_string());
            }
            if c.supported_efforts.iter().any(|e| e == "medium") {
                return ResolvedReasoning::Effort("medium".to_string());
            }
            return c
                .supported_efforts
                .iter()
                .find(|e| e.as_str() != "none")
                .map(|e| ResolvedReasoning::Effort(e.clone()))
                .unwrap_or(ResolvedReasoning::Omit);
        }
        if c.supported_efforts.iter().any(|e| e == norm) {
            return ResolvedReasoning::Effort(norm.to_string());
        }
        return clamp_effort(norm, c)
            .map(ResolvedReasoning::Effort)
            .unwrap_or(ResolvedReasoning::Omit);
    }

    // Capabilities unknown (custom OpenAI-compatible server or offline catalog miss).
    match norm {
        "default" => ResolvedReasoning::Omit,
        "on" => ResolvedReasoning::Toggle(true),
        other if effort_rank(other).is_some() => ResolvedReasoning::Effort(other.to_string()),
        _ => ResolvedReasoning::Omit,
    }
}

fn apply_reasoning_to_payload(
    payload: &mut Value,
    provider: ProviderId,
    resolved: &ResolvedReasoning,
) {
    match (provider, resolved) {
        (_, ResolvedReasoning::Omit) => {}
        (ProviderId::OpenRouter, ResolvedReasoning::ExcludeOnly) => {
            payload["reasoning"] = json!({ "exclude": true });
        }
        (ProviderId::OpenRouter, ResolvedReasoning::Toggle(false)) => {
            payload["reasoning"] = json!({ "enabled": false });
        }
        (ProviderId::OpenRouter, ResolvedReasoning::Toggle(true)) => {
            payload["reasoning"] = json!({ "enabled": true, "exclude": true });
        }
        (ProviderId::OpenRouter, ResolvedReasoning::Effort(effort)) => {
            payload["reasoning"] = json!({ "effort": effort, "exclude": true });
        }
        (ProviderId::OpenAi, ResolvedReasoning::Effort(effort)) => {
            payload["reasoning_effort"] = json!(effort);
        }
        (ProviderId::OpenAi, ResolvedReasoning::ExcludeOnly | ResolvedReasoning::Toggle(_)) => {}
    }
}

#[allow(clippy::too_many_arguments)]
fn build_completion_payload(
    messages: &[Value],
    cfg: &LlmConfig,
    use_tools: bool,
    stream: bool,
    session_id: &str,
    reasoning_effort: &str,
    reasoning_caps: Option<&ReasoningCapabilities>,
    mode: &str,
    semantic_enabled: bool,
) -> Value {
    let mut payload = json!({
        "model": cfg.model,
        "messages": messages,
    });
    if stream {
        payload["stream"] = json!(true);
    }
    if use_tools {
        payload["tools"] = json!(resolve_tools(mode, semantic_enabled));
    }
    if cfg.provider == ProviderId::OpenRouter {
        if supports_cache_control(&cfg.model) {
            payload["cache_control"] = json!({ "type": "ephemeral" });
        }
        payload["provider"] = json!({ "allow_fallbacks": true });
        if !session_id.is_empty() {
            payload["session_id"] = json!(session_id);
        }
    }
    let resolved = resolve_reasoning_request(reasoning_effort, reasoning_caps);
    apply_reasoning_to_payload(&mut payload, cfg.provider, &resolved);
    payload
}

struct StreamOutcome {
    content: String,
    tool_calls: Option<Vec<Value>>,
    stream_error: Option<String>,
    fatal_result: Option<String>,
}

#[allow(clippy::too_many_arguments)]
fn run_stream_call(
    transport: &dyn LlmTransport,
    messages: &[Value],
    cfg: &LlmConfig,
    session_id: &str,
    reasoning_effort: &str,
    reasoning_caps: Option<&ReasoningCapabilities>,
    mode: &str,
    semantic_enabled: bool,
    include_null_wake_on_error: bool,
    cancel: Option<&AtomicBool>,
    emit: &mut dyn FnMut(String),
) -> StreamOutcome {
    let payload = build_completion_payload(
        messages,
        cfg,
        true,
        true,
        session_id,
        reasoning_effort,
        reasoning_caps,
        mode,
        semantic_enabled,
    );

    let mut content_text = String::new();
    let mut tool_calls_list: Option<Vec<Value>> = None;
    let mut stream_error: Option<String> = None;

    let res = transport.stream_chat_completion(cfg, &payload, cancel, &mut |ev| match ev {
        StreamEvent::Content(text) => {
            content_text.push_str(&text);
            emit(format!("CHUNK:{text}"));
        }
        StreamEvent::Keepalive => {
            emit("CHUNK:".to_string());
        }
        StreamEvent::Done { tool_calls, error } => {
            tool_calls_list = tool_calls;
            stream_error = error;
        }
    });

    match res {
        Ok(()) => StreamOutcome {
            content: content_text,
            tool_calls: tool_calls_list,
            stream_error,
            fatal_result: None,
        },
        Err(TransportError::Cancelled) => StreamOutcome {
            content: String::new(),
            tool_calls: None,
            stream_error: None,
            fatal_result: Some(String::new()),
        },
        Err(TransportError::HttpStatus { status, body }) => {
            let mut err = json!({
                "type": "error",
                "message": format!("API error {status}: {body}"),
            });
            if include_null_wake_on_error {
                err["next_wake_seconds"] = Value::Null;
            }
            StreamOutcome {
                content: String::new(),
                tool_calls: None,
                stream_error: None,
                fatal_result: Some(format!("RESULT:{err}")),
            }
        }
        Err(TransportError::Connection(err_msg)) => {
            // Fallback to non-streaming call when no content has been streamed yet.
            if content_text.is_empty() {
                if let Ok(data) = call_api_with_tool_fallback(
                    transport,
                    messages,
                    cfg,
                    true,
                    session_id,
                    reasoning_effort,
                    reasoning_caps,
                    mode,
                    semantic_enabled,
                    cancel,
                ) {
                    if let Some(msg) = data
                        .get("choices")
                        .and_then(Value::as_array)
                        .and_then(|c| c.first())
                        .and_then(|c| c.get("message"))
                    {
                        let text = msg.get("content").and_then(Value::as_str).unwrap_or("");
                        if !text.is_empty() {
                            emit(format!("CHUNK:{text}"));
                            return StreamOutcome {
                                content: text.to_string(),
                                tool_calls: None,
                                stream_error: None,
                                fatal_result: None,
                            };
                        }
                        if let Some(tcs) = msg.get("tool_calls").and_then(Value::as_array) {
                            if !tcs.is_empty() {
                                return StreamOutcome {
                                    content: String::new(),
                                    tool_calls: Some(tcs.clone()),
                                    stream_error: None,
                                    fatal_result: None,
                                };
                            }
                        }
                    }
                }
            }
            let mut err = json!({
                "type": "error",
                "message": format!("Connection error: {err_msg}. The provider may be busy — try again."),
            });
            if include_null_wake_on_error {
                err["next_wake_seconds"] = Value::Null;
            }
            StreamOutcome {
                content: String::new(),
                tool_calls: None,
                stream_error: None,
                fatal_result: Some(format!("RESULT:{err}")),
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn call_api_with_tool_fallback(
    transport: &dyn LlmTransport,
    messages: &[Value],
    cfg: &LlmConfig,
    use_tools: bool,
    session_id: &str,
    reasoning_effort: &str,
    reasoning_caps: Option<&ReasoningCapabilities>,
    mode: &str,
    semantic_enabled: bool,
    cancel: Option<&AtomicBool>,
) -> std::result::Result<Value, TransportError> {
    let payload = build_completion_payload(
        messages,
        cfg,
        use_tools,
        false,
        session_id,
        reasoning_effort,
        reasoning_caps,
        mode,
        semantic_enabled,
    );
    match transport.post_chat_completion(cfg, &payload, cancel) {
        Err(TransportError::HttpStatus { status: 404, .. }) if use_tools => {
            let no_tools = build_completion_payload(
                messages,
                cfg,
                false,
                false,
                session_id,
                reasoning_effort,
                reasoning_caps,
                mode,
                semantic_enabled,
            );
            transport.post_chat_completion(cfg, &no_tools, cancel)
        }
        other => other,
    }
}

fn append_previous_and_tool_results(
    messages: &mut Vec<Value>,
    previous_tool_messages: &str,
    assistant_message: &str,
    tool_results: &str,
) {
    if !previous_tool_messages.is_empty() {
        if let Ok(Value::Array(prev)) = serde_json::from_str::<Value>(previous_tool_messages) {
            messages.extend(prev);
        }
    }
    if !tool_results.is_empty() {
        if !assistant_message.is_empty() {
            if let Ok(msg) = serde_json::from_str::<Value>(assistant_message) {
                messages.push(msg);
            }
        }
        if let Ok(Value::Array(results)) = serde_json::from_str::<Value>(tool_results) {
            for r in results {
                let id = r.get("tool_call_id").and_then(Value::as_str).unwrap_or("");
                let content = r.get("content").cloned().unwrap_or_else(|| json!({}));
                messages.push(json!({
                    "role": "tool",
                    "tool_call_id": id,
                    "content": content.to_string(),
                }));
            }
        }
    }
}

fn split_tool_calls(tool_calls: &[Value], scheduled: bool) -> (Vec<Value>, Vec<Value>) {
    let mut local = Vec::new();
    let mut device = Vec::new();
    for tc in tool_calls {
        let raw_name = tc
            .get("function")
            .and_then(|f| f.get("name"))
            .and_then(Value::as_str)
            .unwrap_or("");
        let normalized = normalize_tool_name(raw_name);
        if is_local_tool(&normalized) {
            local.push(tc.clone());
        } else {
            device.push(tc.clone());
        }
    }
    // Every assistant tool_call needs a matching result. Ask for device-only calls
    // separately instead of silently dropping one half of a mixed batch.
    if scheduled || !local.is_empty() {
        local.append(&mut device);
    }
    (local, device)
}

#[derive(Default)]
struct TurnBudget {
    writes: HashMap<String, String>,
    calls: usize,
}

impl TurnBudget {
    fn execute(
        &mut self,
        ctx: &ToolContext<'_>,
        name: &str,
        args: &Value,
        skills: &mut HashMap<String, i64>,
        scheduled: bool,
    ) -> String {
        self.calls += 1;
        if self.calls > 48 || (scheduled && self.calls > 6) {
            return json!({"error":"Tool limit reached. Finish with verified results."})
                .to_string();
        }
        if scheduled && !tools::scheduled_read(name) {
            return json!({"error":"A scheduled review is read-only."}).to_string();
        }
        if !is_local_tool(name) {
            return json!({"error":"Request device tools separately from local operations."})
                .to_string();
        }
        let key = format!("{name}:{args}");
        let write = matches!(
            name,
            "create_goal" | "add_task" | "update_task_status" | "add_note" | "remember"
        );
        if write {
            if let Some(result) = self.writes.get(&key) {
                return result.clone();
            }
        }
        let result = execute_local_tool(ctx, name, args, skills);
        if write && serde_json::from_str::<Value>(&result).is_ok_and(|v| v.get("error").is_none()) {
            self.writes.insert(key, result.clone());
        }
        result
    }
}

fn format_device_calls(device_calls: &[Value]) -> Vec<Value> {
    device_calls
        .iter()
        .map(|tc| {
            let fn_obj = &tc["function"];
            let raw_name = fn_obj["name"].as_str().unwrap_or("");
            let raw_args = fn_obj["arguments"].as_str().unwrap_or("");
            json!({
                "tool_call_id": tc["id"].as_str().unwrap_or(""),
                "name": normalize_tool_name(raw_name),
                "arguments": parse_tool_arguments(raw_args),
            })
        })
        .collect()
}

pub fn process_message_sync(
    deps: &AgentDeps<'_>,
    req: ChatRequest,
    cancel: Option<&AtomicBool>,
) -> Result<Value> {
    let mut final_result = None;
    process_message_stream(deps, req, cancel, &mut |event| {
        if let Some(rest) = event.strip_prefix("RESULT:") {
            final_result = Some(rest.to_string());
        }
    })?;
    match final_result {
        Some(raw) => Ok(serde_json::from_str(&raw)?),
        None => Ok(json!({ "type": "error", "message": "No response from stream" })),
    }
}

pub fn process_message_stream(
    deps: &AgentDeps<'_>,
    req: ChatRequest,
    cancel: Option<&AtomicBool>,
    emit: &mut dyn FnMut(String),
) -> Result<()> {
    let cfg = validate_chat_request(deps, &req)?;
    let image_data = match req.image_id {
        Some(id) => image::data_url(deps.image_dir, id)?,
        None => req.image_data,
    };
    let scheduled = false;
    let mut loaded_skill_versions: HashMap<String, i64> = HashMap::new();
    let mut budget = TurnBudget::default();

    let mut history: Vec<Value> = if req.conversation_history.is_empty() {
        Vec::new()
    } else {
        serde_json::from_str(&req.conversation_history).unwrap_or_default()
    };

    let has_pending_tools = !req.tool_results.is_empty()
        || (!req.previous_tool_messages.is_empty()
            && match serde_json::from_str::<Value>(&req.previous_tool_messages) {
                Ok(Value::Array(a)) => !a.is_empty(),
                _ => true,
            });

    let mut conversation_summary = req.conversation_summary;
    let mut summarized_count = req.summarized_count;
    if should_compact(&history, has_pending_tools, summarized_count) {
        (conversation_summary, history, summarized_count) = compact_history(
            history,
            &conversation_summary,
            &cfg,
            deps.transport.as_ref(),
            summarized_count,
        );
    }

    let (static_prompt, dynamic_prompt) = if !req.cached_system_prompt.is_empty() {
        if let Some((s, d)) = req.cached_system_prompt.split_once(PROMPT_SEPARATOR) {
            (s.to_string(), d.to_string())
        } else {
            (req.cached_system_prompt.clone(), String::new())
        }
    } else {
        build_system_prompt(
            deps.memory,
            deps.sessions,
            deps.skills,
            &req.custom_system_prompt,
            &req.perception,
            &req.active_goals,
            &build_context_query(&req.user_message),
            &req.mode,
        )
    };

    let mut messages = vec![json!({ "role": "system", "content": static_prompt })];
    if let Some(summary_msg) = build_summary_system_message(&conversation_summary) {
        messages.push(summary_msg);
    }
    messages.extend(history);

    let effective_message = if !req.md_content.is_empty() {
        format!(
            "{}\n\n═══ UPLOADED FILE: {} ═══\n{}\n\n═══ END FILE ═══\n\n\
             Read and discuss the file above. Extract key facts worth remembering and \
             store them using the remember tool with the appropriate section.",
            req.user_message, req.md_name, req.md_content
        )
    } else {
        req.user_message.clone()
    };

    if !image_data.is_empty() {
        let mut message = json!({
            "role": "user",
            "content": [
                { "type": "text", "text": effective_message },
                { "type": "image_url", "image_url": {} },
            ]
        });
        // Move the multi-megabyte string instead of serializing it into another copy.
        message["content"][1]["image_url"]["url"] = Value::String(image_data);
        messages.push(message);
    } else {
        messages.push(json!({ "role": "user", "content": effective_message }));
    }

    if !dynamic_prompt.is_empty() {
        messages.push(json!({ "role": "system", "content": dynamic_prompt }));
    }

    append_previous_and_tool_results(
        &mut messages,
        &req.previous_tool_messages,
        &req.assistant_message,
        &req.tool_results,
    );

    let semantic_enabled = deps.memory.has_embedder();
    let reasoning_caps = deps.catalog.lookup_reasoning(
        deps.transport.as_ref(),
        cfg.provider,
        &cfg.base_url,
        &cfg.api_key,
        &cfg.model,
    );
    let outcome = run_stream_call(
        deps.transport.as_ref(),
        &messages,
        &cfg,
        &req.session_id,
        &req.reasoning_effort,
        reasoning_caps.as_ref(),
        &req.mode,
        semantic_enabled,
        false,
        cancel,
        emit,
    );
    if let Some(fatal) = outcome.fatal_result {
        if !fatal.is_empty() {
            emit(fatal);
        }
        return Ok(());
    }

    let mut content_text = outcome.content;
    let mut tool_calls_list = outcome.tool_calls;

    if outcome.stream_error.is_some() && tool_calls_list.is_none() && !content_text.is_empty() {
        emit(format!(
            "RESULT:{}",
            make_chat_response(
                &content_text,
                Some(&conversation_summary),
                Some(summarized_count)
            )
        ));
        return Ok(());
    }

    if let Some(tcs) = tool_calls_list.take() {
        let mut msg = json!({
            "role": "assistant",
            "content": content_text,
            "tool_calls": tcs,
        });
        let (mut local_calls, mut device_calls) = split_tool_calls(&tcs, scheduled);

        if !local_calls.is_empty() {
            messages.push(msg.clone());
            let tool_ctx = ToolContext {
                memory: deps.memory,
                sessions: deps.sessions,
                goals: deps.goals,
                skills: deps.skills,
                scheduler: deps.scheduler,
                transport: deps.transport,
                llm_config: &cfg,
                cancel,
            };

            for _ in 0..8 {
                for tc in &local_calls {
                    let fn_obj = &tc["function"];
                    let name = normalize_tool_name(fn_obj["name"].as_str().unwrap_or(""));
                    let args = parse_tool_arguments(fn_obj["arguments"].as_str().unwrap_or(""));
                    let result = budget.execute(
                        &tool_ctx,
                        &name,
                        &args,
                        &mut loaded_skill_versions,
                        scheduled,
                    );
                    let clipped = truncate_chars(&result, 8_000).to_string();
                    messages.push(json!({
                        "role": "tool",
                        "tool_call_id": tc["id"].as_str().unwrap_or(""),
                        "content": clipped,
                    }));
                }

                let next = run_stream_call(
                    deps.transport.as_ref(),
                    &messages,
                    &cfg,
                    &req.session_id,
                    &req.reasoning_effort,
                    reasoning_caps.as_ref(),
                    &req.mode,
                    deps.memory.has_embedder(),
                    false,
                    cancel,
                    emit,
                );
                if let Some(fatal) = next.fatal_result {
                    if !fatal.is_empty() {
                        emit(fatal);
                    }
                    return Ok(());
                }
                content_text = next.content;
                if next.tool_calls.is_none() && !content_text.is_empty() {
                    emit(format!(
                        "RESULT:{}",
                        make_chat_response(&content_text, None, None)
                    ));
                    return Ok(());
                }
                if let Some(next_tcs) = next.tool_calls {
                    msg = json!({
                        "role": "assistant",
                        "content": content_text,
                        "tool_calls": next_tcs,
                    });
                    let (next_local, next_device) = split_tool_calls(&next_tcs, scheduled);
                    local_calls = next_local;
                    device_calls = next_device;
                    if !local_calls.is_empty() {
                        messages.push(msg.clone());
                        continue;
                    }
                    if device_calls.is_empty() {
                        emit(format!(
                            "RESULT:{}",
                            make_chat_response(&content_text, None, None)
                        ));
                        return Ok(());
                    }
                } else {
                    emit(format!(
                        "RESULT:{}",
                        make_chat_response(&content_text, None, None)
                    ));
                    return Ok(());
                }
                break;
            }
        }

        if device_calls.is_empty() {
            emit(r#"RESULT:{"type":"error","message":"Step limit reached. Review saved progress before continuing."}"#.to_owned());
            return Ok(());
        }

        let combined_prompt = if dynamic_prompt.is_empty() {
            static_prompt
        } else {
            format!("{static_prompt}{PROMPT_SEPARATOR}{dynamic_prompt}")
        };
        let text_content = msg["content"].as_str().unwrap_or("");
        let (clean_text, wake) = parse_next_wake(text_content);
        let assistant_msg = json!({
            "role": "assistant",
            "content": clean_text,
            "tool_calls": msg["tool_calls"],
        })
        .to_string();
        let mut result = json!({
            "type": "tool_calls",
            "calls": format_device_calls(&device_calls),
            "assistant_message": assistant_msg,
            "system_prompt": combined_prompt,
            "conversation_summary": conversation_summary,
            "summarized_count": summarized_count,
        });
        if let Some(w) = wake {
            result["next_wake_seconds"] = json!(w);
        }
        emit(format!("RESULT:{result}"));
        return Ok(());
    }

    emit(format!(
        "RESULT:{}",
        make_chat_response(
            &content_text,
            Some(&conversation_summary),
            Some(summarized_count)
        )
    ));
    Ok(())
}

pub fn process_autonomous_tick_stream(
    deps: &AgentDeps<'_>,
    req: AutonomousTickRequest,
    cancel: Option<&AtomicBool>,
    emit: &mut dyn FnMut(String),
) -> Result<()> {
    let cfg = LlmConfig::resolve(&req.provider, &req.device_base, &req.model, &req.api_key)?;
    let mut loaded_skill_versions: HashMap<String, i64> = HashMap::new();
    let mut budget = TurnBudget::default();

    let scheduled = req.user_response.trim().is_empty();
    let mode = if scheduled { "scheduled" } else { "reply" };
    let mut state: Value = if req.task_state.is_empty() {
        json!({})
    } else {
        serde_json::from_str(&req.task_state).unwrap_or_else(|_| json!({}))
    };
    let mut history: Vec<Value> = if req.conversation_history.is_empty() {
        Vec::new()
    } else {
        serde_json::from_str(&req.conversation_history).unwrap_or_default()
    };

    let has_pending_tools = !req.tool_results.is_empty()
        || (!req.previous_tool_messages.is_empty()
            && match serde_json::from_str::<Value>(&req.previous_tool_messages) {
                Ok(Value::Array(a)) => !a.is_empty(),
                _ => true,
            });

    let mut conversation_summary = req.conversation_summary;
    let mut summarized_count = req.summarized_count;
    if should_compact(&history, has_pending_tools, summarized_count) {
        (conversation_summary, history, summarized_count) = compact_history(
            history,
            &conversation_summary,
            &cfg,
            deps.transport.as_ref(),
            summarized_count,
        );
    }

    if scheduled && state["focus"]["task_id"].is_string() {
        let id = state["focus"]["task_id"].clone();
        if let Some(tasks) = state["tasks"].as_array_mut() {
            tasks.sort_by_key(|t| {
                (
                    t["id"] != id,
                    t["status"] == "confirmed" || t["status"] == "skipped",
                )
            });
            tasks.truncate(12);
        }
        if let Some(events) = state["events"].as_array_mut() {
            events.retain(|e| e["task_id"] == id);
            events.drain(..events.len().saturating_sub(5));
        }
    }
    let goal_title = state
        .get("goal")
        .and_then(|g| g.get("title"))
        .and_then(Value::as_str)
        .unwrap_or("");
    let task_titles: Vec<&str> = state
        .get("tasks")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .take(5)
                .filter_map(|t| t.get("title").and_then(Value::as_str))
                .collect()
        })
        .unwrap_or_default();
    let raw_query = format!("{goal_title} {}", task_titles.join(" "));
    let context_query = truncate_chars(&raw_query, 300);

    let (static_prompt, dynamic_prompt) = build_system_prompt(
        deps.memory,
        deps.sessions,
        deps.skills,
        &req.custom_system_prompt,
        &req.perception,
        &req.active_goals,
        context_query,
        mode,
    );

    let mut messages = vec![json!({ "role": "system", "content": static_prompt })];
    if let Some(summary_msg) = build_summary_system_message(&conversation_summary) {
        messages.push(summary_msg);
    }
    messages.extend(history);

    let tick_input = json!({
        "current_time": now_iso_utc(),
        "task_state": state,
        "user_response": req.user_response,
    })
    .to_string();
    messages.push(json!({ "role": "user", "content": tick_input }));
    if !dynamic_prompt.is_empty() {
        messages.push(json!({ "role": "system", "content": dynamic_prompt }));
    }

    append_previous_and_tool_results(
        &mut messages,
        &req.previous_tool_messages,
        &req.assistant_message,
        &req.tool_results,
    );

    let outcome = run_stream_call(
        deps.transport.as_ref(),
        &messages,
        &cfg,
        &req.session_id,
        "",
        None,
        mode,
        deps.memory.has_embedder(),
        true,
        cancel,
        emit,
    );
    if let Some(fatal) = outcome.fatal_result {
        if !fatal.is_empty() {
            emit(fatal);
        }
        return Ok(());
    }

    let emit_response = |text: &str, summary: &str, count: usize, emit: &mut dyn FnMut(String)| {
        let (mut clean, wake) = parse_next_wake(text);
        if clean.trim().eq_ignore_ascii_case("silent") {
            clean.clear();
        }
        emit(format!(
            "RESULT:{}",
            json!({
                "type": "response",
                "text": clean,
                "next_wake_seconds": wake,
                "conversation_summary": summary,
                "summarized_count": count,
            })
        ));
    };

    let mut content_text = outcome.content;
    if outcome.stream_error.is_some() {
        emit(r#"RESULT:{"type":"error","message":"Check-in interrupted"}"#.to_owned());
        return Ok(());
    }

    if let Some(tcs) = outcome.tool_calls {
        let mut msg = json!({
            "role": "assistant",
            "content": content_text,
            "tool_calls": tcs,
        });
        let (mut local_calls, mut device_calls) = split_tool_calls(&tcs, scheduled);

        if !local_calls.is_empty() {
            messages.push(msg.clone());
            let tool_ctx = ToolContext {
                memory: deps.memory,
                sessions: deps.sessions,
                goals: deps.goals,
                skills: deps.skills,
                scheduler: deps.scheduler,
                transport: deps.transport,
                llm_config: &cfg,
                cancel,
            };
            for _ in 0..if scheduled { 2 } else { 6 } {
                for tc in &local_calls {
                    let fn_obj = &tc["function"];
                    let name = normalize_tool_name(fn_obj["name"].as_str().unwrap_or(""));
                    let args = parse_tool_arguments(fn_obj["arguments"].as_str().unwrap_or(""));
                    let result = budget.execute(
                        &tool_ctx,
                        &name,
                        &args,
                        &mut loaded_skill_versions,
                        scheduled,
                    );
                    let clipped = truncate_chars(&result, 8_000).to_string();
                    messages.push(json!({
                        "role": "tool",
                        "tool_call_id": tc["id"].as_str().unwrap_or(""),
                        "content": clipped,
                    }));
                }

                let next = run_stream_call(
                    deps.transport.as_ref(),
                    &messages,
                    &cfg,
                    &req.session_id,
                    "",
                    None,
                    mode,
                    deps.memory.has_embedder(),
                    true,
                    cancel,
                    emit,
                );
                if let Some(fatal) = next.fatal_result {
                    if !fatal.is_empty() {
                        emit(fatal);
                    }
                    return Ok(());
                }
                if next.stream_error.is_some() {
                    emit(r#"RESULT:{"type":"error","message":"Check-in interrupted"}"#.to_owned());
                    return Ok(());
                }
                content_text = next.content;
                if next.tool_calls.is_none() && !content_text.is_empty() {
                    emit_response(&content_text, &conversation_summary, summarized_count, emit);
                    return Ok(());
                }
                if let Some(next_tcs) = next.tool_calls {
                    msg = json!({
                        "role": "assistant",
                        "content": content_text,
                        "tool_calls": next_tcs,
                    });
                    let (next_local, next_device) = split_tool_calls(&next_tcs, scheduled);
                    local_calls = next_local;
                    device_calls = next_device;
                    if !local_calls.is_empty() {
                        messages.push(msg.clone());
                        continue;
                    }
                    if device_calls.is_empty() {
                        emit_response(&content_text, &conversation_summary, summarized_count, emit);
                        return Ok(());
                    }
                } else {
                    emit_response(&content_text, &conversation_summary, summarized_count, emit);
                    return Ok(());
                }
                break;
            }
        }

        if device_calls.is_empty() {
            emit(r#"RESULT:{"type":"error","message":"Unfinished check-in. Review saved progress."}"#.to_owned());
            return Ok(());
        }

        let (clean_text, wake) = parse_next_wake(&content_text);
        let assistant_msg = json!({
            "role": "assistant",
            "content": content_text,
            "tool_calls": msg["tool_calls"],
        })
        .to_string();
        emit(format!(
            "RESULT:{}",
            json!({
                "type": "tool_calls",
                "calls": format_device_calls(&device_calls),
                "assistant_message": assistant_msg,
                "user_message": clean_text,
                "next_wake_seconds": wake,
                "conversation_summary": conversation_summary,
                "summarized_count": summarized_count,
            })
        ));
        return Ok(());
    }

    emit_response(&content_text, &conversation_summary, summarized_count, emit);
    Ok(())
}

pub fn process_heartbeat_stream(
    deps: &AgentDeps<'_>,
    req: HeartbeatRequest,
    cancel: Option<&AtomicBool>,
    emit: &mut dyn FnMut(String),
) -> Result<()> {
    let cfg = LlmConfig::resolve(&req.provider, &req.device_base, &req.model, &req.api_key)?;
    let full_history: Vec<Value> = if req.conversation_history.is_empty() {
        Vec::new()
    } else {
        serde_json::from_str(&req.conversation_history).unwrap_or_default()
    };
    let start = full_history.len().saturating_sub(6);
    let history = &full_history[start..];

    let mut dynamic_sections = Vec::new();
    if let Ok(sched_items) = deps.memory.get_all(Some("schedule_routines"), &[], 10) {
        let sched_lines: Vec<String> = sched_items
            .iter()
            .take(8)
            .filter_map(|m| m.get("memory").and_then(Value::as_str))
            .filter(|s| !s.is_empty())
            .map(|s| format!("- {s}"))
            .collect();
        if !sched_lines.is_empty() {
            dynamic_sections.push(format!(
                "\n═══ USER SCHEDULE & ROUTINES ═══\n{}\n\n\
                 Use this to infer what the user is likely doing right now before reaching out. \
                 Don't interrupt if they're likely busy (class, work, sleeping). \
                 If unsure, a gentle check-in is fine.",
                sched_lines.join("\n")
            ));
        }
    }

    let goals_summary = format_active_goals(&req.active_goals);
    if !goals_summary.is_empty() {
        dynamic_sections.push(format!("\n═══ ACTIVE GOALS ═══\n{goals_summary}"));
    }
    if !req.perception.is_empty() {
        dynamic_sections.push(format!("\n═══ CURRENT CONTEXT ═══\n{}", req.perception));
    }

    let identity = if req.custom_system_prompt.trim().is_empty() {
        DEFAULT_IDENTITY
    } else {
        req.custom_system_prompt.trim()
    };
    let static_prompt = format!("{identity}\n\n{HEARTBEAT_SYSTEM_PROMPT}");
    let mut messages = vec![json!({ "role": "system", "content": static_prompt })];
    if !dynamic_sections.is_empty() {
        messages.push(json!({ "role": "system", "content": dynamic_sections.join("\n") }));
    }
    messages.extend_from_slice(history);
    messages.push(json!({
        "role": "user",
        "content": json!({
            "current_time": now_iso_utc(),
            "reason": "periodic_heartbeat",
        }).to_string(),
    }));

    match call_api_with_tool_fallback(
        deps.transport.as_ref(),
        &messages,
        &cfg,
        false,
        "",
        "",
        None,
        "default",
        false,
        cancel,
    ) {
        Ok(data) => {
            let content = data
                .get("choices")
                .and_then(Value::as_array)
                .and_then(|c| c.first())
                .and_then(|c| c.get("message"))
                .and_then(|m| m.get("content"))
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim();
            let should_tick = content.trim().eq_ignore_ascii_case("TICK");
            emit(format!(
                "RESULT:{}",
                json!({ "type": "decision", "should_tick": should_tick })
            ));
        }
        Err(err) => {
            emit(format!(
                "RESULT:{}",
                json!({
                    "type": "decision",
                    "should_tick": false,
                    "error": err.to_string(),
                })
            ));
        }
    }
    Ok(())
}
