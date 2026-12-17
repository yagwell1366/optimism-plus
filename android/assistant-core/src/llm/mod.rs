pub mod catalog;
pub mod client;

use std::sync::atomic::{AtomicBool, Ordering};

use serde_json::Value;

use crate::config::{LlmConfig, ProviderId};
use crate::error::{CoreError, Result};

/// Events emitted by an SSE chat completion stream.
#[derive(Debug, Clone)]
pub enum StreamEvent {
    Content(String),
    Keepalive,
    Done {
        tool_calls: Option<Vec<Value>>,
        error: Option<String>,
    },
}

/// Transport error distinguishing HTTP status errors from transient network/transport failures.
#[derive(Debug)]
pub enum TransportError {
    HttpStatus { status: u16, body: String },
    Connection(String),
    Cancelled,
}

impl std::fmt::Display for TransportError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::HttpStatus { status, body } => write!(f, "API error {status}: {body}"),
            Self::Connection(msg) => f.write_str(msg),
            Self::Cancelled => f.write_str("Cancelled"),
        }
    }
}

impl From<TransportError> for CoreError {
    fn from(err: TransportError) -> Self {
        match err {
            TransportError::Cancelled => CoreError::Cancelled,
            other => CoreError::Upstream(other.to_string()),
        }
    }
}

#[inline]
pub fn check_cancelled(cancel: Option<&AtomicBool>) -> std::result::Result<(), TransportError> {
    if cancel.is_some_and(|flag| flag.load(Ordering::Acquire)) {
        return Err(TransportError::Cancelled);
    }
    Ok(())
}

/// Abstract LLM & provider HTTP transport enabling zero-mocking, deterministic testing.
pub trait LlmTransport: Send + Sync {
    fn get_json(&self, url: &str, api_key: &str, provider: ProviderId) -> Result<Value>;

    fn post_embeddings(
        &self,
        url: &str,
        api_key: &str,
        provider: ProviderId,
        payload: &Value,
    ) -> Result<Value>;

    fn post_chat_completion(
        &self,
        config: &LlmConfig,
        payload: &Value,
        cancel: Option<&AtomicBool>,
    ) -> std::result::Result<Value, TransportError>;

    fn stream_chat_completion(
        &self,
        config: &LlmConfig,
        payload: &Value,
        cancel: Option<&AtomicBool>,
        on_event: &mut dyn FnMut(StreamEvent),
    ) -> std::result::Result<(), TransportError>;
}
