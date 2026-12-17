use std::collections::BTreeMap;
use std::io::{BufRead, BufReader};
use std::sync::atomic::AtomicBool;
use std::time::Duration;

use serde_json::{json, Value};

use crate::config::{LlmConfig, ProviderId};
use crate::error::{CoreError, Result};
use crate::llm::{check_cancelled, LlmTransport, StreamEvent, TransportError};

/// Production HTTP/1.1 + rustls transport with retries, `Retry-After` handling,
/// SSE streaming parser, reasoning keepalives, and cooperative cancellation.
pub struct HttpLlmTransport {
    short_agent: ureq::Agent,
    long_agent: ureq::Agent,
    stream_agent: ureq::Agent,
}

impl HttpLlmTransport {
    pub fn new() -> Self {
        let short_agent = ureq::AgentBuilder::new()
            .timeout_connect(Duration::from_secs(15))
            .timeout(Duration::from_secs(30))
            .user_agent("OptimismPlus/1.0")
            .build();
        let long_agent = ureq::AgentBuilder::new()
            .timeout_connect(Duration::from_secs(30))
            .timeout(Duration::from_secs(120))
            .user_agent("OptimismPlus/1.0")
            .build();
        let stream_agent = ureq::AgentBuilder::new()
            .timeout_connect(Duration::from_secs(30))
            .timeout_read(Duration::from_secs(90))
            .timeout_write(Duration::from_secs(30))
            .user_agent("OptimismPlus/1.0")
            .build();
        Self {
            short_agent,
            long_agent,
            stream_agent,
        }
    }
}

impl Default for HttpLlmTransport {
    fn default() -> Self {
        Self::new()
    }
}

fn apply_headers(
    mut req: ureq::Request,
    api_key: &str,
    provider: ProviderId,
    stream: bool,
) -> ureq::Request {
    req = req.set("Content-Type", "application/json");
    if !api_key.is_empty() {
        req = req.set("Authorization", &format!("Bearer {api_key}"));
    }
    if stream {
        req = req.set("Accept", "text/event-stream");
    }
    if provider == ProviderId::OpenRouter {
        req = req.set("X-Title", "Optimism +");
    }
    req
}

fn sleep_cancellable(
    delay: Duration,
    cancel: Option<&AtomicBool>,
) -> std::result::Result<(), TransportError> {
    let mut remaining = delay;
    let step = Duration::from_millis(100);
    while !remaining.is_zero() {
        check_cancelled(cancel)?;
        let chunk = remaining.min(step);
        std::thread::sleep(chunk);
        remaining = remaining.saturating_sub(chunk);
    }
    check_cancelled(cancel)
}

pub(crate) fn strip_think_chunk(raw: &str, in_think_block: &mut bool) -> String {
    if !*in_think_block && !raw.contains("<think>") {
        return raw.to_string();
    }
    let mut out = String::new();
    let mut rest = raw;
    while !rest.is_empty() {
        if *in_think_block {
            if let Some((_, after)) = rest.split_once("</think>") {
                *in_think_block = false;
                rest = after;
            } else {
                break;
            }
        } else if let Some((before, after)) = rest.split_once("<think>") {
            out.push_str(before);
            *in_think_block = true;
            rest = after;
        } else {
            out.push_str(rest);
            break;
        }
    }
    out
}

impl LlmTransport for HttpLlmTransport {
    fn get_json(&self, url: &str, api_key: &str, provider: ProviderId) -> Result<Value> {
        let mut req = self.short_agent.get(url);
        if !api_key.is_empty() {
            req = req.set("Authorization", &format!("Bearer {api_key}"));
        }
        if provider == ProviderId::OpenRouter {
            req = req.set("X-Title", "Optimism +");
        }
        let resp = req
            .call()
            .map_err(|e| CoreError::Upstream(format!("GET {url} failed: {e}")))?;
        let val: Value = resp
            .into_json()
            .map_err(|e| CoreError::Upstream(format!("Invalid JSON response: {e}")))?;
        Ok(val)
    }

    fn post_embeddings(
        &self,
        url: &str,
        api_key: &str,
        provider: ProviderId,
        payload: &Value,
    ) -> Result<Value> {
        let req = apply_headers(self.short_agent.post(url), api_key, provider, false);
        let resp = req
            .send_json(payload.clone())
            .map_err(|e| CoreError::Upstream(format!("Embedding request failed: {e}")))?;
        let val: Value = resp
            .into_json()
            .map_err(|e| CoreError::Upstream(format!("Invalid embedding JSON: {e}")))?;
        Ok(val)
    }

    fn post_chat_completion(
        &self,
        config: &LlmConfig,
        payload: &Value,
        cancel: Option<&AtomicBool>,
    ) -> std::result::Result<Value, TransportError> {
        let url = config.chat_endpoint();
        let mut last_err = TransportError::Connection("Request failed".into());

        for attempt in 0..5 {
            check_cancelled(cancel)?;
            let req = apply_headers(
                self.long_agent.post(&url),
                &config.api_key,
                config.provider,
                false,
            );
            match req.send_json(payload.clone()) {
                Ok(resp) => {
                    return resp
                        .into_json::<Value>()
                        .map_err(|e| TransportError::Connection(e.to_string()));
                }
                Err(ureq::Error::Status(code, resp)) => {
                    if matches!(code, 429 | 503) && attempt < 4 {
                        let delay_secs = resp
                            .header("Retry-After")
                            .and_then(|s| s.parse::<f64>().ok())
                            .unwrap_or((2 * (attempt + 1)) as f64)
                            .clamp(0.5, 60.0);
                        sleep_cancellable(Duration::from_secs_f64(delay_secs), cancel)?;
                        continue;
                    }
                    let body = resp.into_string().unwrap_or_default();
                    return Err(TransportError::HttpStatus { status: code, body });
                }
                Err(ureq::Error::Transport(t)) => {
                    last_err = TransportError::Connection(t.to_string());
                    if attempt < 4 {
                        sleep_cancellable(Duration::from_secs((2 * (attempt + 1)) as u64), cancel)?;
                        continue;
                    }
                }
            }
        }
        Err(last_err)
    }

    fn stream_chat_completion(
        &self,
        config: &LlmConfig,
        payload: &Value,
        cancel: Option<&AtomicBool>,
        on_event: &mut dyn FnMut(StreamEvent),
    ) -> std::result::Result<(), TransportError> {
        let url = config.chat_endpoint();
        let max_retries = 5usize;
        let mut accumulated_tool_calls: BTreeMap<usize, Value> = BTreeMap::new();
        let mut mid_stream_error: Option<String> = None;

        for attempt in 0..max_retries {
            accumulated_tool_calls.clear();
            let mut got_any_content = false;
            let mut in_think_block = false;
            mid_stream_error = None;
            let mut stream_done = false;
            check_cancelled(cancel)?;

            let req = apply_headers(
                self.stream_agent.post(&url),
                &config.api_key,
                config.provider,
                true,
            );

            match req.send_json(payload.clone()) {
                Ok(resp) => {
                    let reader = BufReader::new(resp.into_reader());
                    let mut transport_err: Option<TransportError> = None;

                    for line_res in reader.lines() {
                        check_cancelled(cancel)?;
                        let line = match line_res {
                            Ok(l) => l,
                            Err(e) => {
                                transport_err = Some(TransportError::Connection(e.to_string()));
                                break;
                            }
                        };
                        let trimmed = line.trim_end_matches('\r');
                        let Some(data_str) = trimmed.strip_prefix("data: ") else {
                            continue;
                        };
                        if data_str.trim() == "[DONE]" {
                            stream_done = true;
                            continue;
                        }
                        if stream_done {
                            continue;
                        }
                        let Ok(chunk) = serde_json::from_str::<Value>(data_str) else {
                            continue;
                        };

                        if let Some(err_obj) = chunk.get("error").filter(|v| !v.is_null()) {
                            let msg = err_obj
                                .get("message")
                                .and_then(Value::as_str)
                                .unwrap_or("Provider error")
                                .to_string();
                            mid_stream_error = Some(msg.clone());
                            if !got_any_content {
                                transport_err = Some(TransportError::Connection(msg));
                                break;
                            }
                            stream_done = true;
                            continue;
                        }

                        let Some(choice) = chunk
                            .get("choices")
                            .and_then(Value::as_array)
                            .and_then(|c| c.first())
                        else {
                            continue;
                        };

                        let delta = choice.get("delta").and_then(Value::as_object);
                        let finish_reason = choice.get("finish_reason").and_then(Value::as_str);

                        if let Some(d) = delta {
                            let is_non_empty_reasoning = |v: &Value| match v {
                                Value::String(s) => !s.is_empty(),
                                Value::Array(a) => !a.is_empty(),
                                Value::Object(o) => !o.is_empty(),
                                _ => false,
                            };
                            let has_reasoning =
                                ["reasoning_content", "reasoning", "reasoning_details"]
                                    .iter()
                                    .filter_map(|k| d.get(*k))
                                    .any(is_non_empty_reasoning);
                            if has_reasoning {
                                on_event(StreamEvent::Keepalive);
                            }

                            if let Some(raw_text) = d.get("content").and_then(Value::as_str) {
                                let text = strip_think_chunk(raw_text, &mut in_think_block);
                                if !text.trim().is_empty() {
                                    got_any_content = true;
                                    on_event(StreamEvent::Content(text));
                                }
                            }

                            if let Some(tcs) = d.get("tool_calls").and_then(Value::as_array) {
                                for tc in tcs {
                                    let idx = tc.get("index").and_then(Value::as_u64).unwrap_or(0)
                                        as usize;
                                    let entry =
                                        accumulated_tool_calls.entry(idx).or_insert_with(|| {
                                            json!({
                                                "id": "",
                                                "type": "function",
                                                "function": { "name": "", "arguments": "" }
                                            })
                                        });
                                    if let Some(id) = tc
                                        .get("id")
                                        .and_then(Value::as_str)
                                        .filter(|s| !s.is_empty())
                                    {
                                        entry["id"] = json!(id);
                                    }
                                    if let Some(fn_delta) = tc.get("function") {
                                        if let Some(name_part) =
                                            fn_delta.get("name").and_then(Value::as_str)
                                        {
                                            let prev = entry["function"]["name"]
                                                .as_str()
                                                .unwrap_or("")
                                                .to_string();
                                            entry["function"]["name"] =
                                                json!(format!("{prev}{name_part}"));
                                        }
                                        if let Some(args_part) =
                                            fn_delta.get("arguments").and_then(Value::as_str)
                                        {
                                            let prev = entry["function"]["arguments"]
                                                .as_str()
                                                .unwrap_or("")
                                                .to_string();
                                            entry["function"]["arguments"] =
                                                json!(format!("{prev}{args_part}"));
                                        }
                                    }
                                }
                            }
                        }

                        if finish_reason == Some("error") {
                            let msg = "Provider disconnected mid-stream".to_string();
                            mid_stream_error = Some(msg.clone());
                            if !got_any_content {
                                transport_err = Some(TransportError::Connection(msg));
                                break;
                            }
                            stream_done = true;
                            continue;
                        }
                    }

                    if let Some(err) = transport_err {
                        if got_any_content {
                            break;
                        }
                        if attempt == max_retries - 1 {
                            return Err(err);
                        }
                        let backoff_ms = (1000_u64 << attempt) + ((attempt as u64 * 173) % 500);
                        sleep_cancellable(Duration::from_millis(backoff_ms), cancel)?;
                        continue;
                    }
                    break;
                }
                Err(ureq::Error::Status(code, resp)) => {
                    if matches!(code, 429 | 503) && !got_any_content && attempt < max_retries - 1 {
                        let delay_secs = resp
                            .header("Retry-After")
                            .and_then(|s| s.parse::<f64>().ok())
                            .unwrap_or((2 * (attempt + 1)) as f64)
                            .clamp(0.5, 60.0);
                        sleep_cancellable(Duration::from_secs_f64(delay_secs), cancel)?;
                        continue;
                    }
                    let body = resp.into_string().unwrap_or_default();
                    return Err(TransportError::HttpStatus { status: code, body });
                }
                Err(ureq::Error::Transport(t)) => {
                    if got_any_content {
                        break;
                    }
                    if attempt == max_retries - 1 {
                        return Err(TransportError::Connection(t.to_string()));
                    }
                    let backoff_ms = (1000_u64 << attempt) + ((attempt as u64 * 173) % 500);
                    sleep_cancellable(Duration::from_millis(backoff_ms), cancel)?;
                    continue;
                }
            }
        }

        let tool_calls = if accumulated_tool_calls.is_empty() {
            None
        } else {
            Some(accumulated_tool_calls.into_values().collect())
        };
        on_event(StreamEvent::Done {
            tool_calls,
            error: mid_stream_error,
        });
        Ok(())
    }
}
