use std::collections::VecDeque;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

use parking_lot::Mutex;
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::config::{ProviderId, OPENAI_BASE_URL};
use crate::error::{CoreError, Result};
use crate::llm::LlmTransport;

const CACHE_TTL: Duration = Duration::from_secs(300);
const CACHE_CAPACITY: usize = 48;

pub const EFFORT_ORDER: &[&str] = &["none", "minimal", "low", "medium", "high", "xhigh", "max"];

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReasoningCapabilities {
    pub supported: bool,
    pub mandatory: bool,
    #[serde(default)]
    pub supported_efforts: Vec<String>,
    #[serde(default)]
    pub default_effort: Option<String>,
    #[serde(default)]
    pub default_enabled: Option<bool>,
}

impl ReasoningCapabilities {
    pub fn unsupported() -> Self {
        Self {
            supported: false,
            mandatory: false,
            supported_efforts: Vec::new(),
            default_effort: None,
            default_enabled: None,
        }
    }
}

pub fn effort_rank(effort: &str) -> Option<usize> {
    let lower = effort.trim().to_ascii_lowercase();
    EFFORT_ORDER.iter().position(|&e| e == lower)
}

fn sort_efforts_ascending(raw: Vec<String>) -> Vec<String> {
    let mut deduped: Vec<String> = Vec::with_capacity(raw.len());
    for item in raw {
        let norm = item.trim().to_ascii_lowercase();
        if !norm.is_empty() && !deduped.contains(&norm) {
            deduped.push(norm);
        }
    }
    deduped.sort_by_key(|e| effort_rank(e).unwrap_or(usize::MAX));
    deduped
}

/// Deterministic reasoning capability inference for official OpenAI model IDs
/// (OpenAI's `/v1/models` endpoint omits capability metadata).
pub fn infer_openai_reasoning(model_id: &str) -> Option<ReasoningCapabilities> {
    let id = model_id.trim().to_ascii_lowercase();
    if id.is_empty() {
        return None;
    }

    // Known non-reasoning OpenAI models (including chat-latest aliases and legacy o1-mini/preview).
    if id.ends_with("-chat-latest")
        || id.starts_with("gpt-4")
        || id.starts_with("gpt-3.5")
        || id.starts_with("chatgpt-4o")
        || id == "o1-mini"
        || id.starts_with("o1-mini-")
        || id == "o1-preview"
        || id.starts_with("o1-preview-")
        || id.starts_with("davinci")
        || id.starts_with("babbage")
    {
        return Some(ReasoningCapabilities::unsupported());
    }

    // OpenAI o-series reasoning models (o1, o1-pro, o3, o3-mini, o3-pro, o4-mini).
    if id == "o1"
        || id.starts_with("o1-")
        || id == "o3"
        || id.starts_with("o3-")
        || id == "o4-mini"
        || id.starts_with("o4-mini-")
    {
        return Some(ReasoningCapabilities {
            supported: true,
            mandatory: true,
            supported_efforts: vec!["low".into(), "medium".into(), "high".into()],
            default_effort: Some("medium".into()),
            default_enabled: Some(true),
        });
    }

    // GPT-5.1 Codex variants require reasoning (low/medium/high).
    if id.starts_with("gpt-5.1-codex") {
        return Some(ReasoningCapabilities {
            supported: true,
            mandatory: true,
            supported_efforts: vec!["low".into(), "medium".into(), "high".into()],
            default_effort: Some("medium".into()),
            default_enabled: Some(true),
        });
    }

    // GPT-5.1 supports turning reasoning off ("none") through "high".
    if id == "gpt-5.1" || id.starts_with("gpt-5.1-") {
        return Some(ReasoningCapabilities {
            supported: true,
            mandatory: false,
            supported_efforts: vec!["none".into(), "low".into(), "medium".into(), "high".into()],
            default_effort: Some("none".into()),
            default_enabled: Some(false),
        });
    }

    // GPT-5.2+ supports "none" through "xhigh".
    if id.starts_with("gpt-5.") {
        return Some(ReasoningCapabilities {
            supported: true,
            mandatory: false,
            supported_efforts: vec![
                "none".into(),
                "low".into(),
                "medium".into(),
                "high".into(),
                "xhigh".into(),
            ],
            default_effort: Some("medium".into()),
            default_enabled: Some(true),
        });
    }

    // Base GPT-5 / gpt-5-mini / gpt-5-nano require reasoning (minimal..high).
    if id == "gpt-5" || id.starts_with("gpt-5-") {
        return Some(ReasoningCapabilities {
            supported: true,
            mandatory: true,
            supported_efforts: vec![
                "minimal".into(),
                "low".into(),
                "medium".into(),
                "high".into(),
            ],
            default_effort: Some("medium".into()),
            default_enabled: Some(true),
        });
    }

    // GPT-6 series.
    if id == "gpt-6" || id.starts_with("gpt-6-") || id.starts_with("gpt-6.") {
        return Some(ReasoningCapabilities {
            supported: true,
            mandatory: true,
            supported_efforts: vec!["low".into(), "medium".into(), "high".into(), "xhigh".into()],
            default_effort: Some("medium".into()),
            default_enabled: Some(true),
        });
    }

    None
}

fn extract_reasoning_capabilities(
    provider: ProviderId,
    base_url: &str,
    m: &Value,
) -> Option<ReasoningCapabilities> {
    let params: Option<Vec<&str>> = m
        .get("supported_parameters")
        .and_then(Value::as_array)
        .map(|arr| arr.iter().filter_map(Value::as_str).collect());

    if let Some(obj) = m.get("reasoning").and_then(Value::as_object) {
        let mandatory = obj
            .get("mandatory")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let default_effort = obj
            .get("default_effort")
            .and_then(Value::as_str)
            .map(|s| s.trim().to_ascii_lowercase())
            .filter(|s| !s.is_empty());
        let default_enabled = obj.get("default_enabled").and_then(Value::as_bool);

        let mut efforts: Vec<String> = obj
            .get("supported_efforts")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .map(|s| s.trim().to_ascii_lowercase())
                    .filter(|s| !s.is_empty())
                    .collect()
            })
            .unwrap_or_default();

        if mandatory {
            efforts.retain(|e| e != "none");
        }
        let supported_efforts = sort_efforts_ascending(efforts);

        return Some(ReasoningCapabilities {
            supported: true,
            mandatory,
            supported_efforts,
            default_effort,
            default_enabled,
        });
    }

    if let Some(ref p) = params {
        let has_reasoning = p.contains(&"reasoning");
        let has_effort = p.contains(&"reasoning_effort");
        if !has_reasoning && !has_effort {
            return Some(ReasoningCapabilities::unsupported());
        }
        let supported_efforts = if has_effort {
            EFFORT_ORDER.iter().map(|s| (*s).to_string()).collect()
        } else {
            Vec::new()
        };
        return Some(ReasoningCapabilities {
            supported: true,
            mandatory: false,
            supported_efforts,
            default_effort: None,
            default_enabled: None,
        });
    }

    if provider == ProviderId::OpenAi && base_url == OPENAI_BASE_URL {
        let id = m.get("id").and_then(Value::as_str).unwrap_or("");
        return infer_openai_reasoning(id);
    }

    None
}

const OPENAI_VISION_MODELS: &[&str] = &[
    "gpt-4o-mini",
    "gpt-4o",
    "gpt-4.1",
    "gpt-4.1-mini",
    "gpt-4.1-nano",
];

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ModelKind {
    Chat,
    Embedding,
    Audio,
}

impl ModelKind {
    pub fn parse(raw: &str) -> Result<Self> {
        match raw.trim() {
            "chat" => Ok(Self::Chat),
            "embedding" => Ok(Self::Embedding),
            "audio" => Ok(Self::Audio),
            other => Err(CoreError::Validation(format!(
                "Unsupported model kind: {other}"
            ))),
        }
    }
}

#[derive(Clone, PartialEq, Eq)]
struct CacheKey {
    provider: ProviderId,
    kind: ModelKind,
    base_url: String,
    key_hash: [u8; 32],
}

struct CacheEntry {
    key: CacheKey,
    expires_at: Instant,
    value: Value,
}

/// Bounded 48-entry LRU cache with 5-minute TTL for provider model catalogs.
pub struct CatalogCache {
    entries: Mutex<VecDeque<CacheEntry>>,
}

impl CatalogCache {
    pub fn new() -> Self {
        Self {
            entries: Mutex::new(VecDeque::with_capacity(CACHE_CAPACITY)),
        }
    }

    pub fn fetch_models(
        &self,
        transport: &dyn LlmTransport,
        provider: ProviderId,
        base_url: &str,
        api_key: &str,
        kind: ModelKind,
    ) -> Result<Value> {
        let base = base_url.trim_end_matches('/');
        let key_hash: [u8; 32] = Sha256::digest(api_key.as_bytes()).into();
        let cache_key = CacheKey {
            provider,
            kind,
            base_url: base.to_string(),
            key_hash,
        };

        let now = Instant::now();
        {
            let mut entries = self.entries.lock();
            if let Some(pos) = entries.iter().position(|e| e.key == cache_key) {
                if entries[pos].expires_at > now {
                    let entry = entries.remove(pos).unwrap();
                    let val = entry.value.clone();
                    entries.push_back(entry);
                    return Ok(val);
                }
                entries.remove(pos);
            }
        }

        let result = download_models(transport, provider, base, api_key, kind)?;
        let mut entries = self.entries.lock();
        if let Some(pos) = entries.iter().position(|e| e.key == cache_key) {
            entries.remove(pos);
        }
        entries.push_back(CacheEntry {
            key: cache_key,
            expires_at: Instant::now() + CACHE_TTL,
            value: result.clone(),
        });
        while entries.len() > CACHE_CAPACITY {
            entries.pop_front();
        }
        Ok(result)
    }

    fn get_cached(
        &self,
        provider: ProviderId,
        base_url: &str,
        api_key: &str,
        kind: ModelKind,
    ) -> Option<Value> {
        let base = base_url.trim_end_matches('/');
        let key_hash: [u8; 32] = Sha256::digest(api_key.as_bytes()).into();
        let cache_key = CacheKey {
            provider,
            kind,
            base_url: base.to_string(),
            key_hash,
        };
        let now = Instant::now();
        let entries = self.entries.lock();
        entries
            .iter()
            .find(|e| e.key == cache_key && e.expires_at > now)
            .map(|e| e.value.clone())
    }

    /// Best-effort, non-fatal lookup of per-model reasoning capabilities.
    /// - OpenRouter: reads from LRU cache (or fetches `/models` once per 5 min).
    /// - Official OpenAI: checks cache, then falls back to deterministic model-ID rules with zero network calls.
    /// - Custom OpenAI-compatible: checks cache only (avoids unexpected `/models` calls on minimal servers).
    pub fn lookup_reasoning(
        &self,
        transport: &dyn LlmTransport,
        provider: ProviderId,
        base_url: &str,
        api_key: &str,
        model_id: &str,
    ) -> Option<ReasoningCapabilities> {
        let base = base_url.trim_end_matches('/');
        let catalog = match provider {
            ProviderId::OpenRouter => self
                .fetch_models(transport, provider, base, api_key, ModelKind::Chat)
                .ok(),
            ProviderId::OpenAi => self.get_cached(provider, base, api_key, ModelKind::Chat),
        };

        if let Some(cat) = catalog {
            if let Some(model_obj) =
                cat.get("models")
                    .and_then(Value::as_array)
                    .and_then(|models| {
                        models
                            .iter()
                            .find(|m| m.get("id").and_then(Value::as_str) == Some(model_id))
                    })
            {
                if let Some(reasoning_val) = model_obj.get("reasoning").filter(|v| !v.is_null()) {
                    if let Ok(caps) =
                        serde_json::from_value::<ReasoningCapabilities>(reasoning_val.clone())
                    {
                        return Some(caps);
                    }
                }
            }
        }

        if provider == ProviderId::OpenAi && base == OPENAI_BASE_URL {
            return infer_openai_reasoning(model_id);
        }

        None
    }
}

impl Default for CatalogCache {
    fn default() -> Self {
        Self::new()
    }
}

fn specialized_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(
            r"(?i)(?:^|[-_./: ])(?:embed(?:ding)?s?|rerank(?:er)?|moderation|guard|safeguard|classifier|classification|transcription|whisper|tts|router)(?:$|[-_./: ])",
        )
        .unwrap()
    })
}

fn embedding_hint_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)embed(?:ding)?s?|bge-|e5-|nomic-|gte-|mxbai-|jina-").unwrap()
    })
}

fn audio_hint_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)whisper|transcrib|stt|tts|speech|audio|kokoro|parakeet").unwrap()
    })
}

fn is_language_model(model: &Value) -> bool {
    let Some(arch) = model.get("architecture").and_then(Value::as_object) else {
        return false;
    };
    let Some(inputs) = arch.get("input_modalities").and_then(Value::as_array) else {
        return false;
    };
    let Some(outputs) = arch.get("output_modalities").and_then(Value::as_array) else {
        return false;
    };
    let has_text_in = inputs.iter().any(|v| v.as_str() == Some("text"));
    let only_text_out = outputs.len() == 1 && outputs[0].as_str() == Some("text");
    if !has_text_in || !only_text_out {
        return false;
    }
    let id = model
        .get("id")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_lowercase();
    if id.starts_with("openrouter/") || id == "relace/relace-search" {
        return false;
    }
    let suffix = id.split_once('/').map(|(_, s)| s).unwrap_or(&id);
    !specialized_re().is_match(suffix)
}

fn is_embedding_model(model: &Value) -> bool {
    if let Some(outputs) = model
        .get("architecture")
        .and_then(|a| a.get("output_modalities"))
        .and_then(Value::as_array)
    {
        if outputs.iter().any(|v| v.as_str() == Some("embeddings")) {
            return true;
        }
    }
    let id = model.get("id").and_then(Value::as_str).unwrap_or("");
    embedding_hint_re().is_match(id)
}

fn input_modalities(provider: ProviderId, base_url: &str, model: &Value) -> Vec<&'static str> {
    let raw = model
        .get("architecture")
        .and_then(|a| a.get("input_modalities"))
        .or_else(|| model.get("input_modalities"));
    if raw.is_none() && provider == ProviderId::OpenAi && base_url == OPENAI_BASE_URL {
        let id = model.get("id").and_then(Value::as_str).unwrap_or("");
        if OPENAI_VISION_MODELS.contains(&id) {
            return vec!["text", "image"];
        }
    }
    let Some(arr) = raw.and_then(Value::as_array) else {
        return Vec::new();
    };
    if !arr.iter().any(|v| v.as_str() == Some("text")) {
        return Vec::new();
    }
    if arr.iter().any(|v| v.as_str() == Some("image")) {
        vec!["text", "image"]
    } else {
        vec!["text"]
    }
}

fn format_model(provider: ProviderId, base_url: &str, m: &Value) -> Option<Value> {
    let id = m.get("id").and_then(Value::as_str)?.trim();
    if id.is_empty() {
        return None;
    }
    let name = m
        .get("name")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .unwrap_or(id);
    let mut obj = json!({
        "id": id,
        "name": name,
        "input_modalities": input_modalities(provider, base_url, m),
    });
    if let Some(reasoning) = extract_reasoning_capabilities(provider, base_url, m) {
        obj["reasoning"] = json!(reasoning);
    }
    Some(obj)
}

fn download_models(
    transport: &dyn LlmTransport,
    provider: ProviderId,
    base_url: &str,
    api_key: &str,
    kind: ModelKind,
) -> Result<Value> {
    let base = base_url.trim_end_matches('/');

    if kind == ModelKind::Embedding && provider == ProviderId::OpenRouter {
        let embed_url = format!("{base}/embeddings/models");
        if let Ok(resp) = transport.get_json(&embed_url, api_key, provider) {
            if let Some(arr) = resp.get("data").and_then(Value::as_array) {
                if !arr.is_empty() {
                    let models: Vec<Value> = arr
                        .iter()
                        .filter_map(|m| format_model(provider, base, m))
                        .collect();
                    return Ok(json!({ "models": models }));
                }
            }
        }
    }

    let url = format!("{base}/models");
    let resp = transport.get_json(&url, api_key, provider)?;
    let raw_models = resp
        .get("data")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();

    match kind {
        ModelKind::Embedding => {
            let mut items: Vec<Value> = raw_models
                .iter()
                .filter(|m| provider != ProviderId::OpenRouter || is_embedding_model(m))
                .filter_map(|m| format_model(provider, base, m))
                .collect();
            if provider == ProviderId::OpenAi {
                let re = embedding_hint_re();
                items.sort_by(|a, b| {
                    let aid = a["id"].as_str().unwrap_or("");
                    let bid = b["id"].as_str().unwrap_or("");
                    let ap = usize::from(!re.is_match(aid));
                    let bp = usize::from(!re.is_match(bid));
                    ap.cmp(&bp).then_with(|| aid.cmp(bid))
                });
            }
            Ok(json!({ "models": items }))
        }
        ModelKind::Audio => {
            let re = audio_hint_re();
            let mut items: Vec<Value> = raw_models
                .iter()
                .filter_map(|m| format_model(provider, base, m))
                .collect();
            items.sort_by(|a, b| {
                let aid = a["id"].as_str().unwrap_or("");
                let bid = b["id"].as_str().unwrap_or("");
                let ap = usize::from(!re.is_match(aid));
                let bp = usize::from(!re.is_match(bid));
                ap.cmp(&bp).then_with(|| aid.cmp(bid))
            });
            Ok(json!({ "models": items }))
        }
        ModelKind::Chat => {
            let items: Vec<Value> = raw_models
                .iter()
                .filter(|m| provider != ProviderId::OpenRouter || is_language_model(m))
                .filter_map(|m| format_model(provider, base, m))
                .collect();
            Ok(json!({ "models": items }))
        }
    }
}
