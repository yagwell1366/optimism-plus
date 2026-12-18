use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver};
use std::sync::Arc;

use parking_lot::Mutex;
use serde_json::{json, Value};

use crate::agent::{
    process_autonomous_tick_stream, process_heartbeat_stream, process_message_stream, AgentDeps,
    AutonomousTickRequest, ChatRequest, HeartbeatRequest,
};
use crate::config::LlmConfig;
use crate::error::{CoreError, Result};
use crate::llm::catalog::CatalogCache;
use crate::llm::client::HttpLlmTransport;
use crate::llm::LlmTransport;
use crate::memory::lifecycle::run_maintenance;
use crate::memory::profile::regenerate_profile;
use crate::memory::MemoryEngine;
use crate::router;
use crate::storage::goals::GoalsStore;
use crate::storage::scheduler::SchedulerStore;
use crate::storage::sessions::SessionsStore;
use crate::storage::skills::SkillsStore;

struct ActiveStream {
    rx: Mutex<Receiver<String>>,
    cancel: Arc<AtomicBool>,
}

/// Top-level owned runtime for the local Optimism + core.
/// Thread-safe, zero global mutable SQLite handles, cleanly embeddable via JNI or Rust tests.
pub struct AssistantRuntime {
    pub memory: Arc<MemoryEngine>,
    pub sessions: Arc<SessionsStore>,
    pub goals: Arc<GoalsStore>,
    pub skills: Arc<SkillsStore>,
    pub scheduler: Arc<SchedulerStore>,
    pub transport: Arc<dyn LlmTransport>,
    pub catalog: Arc<CatalogCache>,
    image_dir: PathBuf,
    next_stream_id: AtomicU64,
    streams: Mutex<HashMap<u64, Arc<ActiveStream>>>,
}

impl AssistantRuntime {
    pub fn start(
        data_dir: &Path,
        potion_dir: PathBuf,
        embedder_config: Option<&Value>,
        living_profile: bool,
    ) -> Result<Arc<Self>> {
        Self::start_with_transport(
            data_dir,
            potion_dir,
            embedder_config,
            living_profile,
            Arc::new(HttpLlmTransport::new()),
        )
    }

    pub fn start_with_transport(
        data_dir: &Path,
        potion_dir: PathBuf,
        embedder_config: Option<&Value>,
        living_profile: bool,
        transport: Arc<dyn LlmTransport>,
    ) -> Result<Arc<Self>> {
        std::fs::create_dir_all(data_dir)?;
        let sessions = Arc::new(SessionsStore::open(&data_dir.join("sessions.db"))?);
        let goals = Arc::new(GoalsStore::open(&data_dir.join("goals.db"))?);
        let skills = Arc::new(SkillsStore::open(&data_dir.join("skills.db"))?);
        let scheduler = Arc::new(SchedulerStore::open(&data_dir.join("scheduler.db"))?);
        let memory = MemoryEngine::open(
            &data_dir.join("memories.db"),
            potion_dir,
            Arc::clone(&transport),
            living_profile,
        )?;
        if let Some(cfg) = embedder_config {
            memory.configure(cfg)?;
        }
        Ok(Arc::new(Self {
            memory,
            sessions,
            goals,
            skills,
            scheduler,
            transport,
            catalog: Arc::new(CatalogCache::new()),
            image_dir: data_dir.join("outbox"),
            next_stream_id: AtomicU64::new(1),
            streams: Mutex::new(HashMap::new()),
        }))
    }

    pub fn agent_deps(&self) -> AgentDeps<'_> {
        AgentDeps {
            memory: &self.memory,
            sessions: &self.sessions,
            goals: &self.goals,
            skills: &self.skills,
            scheduler: &self.scheduler,
            transport: &self.transport,
            catalog: &self.catalog,
            image_dir: &self.image_dir,
        }
    }

    pub fn status(&self) -> Result<Value> {
        let profile = self.sessions.get_stored_profile()?;
        self.memory.status(&profile)
    }

    pub fn configure(
        &self,
        embedder_config: &Value,
        living_profile: Option<bool>,
    ) -> Result<Value> {
        if let Some(lp) = living_profile {
            self.memory.set_living_profile_enabled(lp);
        }
        self.memory.configure(embedder_config)?;
        self.status()
    }

    pub fn plan(&self, claim: bool) -> Result<Value> {
        self.scheduler.plan(&self.goals, claim)
    }

    pub fn maintain(
        &self,
        provider: &str,
        base: &str,
        model: &str,
        api_key: &str,
    ) -> Result<Value> {
        let cfg = LlmConfig::resolve(provider, base, model, api_key)?;
        Ok(run_maintenance(
            &self.memory,
            self.transport.as_ref(),
            Some(&cfg),
        ))
    }

    pub fn regenerate_profile(
        &self,
        provider: &str,
        base: &str,
        model: &str,
        api_key: &str,
    ) -> Result<Value> {
        let cfg = LlmConfig::resolve(provider, base, model, api_key)?;
        Ok(regenerate_profile(
            &self.memory,
            &self.sessions,
            self.transport.as_ref(),
            &cfg,
        ))
    }

    pub fn request(&self, method: &str, path: &str, body: &str) -> Result<Value> {
        router::dispatch(self, method, path, body)
    }

    /// Starts an asynchronous pull-based stream on a dedicated worker thread,
    /// returning an opaque handle for `next_stream_event`, `cancel_stream`, and `close_stream`.
    pub fn start_stream(self: &Arc<Self>, path: &str, body: &str) -> Result<u64> {
        if !matches!(
            path,
            "/v2/chat/stream" | "/v2/autonomous/stream" | "/v2/heartbeat/stream"
        ) {
            return Err(CoreError::Validation(format!(
                "Unknown stream path: {path}"
            )));
        }
        let handle = self.next_stream_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = mpsc::sync_channel::<String>(64);
        let cancel = Arc::new(AtomicBool::new(false));
        let stream = Arc::new(ActiveStream {
            rx: Mutex::new(rx),
            cancel: Arc::clone(&cancel),
        });
        self.streams.lock().insert(handle, stream);

        let rt = Arc::clone(self);
        let path_owned = path.to_string();
        let body_owned = body.to_string();

        std::thread::Builder::new()
            .name(format!("assistant-stream-{handle}"))
            .spawn(move || {
                let mut emit = |ev: String| {
                    if !cancel.load(Ordering::Acquire) {
                        let _ = tx.send(ev);
                    }
                };
                let deps = rt.agent_deps();
                let res: Result<()> = match path_owned.as_str() {
                    "/v2/chat/stream" => match serde_json::from_str::<ChatRequest>(&body_owned) {
                        Ok(req) => process_message_stream(&deps, req, Some(&cancel), &mut emit),
                        Err(e) => Err(CoreError::from(e)),
                    },
                    "/v2/autonomous/stream" => {
                        match serde_json::from_str::<AutonomousTickRequest>(&body_owned) {
                            Ok(req) => {
                                process_autonomous_tick_stream(&deps, req, Some(&cancel), &mut emit)
                            }
                            Err(e) => Err(CoreError::from(e)),
                        }
                    }
                    "/v2/heartbeat/stream" => {
                        match serde_json::from_str::<HeartbeatRequest>(&body_owned) {
                            Ok(req) => {
                                process_heartbeat_stream(&deps, req, Some(&cancel), &mut emit)
                            }
                            Err(e) => Err(CoreError::from(e)),
                        }
                    }
                    _ => Err(CoreError::Validation("Unknown stream path".into())),
                };
                if let Err(err) = res {
                    if !cancel.load(Ordering::Acquire) {
                        let msg = json!({
                            "type": "error",
                            "message": err.to_string(),
                        });
                        let _ = tx.send(format!("RESULT:{msg}"));
                    }
                }
            })
            .map_err(|e| CoreError::Io(format!("Failed to spawn stream worker: {e}")))?;

        Ok(handle)
    }

    pub fn next_stream_event(&self, handle: u64) -> Option<String> {
        let stream = self.streams.lock().get(&handle).cloned()?;
        let rx = stream.rx.lock();
        rx.recv().ok()
    }

    pub fn cancel_stream(&self, handle: u64) {
        if let Some(stream) = self.streams.lock().get(&handle) {
            stream.cancel.store(true, Ordering::Release);
        }
    }

    pub fn close_stream(&self, handle: u64) {
        if let Some(stream) = self.streams.lock().remove(&handle) {
            stream.cancel.store(true, Ordering::Release);
        }
    }
}
