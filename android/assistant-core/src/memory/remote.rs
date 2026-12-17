use std::sync::Arc;

use serde_json::{json, Value};

use crate::config::ProviderId;
use crate::error::{CoreError, Result};
use crate::llm::LlmTransport;
use crate::memory::scoring::pack_normalized;
use crate::memory::Embedder;

/// OpenAI-compatible / OpenRouter `/embeddings` client with L2 normalization.
pub struct RemoteEmbedder {
    base_url: String,
    api_key: String,
    model: String,
    provider: ProviderId,
    id: String,
    transport: Arc<dyn LlmTransport>,
}

impl RemoteEmbedder {
    pub fn new(
        base_url: String,
        api_key: String,
        model: String,
        provider: ProviderId,
        transport: Arc<dyn LlmTransport>,
    ) -> Result<Self> {
        let clean_base = base_url.trim().trim_end_matches('/').to_string();
        let clean_model = model.trim().to_string();
        if clean_base.is_empty() || clean_model.is_empty() {
            return Err(CoreError::Validation(
                "Embedding base URL and model are required".into(),
            ));
        }
        let id = format!("{}:{clean_base}:{clean_model}", provider.as_str());
        Ok(Self {
            base_url: clean_base,
            api_key: api_key.trim().to_string(),
            model: clean_model,
            provider,
            id,
            transport,
        })
    }
}

impl Embedder for RemoteEmbedder {
    fn embedder_id(&self) -> &str {
        &self.id
    }

    fn is_remote(&self) -> bool {
        true
    }

    fn encode_batch(&self, texts: &[String]) -> Result<Vec<Option<Vec<u8>>>> {
        if texts.is_empty() {
            return Ok(Vec::new());
        }
        let url = format!("{}/embeddings", self.base_url);
        let payload = json!({
            "model": self.model,
            "input": texts,
        });
        let resp = self
            .transport
            .post_embeddings(&url, &self.api_key, self.provider, &payload)?;
        let data = resp
            .get("data")
            .and_then(Value::as_array)
            .ok_or_else(|| CoreError::Upstream("Unexpected embedding response".into()))?;
        if data.len() != texts.len() {
            return Err(CoreError::Upstream("Unexpected embedding response".into()));
        }

        let mut indexed: Vec<(usize, &Value)> = data
            .iter()
            .enumerate()
            .map(|(i, row)| {
                let idx = row
                    .get("index")
                    .and_then(Value::as_u64)
                    .map(|v| v as usize)
                    .unwrap_or(i);
                (idx, row)
            })
            .collect();
        indexed.sort_by_key(|(idx, _)| *idx);

        let mut out = Vec::with_capacity(texts.len());
        for (_, row) in indexed {
            let packed = row
                .get("embedding")
                .and_then(Value::as_array)
                .and_then(|arr| {
                    let vals: Option<Vec<f64>> = arr.iter().map(Value::as_f64).collect();
                    vals.and_then(|v| pack_normalized(&v))
                });
            out.push(packed);
        }
        Ok(out)
    }
}
