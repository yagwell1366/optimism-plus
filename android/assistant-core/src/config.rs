use url::Url;

use crate::error::{CoreError, Result};

pub const DEFAULT_LLM_MODEL: &str = "openai/gpt-4o-mini";
pub const DEFAULT_USER_ID: &str = "default";
pub const PROMPT_SEPARATOR: &str = "\n\n---DYNAMIC---\n\n";
pub const LOCAL_EMBEDDER_ID: &str = "local:potion-base-4m";
pub const DEDUP_COSINE_THRESHOLD: f32 = 0.85;
pub const COSINE_FLOOR: f64 = 0.55;
pub const MAX_NOTES: usize = 10;
pub const MAX_MEMORY_LEN: usize = 4096;
pub const MAX_SECTION_LEN: usize = 64;
pub const MAX_TAGS: usize = 32;
pub const MAX_TAG_LEN: usize = 64;
pub const MAX_IMAGE_DATA_LEN: usize = 11_184_840;
pub const MAX_MD_BYTES: usize = 131_072;

pub const OPENAI_BASE_URL: &str = "https://api.openai.com/v1";
pub const OPENROUTER_BASE_URL: &str = "https://openrouter.ai/api/v1";

pub const HEARTBEAT_INTERVAL_MS: i64 = 9_000_000; // 150 minutes
pub const GOAL_THROTTLE_MS: i64 = 300_000; // 5 minutes

/// Supported LLM/embedding API providers.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ProviderId {
    OpenAi,
    OpenRouter,
}

impl ProviderId {
    pub fn parse(raw: &str) -> Result<Self> {
        match raw.trim() {
            "openai" => Ok(Self::OpenAi),
            "openrouter" => Ok(Self::OpenRouter),
            other => Err(CoreError::Validation(format!(
                "Unsupported provider: {other}"
            ))),
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::OpenAi => "openai",
            Self::OpenRouter => "openrouter",
        }
    }

    pub fn default_base_url(self) -> &'static str {
        match self {
            Self::OpenAi => OPENAI_BASE_URL,
            Self::OpenRouter => OPENROUTER_BASE_URL,
        }
    }
}

/// Active LLM endpoint configuration used for chat, profile synthesis, and maintenance.
#[derive(Debug, Clone)]
pub struct LlmConfig {
    pub provider: ProviderId,
    pub base_url: String,
    pub model: String,
    pub api_key: String,
}

impl LlmConfig {
    pub fn resolve(provider: &str, base: &str, model: &str, api_key: &str) -> Result<Self> {
        let provider_id = ProviderId::parse(provider)?;
        let clean_base = if base.trim().is_empty() {
            provider_id.default_base_url().to_string()
        } else {
            validate_endpoint_base(base)?
        };
        Ok(Self {
            provider: provider_id,
            base_url: clean_base,
            model: model.trim().to_string(),
            api_key: api_key.trim().to_string(),
        })
    }

    pub fn chat_endpoint(&self) -> String {
        format!("{}/chat/completions", self.base_url.trim_end_matches('/'))
    }
}

/// Returns true iff `base` parses as a URL targeting `localhost` or `127.0.0.1`.
pub fn is_loopback_base(base: &str) -> bool {
    let trimmed = base.trim();
    if trimmed.is_empty() {
        return false;
    }
    let Ok(url) = Url::parse(trimmed) else {
        return false;
    };
    matches!(url.host_str(), Some("localhost") | Some("127.0.0.1"))
}

/// Validates an optional custom API base URL.
///
/// Permits `https://` anywhere and `http://` strictly for loopback (`localhost`, `127.0.0.1`).
/// Rejects embedded credentials, query strings, and fragments.
pub fn validate_endpoint_base(base: &str) -> Result<String> {
    let clean = base.trim().trim_end_matches('/');
    if clean.is_empty() {
        return Ok(String::new());
    }
    let url =
        Url::parse(clean).map_err(|_| CoreError::Validation("Invalid model endpoint".into()))?;
    let host = url.host_str().unwrap_or("");
    let allowed_scheme = url.scheme() == "https"
        || (url.scheme() == "http" && matches!(host, "localhost" | "127.0.0.1"));
    if !allowed_scheme
        || host.is_empty()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return Err(CoreError::Validation("Invalid model endpoint".into()));
    }
    Ok(clean.to_string())
}

pub fn confidence_for(source: &str) -> f64 {
    match source {
        "explicit" => 0.95,
        "inferred" => 0.65,
        "sensor" => 0.8,
        _ => 0.5,
    }
}
