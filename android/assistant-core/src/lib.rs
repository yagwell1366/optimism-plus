//! Production-grade local Rust core for Optimism +.
//!
//! Owns all on-device SQLite persistence (`memories.db`, `sessions.db`, `goals.db`,
//! `skills.db`, `scheduler.db`), offline Potion-4M + remote OpenAI/OpenRouter embeddings,
//! hybrid lexical + semantic search, living user profile synthesis, memory maintenance,
//! model catalog caching, and streaming tool-calling agent orchestration.

pub mod agent;
pub mod config;
pub mod error;
pub mod jni_bridge;
pub mod llm;
pub mod memory;
pub mod router;
pub mod runtime;
pub mod storage;
pub mod text;

#[cfg(test)]
mod tests {
    mod goals;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use std::sync::Arc;
    use std::time::Duration;

    use parking_lot::Mutex;
    use serde_json::{json, Value};
    use tempfile::TempDir;

    use crate::agent::context::{build_system_prompt, resolve_profile_text};
    use crate::agent::prompts::{DEFAULT_IDENTITY, HEARTBEAT_SYSTEM_PROMPT};
    use crate::agent::tool_exec::{execute_local_tool, ToolContext};
    use crate::agent::tools::resolve_tools;
    use crate::config::{LlmConfig, ProviderId};
    use crate::error::{CoreError, Result};
    use crate::llm::{LlmTransport, StreamEvent, TransportError};
    use crate::memory::scoring::{cosine, pack_normalized};
    use crate::memory::Embedder;
    use crate::runtime::AssistantRuntime;

    type StreamHandler = Box<
        dyn Fn(
                &LlmConfig,
                &Value,
                &mut dyn FnMut(StreamEvent),
            ) -> std::result::Result<(), TransportError>
            + Send
            + Sync,
    >;
    type ChatHandler =
        Box<dyn Fn(&LlmConfig, &Value) -> std::result::Result<Value, TransportError> + Send + Sync>;
    type EmbedHandler = Box<dyn Fn(&str, &Value) -> Result<Value> + Send + Sync>;
    type GetHandler = Box<dyn Fn(&str) -> Result<Value> + Send + Sync>;

    struct MockTransport {
        on_get: Mutex<Option<GetHandler>>,
        on_embed: Mutex<Option<EmbedHandler>>,
        on_chat: Mutex<Option<ChatHandler>>,
        on_stream: Mutex<Option<StreamHandler>>,
    }

    impl MockTransport {
        fn new() -> Arc<Self> {
            Arc::new(Self {
                on_get: Mutex::new(None),
                on_embed: Mutex::new(None),
                on_chat: Mutex::new(None),
                on_stream: Mutex::new(None),
            })
        }
    }

    impl LlmTransport for MockTransport {
        fn get_json(&self, url: &str, _api_key: &str, _provider: ProviderId) -> Result<Value> {
            let guard = self.on_get.lock();
            match guard.as_ref() {
                Some(f) => f(url),
                None => Err(CoreError::Upstream("No GET mock configured".into())),
            }
        }

        fn post_embeddings(
            &self,
            url: &str,
            _api_key: &str,
            _provider: ProviderId,
            payload: &Value,
        ) -> Result<Value> {
            let guard = self.on_embed.lock();
            match guard.as_ref() {
                Some(f) => f(url, payload),
                None => Err(CoreError::Upstream("No embed mock configured".into())),
            }
        }

        fn post_chat_completion(
            &self,
            config: &LlmConfig,
            payload: &Value,
            _cancel: Option<&AtomicBool>,
        ) -> std::result::Result<Value, TransportError> {
            let guard = self.on_chat.lock();
            match guard.as_ref() {
                Some(f) => f(config, payload),
                None => Err(TransportError::Connection("No chat mock configured".into())),
            }
        }

        fn stream_chat_completion(
            &self,
            config: &LlmConfig,
            payload: &Value,
            _cancel: Option<&AtomicBool>,
            on_event: &mut dyn FnMut(StreamEvent),
        ) -> std::result::Result<(), TransportError> {
            let guard = self.on_stream.lock();
            match guard.as_ref() {
                Some(f) => f(config, payload, on_event),
                None => Err(TransportError::Connection(
                    "No stream mock configured".into(),
                )),
            }
        }
    }

    fn potion_assets_dir() -> PathBuf {
        if let Ok(env_dir) = std::env::var("POTION_TEST_DIR") {
            let p = PathBuf::from(env_dir);
            if p.join("weights.bin").is_file() {
                return p;
            }
        }
        let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let assets_dir = manifest.join("../app/memory/assets/potion");
        if assets_dir.join("weights.bin").is_file() {
            return assets_dir;
        }
        manifest.join("../app/memory/python/potion")
    }

    fn new_runtime(transport: Arc<MockTransport>) -> (TempDir, Arc<AssistantRuntime>) {
        let dir = TempDir::new().unwrap();
        let rt = AssistantRuntime::start_with_transport(
            dir.path(),
            potion_assets_dir(),
            Some(&json!({ "mode": "off" })),
            false,
            transport,
        )
        .unwrap();
        (dir, rt)
    }

    fn collect_stream(rt: &Arc<AssistantRuntime>, path: &str, body: &Value) -> Vec<String> {
        let handle = rt.start_stream(path, &body.to_string()).unwrap();
        let mut out = Vec::new();
        while let Some(ev) = rt.next_stream_event(handle) {
            out.push(ev);
        }
        rt.close_stream(handle);
        out
    }

    #[test]
    fn keyword_tools_access_tracking_and_stable_ids() {
        let (_dir, rt) = new_runtime(MockTransport::new());
        for mode in ["default", "chat"] {
            let tools = resolve_tools(mode, false);
            let names: Vec<&str> = tools
                .iter()
                .map(|t| t["function"]["name"].as_str().unwrap())
                .collect();
            assert!(!names.contains(&"recall"));
        }

        let record = rt
            .memory
            .add_fact(
                "Café on Saturday",
                "schedule_routines",
                &["brunch".into()],
                "explicit",
                None,
            )
            .unwrap();
        let uid = record["id"].as_str().unwrap().to_string();

        assert!(rt
            .memory
            .context_search("brunch", 10)
            .to_string()
            .contains(&uid));
        assert!(rt
            .memory
            .context_search("cafe", 10)
            .to_string()
            .contains(&uid));
        assert!(!rt
            .memory
            .context_search("a unrelated", 10)
            .to_string()
            .contains(&uid));

        let fetched = rt.memory.get(&uid).unwrap().unwrap();
        assert!(fetched["metadata"]["access_count"].as_i64().unwrap() >= 2);

        rt.memory.update_content(&uid, "Lunch on Sunday").unwrap();
        assert!(!rt
            .memory
            .context_search("Saturday", 10)
            .to_string()
            .contains(&uid));
        assert!(rt
            .memory
            .context_search("Sunday", 10)
            .to_string()
            .contains(&uid));

        rt.memory.delete_fact(&uid).unwrap();
        assert!(!rt
            .memory
            .context_search("Sunday", 10)
            .to_string()
            .contains(&uid));
        assert_eq!(0, rt.memory.changes_count().unwrap());
    }

    #[test]
    fn potion_semantic_backfill_and_fallback() {
        let pdir = potion_assets_dir();
        if !pdir.join("weights.bin").is_file() {
            return;
        }
        let (_dir, rt) = new_runtime(MockTransport::new());
        rt.memory
            .add_fact("automobile", "projects", &[], "explicit", None)
            .unwrap();
        assert!(!rt
            .memory
            .context_search("car", 10)
            .to_string()
            .contains("automobile"));

        let st = rt.configure(&json!({ "mode": "local" }), None).unwrap();
        assert!(st["semantic"].as_bool().unwrap());
        for _ in 0..200 {
            if !rt.memory.is_indexing() {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }

        let tools = resolve_tools("default", rt.memory.has_embedder());
        let names: Vec<&str> = tools
            .iter()
            .map(|t| t["function"]["name"].as_str().unwrap())
            .collect();
        assert!(names.contains(&"recall"));
        assert!(rt
            .memory
            .context_search("car", 10)
            .to_string()
            .contains("automobile"));
        let recalled = rt.memory.search("car", None, &[], 5).unwrap();
        assert_eq!(1, recalled.len());

        // Broken local embedder falls back to lexical search and clears itself.
        struct BrokenLocal;
        impl Embedder for BrokenLocal {
            fn embedder_id(&self) -> &str {
                "local:broken"
            }
            fn is_remote(&self) -> bool {
                false
            }
            fn encode_batch(&self, _: &[String]) -> Result<Vec<Option<Vec<u8>>>> {
                Err(CoreError::Internal("boom".into()))
            }
        }
        rt.memory
            .set_custom_embedder(Arc::new(BrokenLocal), "local");
        assert!(rt
            .memory
            .context_search("automobile", 10)
            .to_string()
            .contains("automobile"));
        assert!(!rt.memory.has_embedder());
    }

    #[test]
    fn selectable_remote_embedder_switching_and_dedup() {
        let transport = MockTransport::new();
        let (_dir, rt) = new_runtime(Arc::clone(&transport));

        // Remote plain HTTP rejected.
        assert!(rt
            .configure(
                &json!({
                    "mode": "openai",
                    "base_url": "http://example.com/v1",
                    "api_key": "k",
                    "model": "text-embedding-3-small",
                }),
                None
            )
            .is_err());

        *transport.on_embed.lock() = Some(Box::new(|_url, payload| {
            let model = payload["model"].as_str().unwrap_or("");
            let inputs = payload["input"].as_array().unwrap();
            let mut data = Vec::new();
            for (idx, item) in inputs.iter().enumerate() {
                let low = item.as_str().unwrap_or("").to_lowercase();
                let vec = if model == "embed-v1" {
                    if low.contains("bike") || low.contains("bicycle") {
                        json!([1.0, 0.0, 0.0])
                    } else {
                        json!([0.0, 1.0, 0.0])
                    }
                } else if low.contains("bike") || low.contains("cycle") {
                    json!([0.0, 0.0, 1.0, 0.0])
                } else {
                    json!([1.0, 0.0, 0.0, 0.0])
                };
                data.push(json!({ "index": idx, "embedding": vec }));
            }
            Ok(json!({ "data": data }))
        }));

        // Loopback HTTP allowed without API key.
        let status = rt
            .configure(
                &json!({
                    "mode": "openai",
                    "base_url": "http://127.0.0.1:11434/v1",
                    "api_key": "",
                    "model": "embed-v1",
                }),
                None,
            )
            .unwrap();
        assert!(status["semantic"].as_bool().unwrap());
        assert_eq!("openai", status["mode"].as_str().unwrap());

        let first = rt
            .memory
            .add_fact("Riding my bike daily", "projects", &[], "explicit", None)
            .unwrap();
        assert_eq!("ADD", first["event"].as_str().unwrap());

        // Same-section semantic dedup updates existing memory ID.
        let second = rt
            .memory
            .add_fact(
                "Riding my bicycle every day",
                "projects",
                &[],
                "explicit",
                None,
            )
            .unwrap();
        assert_eq!("UPDATE", second["event"].as_str().unwrap());
        assert_eq!(first["id"], second["id"]);

        // Switch to 4-d OpenRouter embedder -> backfills cleanly without dimension mismatch.
        rt.configure(
            &json!({
                "mode": "openrouter",
                "base_url": "https://openrouter.ai/api/v1",
                "api_key": "or-key",
                "model": "vendor/embed-v2",
            }),
            None,
        )
        .unwrap();
        for _ in 0..200 {
            if !rt.memory.is_indexing() {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        let st = rt.status().unwrap();
        assert_eq!(1, st["indexed"].as_i64().unwrap());
        assert!(rt
            .memory
            .context_search("cycle", 10)
            .to_string()
            .contains("bicycle"));

        // Transient remote error falls back to lexical without clearing embedder.
        *transport.on_embed.lock() =
            Some(Box::new(|_, _| Err(CoreError::Upstream("offline".into()))));
        assert!(rt
            .memory
            .context_search("bicycle", 10)
            .to_string()
            .contains("bicycle"));
        assert!(rt.memory.has_embedder());
    }

    #[test]
    fn living_profile_and_structured_fallback() {
        let transport = MockTransport::new();
        let (_dir, rt) = new_runtime(Arc::clone(&transport));
        rt.memory
            .add_fact("Software engineer in Dhaka", "who", &[], "explicit", None)
            .unwrap();
        assert!(
            resolve_profile_text(&rt.memory, &rt.sessions).contains("Software engineer in Dhaka")
        );

        rt.configure(&json!({ "mode": "off" }), Some(true)).unwrap();
        *transport.on_chat.lock() = Some(Box::new(|_, _| {
            Ok(json!({
                "choices": [{ "message": { "content": "User is a software engineer in Dhaka." } }]
            }))
        }));
        let res = rt
            .regenerate_profile("openrouter", "", "openai/gpt-4o-mini", "key")
            .unwrap();
        assert_eq!(
            "User is a software engineer in Dhaka.",
            res["profile"].as_str().unwrap()
        );
        assert_eq!(
            "User is a software engineer in Dhaka.",
            resolve_profile_text(&rt.memory, &rt.sessions)
        );
        assert!(rt.status().unwrap()["has_profile"].as_bool().unwrap());

        rt.configure(&json!({ "mode": "off" }), Some(false))
            .unwrap();
        assert!(resolve_profile_text(&rt.memory, &rt.sessions)
            .contains("[who] Software engineer in Dhaka"));
    }

    #[test]
    fn simultaneous_writes_and_restart_persistence() {
        let transport = MockTransport::new();
        let (dir, rt) = new_runtime(Arc::clone(&transport));
        let mut handles = Vec::new();
        for _ in 0..16 {
            let mem = Arc::clone(&rt.memory);
            handles.push(std::thread::spawn(move || {
                mem.add_fact("  Travel  Plans ", "projects", &[], "explicit", None)
                    .unwrap()["id"]
                    .as_str()
                    .unwrap()
                    .to_string()
            }));
        }
        let ids: std::collections::HashSet<String> =
            handles.into_iter().map(|h| h.join().unwrap()).collect();
        assert_eq!(1, ids.len());
        let sole_id = ids.into_iter().next().unwrap();

        let rt2 = AssistantRuntime::start_with_transport(
            dir.path(),
            potion_assets_dir(),
            Some(&json!({ "mode": "off" })),
            false,
            MockTransport::new(),
        )
        .unwrap();
        assert_eq!(
            "Travel  Plans",
            rt2.memory.get(&sole_id).unwrap().unwrap()["memory"]
                .as_str()
                .unwrap()
        );
    }

    #[test]
    fn durable_schedule_and_atomic_claim() {
        let (_dir, rt) = new_runtime(MockTransport::new());
        let goal_id = rt
            .request(
                "POST",
                "/goals",
                &json!({ "title": "Practice" }).to_string(),
            )
            .unwrap()["id"]
            .as_str()
            .unwrap()
            .to_string();
        rt.request(
            "POST",
            &format!("/goals/{goal_id}/tasks"),
            &json!({ "title": "Stretch", "check_after_seconds":0 }).to_string(),
        )
        .unwrap();

        assert_eq!(goal_id, rt.plan(false).unwrap()["goal"].as_str().unwrap());
        rt.scheduler.record_next_wake(900).unwrap();
        assert!(!rt.plan(false).unwrap()["ready"].as_bool().unwrap());
        rt.scheduler.clear_next_wake().unwrap();
        rt.scheduler.pause_goal(&goal_id).unwrap();
        assert!(!rt.plan(false).unwrap()["ready"].as_bool().unwrap());
        rt.scheduler.resume_goal(&goal_id).unwrap();
        assert!(rt.plan(true).unwrap()["ready"].as_bool().unwrap());
        assert!(!rt.plan(false).unwrap()["ready"].as_bool().unwrap());
    }

    #[test]
    fn agent_tool_execution_and_automatic_context() {
        let transport = MockTransport::new();
        let (_dir, rt) = new_runtime(Arc::clone(&transport));

        let seen: Arc<Mutex<Vec<(String, String)>>> = Arc::new(Mutex::new(Vec::new()));
        let seen_clone = Arc::clone(&seen);
        *transport.on_stream.lock() = Some(Box::new(move |cfg, payload, on_event| {
            let mut s = seen_clone.lock();
            s.push((payload["messages"].to_string(), cfg.chat_endpoint()));
            if s.len() == 1 {
                on_event(StreamEvent::Done {
                    tool_calls: Some(vec![json!({
                        "id": "a",
                        "type": "function",
                        "function": {
                            "name": "remember",
                            "arguments": json!({ "content": "violet bicycle", "section": "episodes" }).to_string(),
                        }
                    })]),
                    error: None,
                });
            } else {
                on_event(StreamEvent::Content("saved".into()));
                on_event(StreamEvent::Done {
                    tool_calls: None,
                    error: None,
                });
            }
            Ok(())
        }));

        for msg in ["save this", "what color bicycle?"] {
            let lines = collect_stream(
                &rt,
                "/v2/chat/stream",
                &json!({
                    "user_message": msg,
                    "provider": "openai",
                    "device_base": "https://example.org/v1",
                }),
            );
            assert_eq!("CHUNK:saved", lines[0]);
        }
        let s = seen.lock();
        assert!(s.last().unwrap().0.contains("violet bicycle"));
        assert_eq!(
            "https://example.org/v1/chat/completions",
            s.last().unwrap().1
        );
    }

    #[test]
    fn maintenance_preserves_failed_and_concurrently_edited_entries() {
        let transport = MockTransport::new();
        let (_dir, rt) = new_runtime(Arc::clone(&transport));
        let mid = rt
            .memory
            .add_fact(
                "old bicycle ride",
                "episodes",
                &[],
                "explicit",
                Some("2022-03-13T00:00:00+00:00"),
            )
            .unwrap()["id"]
            .as_str()
            .unwrap()
            .to_string();

        // Failed summarization keeps original entry.
        *transport.on_chat.lock() = Some(Box::new(|_, _| {
            Err(TransportError::Connection("down".into()))
        }));
        rt.maintain("openai", "", "test", "unused").unwrap();
        assert!(rt.memory.get(&mid).unwrap().is_some());

        // Concurrent edit during summarization preserves the edited entry via CAS.
        let mem_ref = Arc::clone(&rt.memory);
        let mid_clone = mid.clone();
        *transport.on_chat.lock() = Some(Box::new(move |_, _| {
            mem_ref.update_content(&mid_clone, "updated ride").unwrap();
            Ok(json!({ "choices": [{ "message": { "content": "summary" } }] }))
        }));
        rt.maintain("openai", "", "test", "unused").unwrap();
        assert_eq!(
            "updated ride",
            rt.memory.get(&mid).unwrap().unwrap()["memory"]
                .as_str()
                .unwrap()
        );
    }

    #[test]
    fn notes_sessions_skills_and_stale_proposal_rebase() {
        let (_dir, rt) = new_runtime(MockTransport::new());

        let nid = rt
            .request(
                "POST",
                "/notes",
                &json!({ "content": "draft", "expires_in": "1 hour" }).to_string(),
            )
            .unwrap()["note_id"]
            .as_str()
            .unwrap()
            .to_string();
        rt.request(
            "PUT",
            &format!("/notes/{nid}"),
            &json!({ "content": "complete" }).to_string(),
        )
        .unwrap();
        assert!(rt
            .request("GET", "/notes", "")
            .unwrap()
            .to_string()
            .contains("complete"));
        rt.request("DELETE", &format!("/notes/{nid}"), "").unwrap();
        assert!(!rt
            .request("GET", "/notes", "")
            .unwrap()
            .to_string()
            .contains("complete"));

        let sid = rt.request("POST", "/sessions", "{}").unwrap()["id"]
            .as_str()
            .unwrap()
            .to_string();
        rt.request(
            "POST",
            &format!("/sessions/{sid}/messages"),
            &json!({ "messages": [{ "role": "user", "content": "hello" }] }).to_string(),
        )
        .unwrap();
        assert_eq!(
            "hello",
            rt.request("GET", &format!("/sessions/{sid}"), "").unwrap()["messages"][0]["content"]
                .as_str()
                .unwrap()
        );
        rt.request("DELETE", &format!("/sessions/{sid}"), "")
            .unwrap();

        let skill = rt
            .request(
                "POST",
                "/skills",
                &json!({
                    "title": "Architecture",
                    "description": "System design",
                    "instructions": "Keep designs lean.",
                    "enabled": true,
                })
                .to_string(),
            )
            .unwrap();
        let skill_id = skill["id"].as_str().unwrap();
        let proposal = rt
            .skills
            .create_proposal(
                "edit",
                "Architecture",
                "System design",
                "Avoid bloat.",
                "Too broad",
                Some(skill_id),
                skill["updated_at"].as_i64(),
            )
            .unwrap();
        let prop_id = proposal["id"].as_str().unwrap();

        let updated = rt
            .request(
                "PUT",
                &format!("/skills/{skill_id}"),
                &json!({ "instructions": "Manual replacement." }).to_string(),
            )
            .unwrap();
        let err = rt
            .request("POST", &format!("/skill-proposals/{prop_id}/approve"), "{}")
            .unwrap_err();
        assert_eq!(409, err.status_code());

        rt.request(
            "PUT",
            &format!("/skill-proposals/{prop_id}"),
            &json!({
                "proposed_instructions": "Rebased instructions.",
                "base_updated_at": updated["updated_at"],
            })
            .to_string(),
        )
        .unwrap();
        let approved = rt
            .request("POST", &format!("/skill-proposals/{prop_id}/approve"), "{}")
            .unwrap();
        assert_eq!(
            "Rebased instructions.",
            approved["skill"]["instructions"].as_str().unwrap()
        );
    }

    #[test]
    fn goal_ownership_and_skill_loading_in_agent_loop() {
        let transport = MockTransport::new();
        let (_dir, rt) = new_runtime(Arc::clone(&transport));

        let goal = rt
            .request(
                "POST",
                "/goals",
                &json!({ "title": "Learn Rust" }).to_string(),
            )
            .unwrap();
        let task = rt
            .request(
                "POST",
                &format!("/goals/{}/tasks", goal["id"].as_str().unwrap()),
                &json!({ "title": "Review ownership" }).to_string(),
            )
            .unwrap();
        let tid = task["id"].as_str().unwrap();
        let err = rt
            .request(
                "PUT",
                &format!("/goals/other-goal/tasks/{tid}"),
                &json!({ "status": "confirmed" }).to_string(),
            )
            .unwrap_err();
        assert_eq!(404, err.status_code());

        let cfg = LlmConfig::resolve("openai", "", "gpt-4o-mini", "").unwrap();
        let tool_ctx = ToolContext {
            memory: &rt.memory,
            sessions: &rt.sessions,
            goals: &rt.goals,
            skills: &rt.skills,
            scheduler: &rt.scheduler,
            transport: &rt.transport,
            llm_config: &cfg,
            cancel: None,
        };
        let mut loaded = std::collections::HashMap::new();
        let res: Value = serde_json::from_str(&execute_local_tool(
            &tool_ctx,
            "update_task_status",
            &json!({ "task_id": tid, "status": "confirmed" }),
            &mut loaded,
        ))
        .unwrap();
        assert!(res["success"].as_bool().unwrap());
        assert_eq!(
            "confirmed",
            rt.goals.get_task(tid).unwrap().unwrap()["status"]
                .as_str()
                .unwrap()
        );

        let skill = rt
            .request(
                "POST",
                "/skills",
                &json!({
                    "title": "Architecture",
                    "description": "Use for system design.",
                    "instructions": "Explain the request flow clearly.",
                    "enabled": true,
                })
                .to_string(),
            )
            .unwrap();
        let skill_id = skill["id"].as_str().unwrap().to_string();
        let call_num = Arc::new(AtomicUsize::new(0));
        let saw_instructions = Arc::new(AtomicBool::new(false));
        let cn = Arc::clone(&call_num);
        let si = Arc::clone(&saw_instructions);
        *transport.on_stream.lock() = Some(Box::new(move |_, payload, on_event| {
            let n = cn.fetch_add(1, Ordering::SeqCst);
            if n == 0 {
                on_event(StreamEvent::Done {
                    tool_calls: Some(vec![json!({
                        "id": "read-1",
                        "type": "function",
                        "function": {
                            "name": "read_skill",
                            "arguments": json!({ "skill_id": skill_id }).to_string(),
                        }
                    })]),
                    error: None,
                });
            } else {
                if payload["messages"]
                    .to_string()
                    .contains("Explain the request flow clearly.")
                {
                    si.store(true, Ordering::SeqCst);
                }
                on_event(StreamEvent::Content("Done using the skill.".into()));
                on_event(StreamEvent::Done {
                    tool_calls: None,
                    error: None,
                });
            }
            Ok(())
        }));

        let reply = rt
            .request(
                "POST",
                "/v2/chat",
                &json!({
                    "provider": "openrouter",
                    "api_key": "key",
                    "user_message": "Design a system",
                    "conversation_history": "[]",
                })
                .to_string(),
            )
            .unwrap();
        assert_eq!("Done using the skill.", reply["text"].as_str().unwrap());
        assert!(saw_instructions.load(Ordering::SeqCst));
    }

    #[test]
    fn identity_parity_catalog_filtering_and_heartbeat() {
        let transport = MockTransport::new();
        let (_dir, rt) = new_runtime(Arc::clone(&transport));

        // Verify Rust DEFAULT_IDENTITY matches Android IdentityStore.kt verbatim when on host.
        let id_file = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../app/src/main/java/com/ayaf/personalassistant/persona/IdentityStore.kt");
        if id_file.is_file() {
            let kotlin_src = std::fs::read_to_string(id_file).unwrap();
            let kotlin_block = kotlin_src
                .split("val defaultIdentity = \"\"\"")
                .nth(1)
                .unwrap()
                .split("\"\"\"")
                .next()
                .unwrap();
            let dedented: Vec<&str> = kotlin_block.lines().map(str::trim_start).collect();
            assert_eq!(dedented.join("\n").trim(), DEFAULT_IDENTITY);
        }

        for mode in ["default", "chat"] {
            for custom in ["", "   ", "  One step at a time.  "] {
                let (prompt, _) = build_system_prompt(
                    &rt.memory,
                    &rt.sessions,
                    &rt.skills,
                    custom,
                    "",
                    "",
                    "",
                    mode,
                );
                let expected = if custom.trim().is_empty() {
                    DEFAULT_IDENTITY
                } else {
                    custom.trim()
                };
                assert!(prompt.starts_with(expected));
                if !custom.trim().is_empty() {
                    assert!(!prompt.contains(DEFAULT_IDENTITY));
                }
            }
        }

        // Model catalog filtering & audio sorting + attachment modality checks.
        let catalog = json!({
            "data": [
                { "id": "chat", "architecture": { "input_modalities": ["text"], "output_modalities": ["text"] } },
                { "id": "vision", "architecture": { "input_modalities": ["text", "image"], "output_modalities": ["text"] } },
                { "id": "artist", "architecture": { "input_modalities": ["text"], "output_modalities": ["image", "text"] } },
                { "id": "embed-1", "architecture": { "input_modalities": ["text"], "output_modalities": ["embeddings"] } },
                { "id": "whisper-1", "architecture": { "input_modalities": ["audio"], "output_modalities": ["text"] } },
                { "id": "vendor/llama-guard-4", "architecture": { "input_modalities": ["text"], "output_modalities": ["text"] } },
                { "id": "openrouter/free", "architecture": { "input_modalities": ["text"], "output_modalities": ["text"] } },
            ]
        });
        *transport.on_get.lock() = Some(Box::new(move |_| Ok(catalog.clone())));

        let chat_models = rt
            .request(
                "POST",
                "/v2/models",
                &json!({ "provider": "openrouter", "api_key": "k1", "kind": "chat" }).to_string(),
            )
            .unwrap();
        let ids: Vec<&str> = chat_models["models"]
            .as_array()
            .unwrap()
            .iter()
            .map(|m| m["id"].as_str().unwrap())
            .collect();
        assert_eq!(vec!["chat", "vision"], ids);

        let audio_models = rt
            .request(
                "POST",
                "/v2/models",
                &json!({ "provider": "openai", "api_key": "k2", "kind": "audio" }).to_string(),
            )
            .unwrap();
        assert_eq!(
            "whisper-1",
            audio_models["models"][0]["id"].as_str().unwrap()
        );

        for bad in [
            json!({ "provider": "openrouter", "model": "chat", "image_data": "data:image/png;base64,YQ==" }),
            json!({ "provider": "openrouter", "model": "chat", "md_content": "a\u{0000}b" }),
            json!({ "provider": "openrouter", "model": "missing", "md_content": "hello" }),
        ] {
            assert!(rt.request("POST", "/v2/chat", &bad.to_string()).is_err());
        }

        // A local attachment must pass the same model check before any file is opened.
        let blocked = json!({
            "provider": "openrouter", "model": "chat", "api_key": "k1",
            "image_ids": [uuid::Uuid::new_v4(), uuid::Uuid::new_v4()],
        });
        let err = rt
            .request("POST", "/v2/chat", &blocked.to_string())
            .unwrap_err();
        assert!(matches!(err, CoreError::Validation(msg) if msg.contains("model that supports")));

        // Heartbeat injects schedule_routines + perception + custom identity.
        rt.memory
            .add_fact(
                "Read every evening",
                "schedule_routines",
                &[],
                "explicit",
                None,
            )
            .unwrap();
        let hb_seen = Arc::new(Mutex::new(Vec::<Value>::new()));
        let hb_clone = Arc::clone(&hb_seen);
        *transport.on_chat.lock() = Some(Box::new(move |_, payload| {
            *hb_clone.lock() = payload["messages"].as_array().cloned().unwrap_or_default();
            Ok(json!({ "choices": [{ "message": { "content": "SILENT" } }] }))
        }));
        let out = collect_stream(
            &rt,
            "/v2/heartbeat/stream",
            &json!({
                "provider": "openai",
                "custom_system_prompt": "Give me space.",
                "perception": "Time of day: evening",
            }),
        );
        assert!(out.last().unwrap().contains("\"should_tick\":false"));
        let captured = hb_seen.lock().clone();
        let sys_content = captured[0]["content"].as_str().unwrap();
        let dyn_content = captured[1]["content"].as_str().unwrap();
        assert!(sys_content.starts_with("Give me space."));
        assert!(sys_content.contains(HEARTBEAT_SYSTEM_PROMPT));
        assert!(dyn_content.contains("Read every evening"));
        assert!(dyn_content.contains("Time of day: evening"));

        // SIMD-friendly cosine unit check.
        let a = pack_normalized(&[3.0, 4.0, 0.0, 0.0, 0.0]).unwrap();
        let b = pack_normalized(&[6.0, 8.0, 0.0, 0.0, 0.0]).unwrap();
        assert!((cosine(&a, &b) - 1.0).abs() < 1e-5);
    }

    #[test]
    fn real_http_sse_streaming_over_loopback() {
        use std::io::{BufRead, BufReader, Read, Write};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut content_len = 0usize;
            loop {
                let mut line = String::new();
                if reader.read_line(&mut line).unwrap_or(0) == 0 {
                    break;
                }
                if line == "\r\n" || line == "\n" {
                    break;
                }
                if let Some((k, v)) = line.split_once(':') {
                    if k.eq_ignore_ascii_case("content-length") {
                        content_len = v.trim().parse().unwrap_or(0);
                    }
                }
            }
            if content_len > 0 {
                let mut body = vec![0u8; content_len];
                let _ = reader.read_exact(&mut body);
            }
            let sse = "data: {\"choices\":[{\"delta\":{\"reasoning\":\"thinking\"}}]}\n\n\
                       data: {\"choices\":[{\"delta\":{\"reasoning_details\":[],\"content\":\"Hello \"}}]}\n\n\
                       data: {\"choices\":[{\"delta\":{\"content\":\"world [NEXT_WAKE:600]\"}}]}\n\n\
                       data: [DONE]\n\n";
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                sse.len(),
                sse
            );
            stream.write_all(resp.as_bytes()).unwrap();
            stream.flush().unwrap();
        });

        let dir = TempDir::new().unwrap();
        let rt = AssistantRuntime::start(
            dir.path(),
            potion_assets_dir(),
            Some(&json!({ "mode": "off" })),
            false,
        )
        .unwrap();
        let lines = collect_stream(
            &rt,
            "/v2/chat/stream",
            &json!({
                "provider": "openai",
                "device_base": format!("http://127.0.0.1:{port}/v1"),
                "user_message": "ping",
            }),
        );
        server.join().unwrap();
        assert!(lines.iter().any(|l| l == "CHUNK:"));
        assert!(lines.iter().any(|l| l == "CHUNK:Hello "));
        let result: Value =
            serde_json::from_str(lines.last().unwrap().strip_prefix("RESULT:").unwrap()).unwrap();
        assert_eq!("Hello world", result["text"].as_str().unwrap());
        assert_eq!(600, result["next_wake_seconds"].as_i64().unwrap());
    }

    #[test]
    fn reasoning_catalog_clamping_and_payload_accuracy() {
        use crate::llm::client::strip_think_chunk;

        let transport = MockTransport::new();
        let (_dir, rt) = new_runtime(Arc::clone(&transport));

        let catalog = json!({
            "data": [
                {
                    "id": "openai/gpt-4o-mini",
                    "name": "GPT-4o Mini",
                    "architecture": { "input_modalities": ["text", "image"], "output_modalities": ["text"] },
                    "supported_parameters": ["temperature", "tools"],
                    "reasoning": null
                },
                {
                    "id": "openai/gpt-5.2",
                    "name": "GPT-5.2",
                    "architecture": { "input_modalities": ["text", "image"], "output_modalities": ["text"] },
                    "supported_parameters": ["reasoning", "reasoning_effort", "tools"],
                    "reasoning": {
                        "mandatory": false,
                        "supported_efforts": ["xhigh", "high", "medium", "low", "none"],
                        "default_effort": "medium"
                    }
                },
                {
                    "id": "openai/gpt-5",
                    "name": "GPT-5",
                    "architecture": { "input_modalities": ["text"], "output_modalities": ["text"] },
                    "supported_parameters": ["reasoning", "reasoning_effort", "tools"],
                    "reasoning": {
                        "mandatory": true,
                        "supported_efforts": ["high", "medium", "low", "minimal"],
                        "default_effort": "medium"
                    }
                },
                {
                    "id": "anthropic/claude-sonnet-4.5",
                    "name": "Claude Sonnet 4.5",
                    "architecture": { "input_modalities": ["text", "image"], "output_modalities": ["text"] },
                    "supported_parameters": ["reasoning", "tools"],
                    "reasoning": {
                        "mandatory": false,
                        "default_enabled": false
                    }
                },
                {
                    "id": "deepseek/deepseek-r1-0528",
                    "name": "DeepSeek R1",
                    "architecture": { "input_modalities": ["text"], "output_modalities": ["text"] },
                    "supported_parameters": ["reasoning", "tools"],
                    "reasoning": {
                        "mandatory": true
                    }
                }
            ]
        });
        *transport.on_get.lock() = Some(Box::new(move |_| Ok(catalog.clone())));

        let models = rt
            .request(
                "POST",
                "/v2/models",
                &json!({ "provider": "openrouter", "api_key": "k", "kind": "chat" }).to_string(),
            )
            .unwrap();
        let arr = models["models"].as_array().unwrap();
        let find = |id: &str| arr.iter().find(|m| m["id"].as_str() == Some(id)).unwrap();
        assert!(!find("openai/gpt-4o-mini")["reasoning"]["supported"]
            .as_bool()
            .unwrap());
        assert_eq!(
            json!(["none", "low", "medium", "high", "xhigh"]),
            find("openai/gpt-5.2")["reasoning"]["supported_efforts"]
        );
        assert!(find("openai/gpt-5")["reasoning"]["mandatory"]
            .as_bool()
            .unwrap());
        assert_eq!(
            json!(["minimal", "low", "medium", "high"]),
            find("openai/gpt-5")["reasoning"]["supported_efforts"]
        );
        assert_eq!(
            json!([]),
            find("anthropic/claude-sonnet-4.5")["reasoning"]["supported_efforts"]
        );

        let seen_payloads = Arc::new(Mutex::new(Vec::<Value>::new()));
        let seen_ref = Arc::clone(&seen_payloads);
        *transport.on_stream.lock() = Some(Box::new(move |_, payload, on_event| {
            seen_ref.lock().push(payload.clone());
            on_event(StreamEvent::Content("ok".into()));
            on_event(StreamEvent::Done {
                tool_calls: None,
                error: None,
            });
            Ok(())
        }));

        let send = |provider: &str, base: &str, model: &str, effort: &str| -> Value {
            let mut body = json!({
                "provider": provider,
                "api_key": "k",
                "model": model,
                "user_message": "hi",
                "reasoning_effort": effort,
            });
            if !base.is_empty() {
                body["device_base"] = json!(base);
            }
            collect_stream(&rt, "/v2/chat/stream", &body);
            seen_payloads.lock().pop().unwrap()
        };

        // Non-reasoning model never gets a reasoning parameter.
        let p = send("openrouter", "", "openai/gpt-4o-mini", "high");
        assert!(p.get("reasoning").is_none());

        // GPT-5.2 clamps unsupported "max" -> "xhigh", respects "default" by omitting.
        let p = send("openrouter", "", "openai/gpt-5.2", "max");
        assert_eq!(
            json!({ "effort": "xhigh", "exclude": true }),
            p["reasoning"]
        );
        let p = send("openrouter", "", "openai/gpt-5.2", "default");
        assert!(p.get("reasoning").is_none());

        // Mandatory GPT-5 clamps "none" -> "minimal" (never sends illegal "none").
        let p = send("openrouter", "", "openai/gpt-5", "none");
        assert_eq!(
            json!({ "effort": "minimal", "exclude": true }),
            p["reasoning"]
        );

        // Toggle-only model maps "none" -> enabled:false, "high"/"on" -> enabled:true.
        let p = send("openrouter", "", "anthropic/claude-sonnet-4.5", "none");
        assert_eq!(json!({ "enabled": false }), p["reasoning"]);
        let p = send("openrouter", "", "anthropic/claude-sonnet-4.5", "high");
        assert_eq!(json!({ "enabled": true, "exclude": true }), p["reasoning"]);
        let p = send("openrouter", "", "anthropic/claude-sonnet-4.5", "default");
        assert!(p.get("reasoning").is_none());

        // Mandatory fixed reasoning model sends only exclude:true even if user passed "none".
        let p = send("openrouter", "", "deepseek/deepseek-r1-0528", "none");
        assert_eq!(json!({ "exclude": true }), p["reasoning"]);

        // Official OpenAI models use top-level reasoning_effort with deterministic model rules.
        let p = send("openai", "", "gpt-4o-mini", "high");
        assert!(p.get("reasoning_effort").is_none());
        let p = send("openai", "", "o3", "high");
        assert_eq!("high", p["reasoning_effort"].as_str().unwrap());
        let p = send("openai", "", "o3", "none");
        assert_eq!("low", p["reasoning_effort"].as_str().unwrap());
        let p = send("openai", "", "gpt-5.2", "max");
        assert_eq!("xhigh", p["reasoning_effort"].as_str().unwrap());
        let p = send("openai", "", "gpt-5-chat-latest", "high");
        assert!(p.get("reasoning_effort").is_none());

        // Custom OpenAI-compatible server omits on "default" and forwards explicit effort.
        let p = send(
            "openai",
            "http://127.0.0.1:11434/v1",
            "custom-model",
            "default",
        );
        assert!(p.get("reasoning_effort").is_none());
        let p = send(
            "openai",
            "http://127.0.0.1:11434/v1",
            "custom-model",
            "medium",
        );
        assert_eq!("medium", p["reasoning_effort"].as_str().unwrap());

        // Multi-chunk <think>...</think> block stripping.
        let mut in_think = false;
        assert_eq!("", strip_think_chunk("<think>secret", &mut in_think));
        assert!(in_think);
        assert_eq!("", strip_think_chunk(" more thoughts", &mut in_think));
        assert!(in_think);
        assert_eq!(
            "Answer",
            strip_think_chunk(" done</think>Answer", &mut in_think)
        );
        assert!(!in_think);
        assert_eq!("!", strip_think_chunk("!", &mut in_think));
    }
}
