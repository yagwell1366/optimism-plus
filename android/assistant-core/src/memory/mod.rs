pub mod lifecycle;
pub mod potion;
pub mod profile;
pub mod remote;
pub mod scoring;

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use md5::{Digest, Md5};
use parking_lot::Mutex;
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Map, Value};
use uuid::Uuid;

use crate::config::{
    confidence_for, is_loopback_base, validate_endpoint_base, ProviderId, COSINE_FLOOR,
    DEDUP_COSINE_THRESHOLD, LOCAL_EMBEDDER_ID, MAX_MEMORY_LEN, MAX_SECTION_LEN, MAX_TAGS,
    MAX_TAG_LEN,
};
use crate::error::{CoreError, Result};
use crate::llm::LlmTransport;
use crate::memory::potion::PotionEmbedder;
use crate::memory::remote::RemoteEmbedder;
use crate::memory::scoring::{cosine, score_and_rank, ScoredCandidate};
use crate::storage::{now_iso_utc, open_sqlite};
use crate::text::{normalize_fact, sequence_similarity, terms, truncate_chars};

/// Unified embedder trait supporting offline Potion-4M and remote OpenAI/OpenRouter endpoints.
pub trait Embedder: Send + Sync {
    fn embedder_id(&self) -> &str;
    fn is_remote(&self) -> bool;
    fn encode_batch(&self, texts: &[String]) -> Result<Vec<Option<Vec<u8>>>>;
    fn encode(&self, text: &str) -> Result<Option<Vec<u8>>> {
        let mut res = self.encode_batch(&[text.to_string()])?;
        Ok(res.pop().flatten())
    }
}

struct MemoryState {
    conn: Connection,
    embedder: Option<Arc<dyn Embedder>>,
    embedder_mode: String,
    active_model: String,
    last_error: String,
    indexing: bool,
    generation: u64,
}

/// On-device Mem0-compatible SQLite memory engine with postings index,
/// selectable local/remote embeddings, background backfill, and semantic deduplication.
pub struct MemoryEngine {
    state: Mutex<MemoryState>,
    potion_dir: PathBuf,
    transport: Arc<dyn LlmTransport>,
    living_profile_enabled: AtomicBool,
}

impl MemoryEngine {
    pub fn open(
        db_path: &Path,
        potion_dir: PathBuf,
        transport: Arc<dyn LlmTransport>,
        living_profile: bool,
    ) -> Result<Arc<Self>> {
        let conn = open_sqlite(db_path, true)?;
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS facts(
                id TEXT PRIMARY KEY,
                section TEXT NOT NULL,
                normalized TEXT NOT NULL,
                payload TEXT NOT NULL,
                vector BLOB,
                updated TEXT NOT NULL,
                vector_model TEXT NOT NULL DEFAULT '',
                UNIQUE(section, normalized)
            );
            CREATE INDEX IF NOT EXISTS by_section ON facts(section, updated DESC);
            CREATE INDEX IF NOT EXISTS recent ON facts(updated DESC);
            CREATE INDEX IF NOT EXISTS pending ON facts(id) WHERE vector IS NULL;
            CREATE TABLE IF NOT EXISTS postings(
                term TEXT NOT NULL,
                id TEXT REFERENCES facts ON DELETE CASCADE,
                frequency INTEGER NOT NULL,
                PRIMARY KEY(term, id)
            ) WITHOUT ROWID;
            CREATE INDEX IF NOT EXISTS by_fact ON postings(id);
            CREATE TABLE IF NOT EXISTS changes(
                id TEXT REFERENCES facts ON DELETE CASCADE,
                action TEXT,
                changed TEXT
            );
            CREATE INDEX IF NOT EXISTS changes_id ON changes(id);",
        )?;

        // Legacy schema migration: add vector_model column if missing.
        let mut has_vector_model = false;
        {
            let mut stmt = conn.prepare("PRAGMA table_info(facts)")?;
            let rows = stmt.query_map([], |r| r.get::<_, String>(1))?;
            for name in rows {
                if name? == "vector_model" {
                    has_vector_model = true;
                    break;
                }
            }
        }
        if !has_vector_model {
            conn.execute(
                "ALTER TABLE facts ADD COLUMN vector_model TEXT NOT NULL DEFAULT ''",
                [],
            )?;
            conn.execute(
                "UPDATE facts SET vector_model = ?1 WHERE length(vector) = 512",
                params![LOCAL_EMBEDDER_ID],
            )?;
        }
        conn.execute(
            "CREATE INDEX IF NOT EXISTS by_vector_model ON facts(vector_model)",
            [],
        )?;

        Ok(Arc::new(Self {
            state: Mutex::new(MemoryState {
                conn,
                embedder: None,
                embedder_mode: "off".to_string(),
                active_model: String::new(),
                last_error: String::new(),
                indexing: false,
                generation: 0,
            }),
            potion_dir,
            transport,
            living_profile_enabled: AtomicBool::new(living_profile),
        }))
    }

    pub fn living_profile_enabled(&self) -> bool {
        self.living_profile_enabled.load(Ordering::Relaxed)
    }

    pub fn set_living_profile_enabled(&self, enabled: bool) {
        self.living_profile_enabled
            .store(enabled, Ordering::Relaxed);
    }

    pub fn has_embedder(&self) -> bool {
        self.state.lock().embedder.is_some()
    }

    pub fn is_indexing(&self) -> bool {
        self.state.lock().indexing
    }

    /// Configures the active embedder from a JSON value (`bool` or config object).
    pub fn configure(self: &Arc<Self>, config: &Value) -> Result<()> {
        let mode_str = if let Some(b) = config.as_bool() {
            if b { "local" } else { "off" }.to_string()
        } else if config.is_null() {
            "off".to_string()
        } else {
            config
                .get("mode")
                .and_then(Value::as_str)
                .unwrap_or("off")
                .trim()
                .to_lowercase()
        };

        let should_spawn = {
            let mut st = self.state.lock();
            st.last_error.clear();

            match mode_str.as_str() {
                "off" => {
                    st.embedder = None;
                    st.active_model.clear();
                    st.embedder_mode = "off".to_string();
                    st.generation += 1;
                    false
                }
                "local" => {
                    let already_local = st
                        .embedder
                        .as_ref()
                        .is_some_and(|e| e.embedder_id() == LOCAL_EMBEDDER_ID);
                    if !already_local {
                        match PotionEmbedder::load(&self.potion_dir) {
                            Ok(potion) => {
                                st.embedder = Some(Arc::new(potion));
                                st.generation += 1;
                            }
                            Err(err) => {
                                st.embedder = None;
                                st.active_model.clear();
                                st.embedder_mode = "off".to_string();
                                st.last_error = err.to_string();
                                st.generation += 1;
                                return Ok(());
                            }
                        }
                    }
                    st.active_model = LOCAL_EMBEDDER_ID.to_string();
                    st.embedder_mode = "local".to_string();
                    if !st.indexing {
                        st.indexing = true;
                        true
                    } else {
                        false
                    }
                }
                "openrouter" | "openai" => {
                    let provider = ProviderId::parse(&mode_str)?;
                    let raw_base = config
                        .get("base_url")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .trim();
                    let base = if raw_base.is_empty() {
                        provider.default_base_url().to_string()
                    } else {
                        validate_endpoint_base(raw_base)?
                    };
                    let api_key = config
                        .get("api_key")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .trim()
                        .to_string();
                    let model_id = config
                        .get("model")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .trim()
                        .to_string();
                    if model_id.is_empty() {
                        return Err(CoreError::Validation("Choose an embedding model.".into()));
                    }
                    if api_key.is_empty() && !is_loopback_base(&base) {
                        return Err(CoreError::Validation(
                            "Enter an API key for this embedding endpoint.".into(),
                        ));
                    }
                    let remote = RemoteEmbedder::new(
                        base,
                        api_key,
                        model_id,
                        provider,
                        Arc::clone(&self.transport),
                    )?;
                    let eid = remote.embedder_id().to_string();
                    st.embedder = Some(Arc::new(remote));
                    st.active_model = eid;
                    st.embedder_mode = mode_str;
                    st.generation += 1;
                    if !st.indexing {
                        st.indexing = true;
                        true
                    } else {
                        false
                    }
                }
                other => {
                    return Err(CoreError::Validation(format!(
                        "Unsupported embedder mode: {other}"
                    )));
                }
            }
        };

        if should_spawn {
            let engine = Arc::clone(self);
            let _ = std::thread::Builder::new()
                .name("memory-backfill".into())
                .spawn(move || engine.run_backfill());
        }
        Ok(())
    }

    /// Installs a custom embedder directly (used in unit tests).
    #[cfg(test)]
    pub fn set_custom_embedder(self: &Arc<Self>, embedder: Arc<dyn Embedder>, mode: &str) {
        let should_spawn = {
            let mut st = self.state.lock();
            st.active_model = embedder.embedder_id().to_string();
            st.embedder = Some(embedder);
            st.embedder_mode = mode.to_string();
            st.last_error.clear();
            st.generation += 1;
            if !st.indexing {
                st.indexing = true;
                true
            } else {
                false
            }
        };
        if should_spawn {
            let engine = Arc::clone(self);
            let _ = std::thread::spawn(move || engine.run_backfill());
        }
    }

    fn run_backfill(&self) {
        loop {
            let (embedder, generation, target_model, batch) = {
                let mut st = self.state.lock();
                let Some(embedder) = st.embedder.clone() else {
                    st.indexing = false;
                    return;
                };
                let target_model = embedder.embedder_id().to_string();
                let generation = st.generation;
                let batch_res = (|| -> Result<Vec<(String, String)>> {
                    let mut stmt = st.conn.prepare_cached(
                        "SELECT id, payload FROM facts
                         WHERE vector IS NULL OR vector_model != ?1
                         ORDER BY updated DESC LIMIT 32",
                    )?;
                    let rows = stmt.query_map(params![target_model], |r| {
                        Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
                    })?;
                    let mut out = Vec::new();
                    for r in rows {
                        out.push(r?);
                    }
                    Ok(out)
                })();
                match batch_res {
                    Ok(batch) if !batch.is_empty() => (embedder, generation, target_model, batch),
                    Ok(_) => {
                        st.indexing = false;
                        return;
                    }
                    Err(err) => {
                        st.last_error = err.to_string();
                        st.indexing = false;
                        return;
                    }
                }
            };

            let texts: Vec<String> = batch
                .iter()
                .map(|(_, payload)| {
                    serde_json::from_str::<Value>(payload)
                        .ok()
                        .and_then(|v| v["data"].as_str().map(ToOwned::to_owned))
                        .unwrap_or_default()
                })
                .collect();

            match embedder.encode_batch(&texts) {
                Ok(vectors) => {
                    let mut st = self.state.lock();
                    if st.generation != generation {
                        continue;
                    }
                    let update_res = (|| -> Result<()> {
                        let tx = st.conn.transaction()?;
                        {
                            let mut stmt = tx.prepare_cached(
                                "UPDATE facts SET vector = ?1, vector_model = ?2
                                 WHERE id = ?3 AND payload = ?4",
                            )?;
                            for ((mid, payload), vec_opt) in batch.iter().zip(vectors.into_iter()) {
                                let blob = vec_opt.unwrap_or_default();
                                stmt.execute(params![blob, target_model, mid, payload])?;
                            }
                        }
                        tx.commit()?;
                        Ok(())
                    })();
                    if let Err(err) = update_res {
                        st.last_error = err.to_string();
                        st.indexing = false;
                        return;
                    }
                }
                Err(err) => {
                    let mut st = self.state.lock();
                    st.last_error = err.to_string();
                    if st.generation == generation && !embedder.is_remote() {
                        st.embedder = None;
                        st.active_model.clear();
                    }
                    st.indexing = false;
                    return;
                }
            }
        }
    }

    fn embed_text(&self, text: &str) -> (Option<Vec<u8>>, String) {
        let (embedder, generation) = {
            let st = self.state.lock();
            (st.embedder.clone(), st.generation)
        };
        let Some(embedder) = embedder else {
            return (None, String::new());
        };
        let model_id = embedder.embedder_id().to_string();
        match embedder.encode(text) {
            Ok(vec_opt) => {
                let mut st = self.state.lock();
                if !st.last_error.is_empty() {
                    st.last_error.clear();
                }
                (Some(vec_opt.unwrap_or_default()), model_id)
            }
            Err(err) => {
                let mut st = self.state.lock();
                st.last_error = err.to_string();
                if st.generation == generation && !embedder.is_remote() {
                    st.embedder = None;
                    st.active_model.clear();
                }
                (None, String::new())
            }
        }
    }

    /// Adds a durable memory fact with exact and semantic deduplication.
    pub fn add_fact(
        &self,
        content: &str,
        section: &str,
        tags: &[String],
        source: &str,
        created_at_override: Option<&str>,
    ) -> Result<Value> {
        if section.is_empty() || section.len() > MAX_SECTION_LEN {
            return Err(CoreError::Validation("Invalid section".into()));
        }
        if tags.len() > MAX_TAGS || tags.iter().any(|t| t.len() > MAX_TAG_LEN) {
            return Err(CoreError::Validation("Invalid tags".into()));
        }
        let text = content.trim();
        if text.is_empty() || text.chars().count() > MAX_MEMORY_LEN {
            return Err(CoreError::Validation(
                "Use a fact between 1 and 4096 characters".into(),
            ));
        }

        let norm = normalize_fact(text);
        let now = created_at_override
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned)
            .unwrap_or_else(now_iso_utc);
        let tags_json = serde_json::to_string(tags)?;

        // Check exact dedup quickly before embedding.
        {
            let st = self.state.lock();
            if let Some(existing_id) = st
                .conn
                .query_row(
                    "SELECT id FROM facts WHERE section = ?1 AND normalized = ?2",
                    params![section, norm],
                    |r| r.get::<_, String>(0),
                )
                .optional()?
            {
                return Ok(json!({ "id": existing_id, "event": "NONE", "success": true }));
            }
        }

        // Compute embedding outside the SQLite lock so remote HTTP calls never block readers.
        let (vec_opt, vec_model) = self.embed_text(text);

        let mut st = self.state.lock();
        // Re-check exact dedup under lock to handle concurrent writers cleanly.
        if let Some(existing_id) = st
            .conn
            .query_row(
                "SELECT id FROM facts WHERE section = ?1 AND normalized = ?2",
                params![section, norm],
                |r| r.get::<_, String>(0),
            )
            .optional()?
        {
            return Ok(json!({ "id": existing_id, "event": "NONE", "success": true }));
        }

        // Same-section semantic deduplication (>= 0.85 cosine updates existing memory).
        if let Some(ref vec) = vec_opt {
            if !vec.is_empty() && !vec_model.is_empty() {
                if let Some(dup_id) = find_semantic_duplicate(&st.conn, section, &vec_model, vec)? {
                    let existing_payload: String = st.conn.query_row(
                        "SELECT payload FROM facts WHERE id = ?1",
                        params![dup_id],
                        |r| r.get(0),
                    )?;
                    let mut meta: Map<String, Value> =
                        serde_json::from_str(&existing_payload).unwrap_or_default();
                    let updated_now = now_iso_utc();
                    meta.insert("data".into(), json!(text));
                    meta.insert("hash".into(), json!(md5_hex(text)));
                    meta.insert("section".into(), json!(section));
                    meta.insert("updated_at".into(), json!(updated_now));
                    if !tags.is_empty() {
                        meta.insert("tags".into(), json!(tags_json));
                    }
                    meta.remove("text_lemmatized");

                    let tx = st.conn.transaction()?;
                    upsert_fact_and_postings(
                        &tx,
                        &dup_id,
                        section,
                        &norm,
                        &meta,
                        Some(vec.as_slice()),
                        &vec_model,
                    )?;
                    tx.execute(
                        "INSERT INTO changes VALUES (?1, 'UPDATE', ?2)",
                        params![dup_id, updated_now],
                    )?;
                    tx.commit()?;
                    return Ok(json!({ "id": dup_id, "event": "UPDATE", "success": true }));
                }
            }
        }

        let memory_id = Uuid::new_v4().to_string();
        let mut meta = Map::new();
        meta.insert("section".into(), json!(section));
        meta.insert("source".into(), json!(source));
        meta.insert("confidence".into(), json!(confidence_for(source)));
        meta.insert("created_at".into(), json!(now));
        meta.insert("updated_at".into(), json!(now));
        meta.insert("last_accessed".into(), json!(now));
        meta.insert("access_count".into(), json!(0));
        meta.insert("tags".into(), json!(tags_json));
        meta.insert("data".into(), json!(text));
        meta.insert("hash".into(), json!(md5_hex(text)));

        let tx = st.conn.transaction()?;
        upsert_fact_and_postings(
            &tx,
            &memory_id,
            section,
            &norm,
            &meta,
            vec_opt.as_deref(),
            &vec_model,
        )?;
        tx.execute(
            "INSERT INTO changes VALUES (?1, 'ADD', ?2)",
            params![memory_id, now],
        )?;
        tx.commit()?;
        Ok(json!({ "id": memory_id, "event": "ADD", "success": true }))
    }

    pub fn update_content(&self, memory_id: &str, new_content: &str) -> Result<Value> {
        let text = new_content.trim();
        if text.is_empty() || text.chars().count() > MAX_MEMORY_LEN {
            return Err(CoreError::Validation("Invalid memory length".into()));
        }
        let (vec_opt, vec_model) = self.embed_text(text);
        let mut st = self.state.lock();
        let existing_payload: String = st
            .conn
            .query_row(
                "SELECT payload FROM facts WHERE id = ?1",
                params![memory_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| {
                CoreError::NotFound(format!(
                    "Memory with id {memory_id} not found. Please provide a valid 'memory_id'"
                ))
            })?;
        let mut meta: Map<String, Value> = serde_json::from_str(&existing_payload)?;
        let section = meta
            .get("section")
            .and_then(Value::as_str)
            .unwrap_or("who")
            .to_string();
        let updated = now_iso_utc();
        meta.insert("data".into(), json!(text));
        meta.insert("hash".into(), json!(md5_hex(text)));
        meta.insert("updated_at".into(), json!(updated));
        meta.remove("text_lemmatized");

        let norm = normalize_fact(text);
        let tx = st.conn.transaction()?;
        upsert_fact_and_postings(
            &tx,
            memory_id,
            &section,
            &norm,
            &meta,
            vec_opt.as_deref(),
            &vec_model,
        )?;
        tx.execute(
            "INSERT INTO changes VALUES (?1, 'UPDATE', ?2)",
            params![memory_id, updated],
        )?;
        tx.commit()?;
        Ok(json!({ "id": memory_id, "event": "UPDATE", "success": true }))
    }

    pub fn update_metadata(&self, memory_id: &str, patch: &Map<String, Value>) -> Result<Value> {
        let st = self.state.lock();
        let existing_payload: String = st
            .conn
            .query_row(
                "SELECT payload FROM facts WHERE id = ?1",
                params![memory_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| CoreError::NotFound("Unknown memory".into()))?;
        let mut meta: Map<String, Value> = serde_json::from_str(&existing_payload)?;
        for (k, v) in patch {
            meta.insert(k.clone(), v.clone());
        }
        st.conn.execute(
            "UPDATE facts SET payload = ?1 WHERE id = ?2",
            params![serde_json::to_string(&meta)?, memory_id],
        )?;
        Ok(json!({ "id": memory_id, "event": "UPDATE", "success": true }))
    }

    pub fn delete_fact(&self, memory_id: &str) -> Result<Value> {
        let st = self.state.lock();
        let changed = st
            .conn
            .execute("DELETE FROM facts WHERE id = ?1", params![memory_id])?;
        if changed == 0 {
            return Err(CoreError::NotFound(format!(
                "Memory with id {memory_id} not found. Please provide a valid 'memory_id'"
            )));
        }
        Ok(json!({ "id": memory_id, "event": "DELETE", "success": true }))
    }

    /// Compare-and-swap deletion used during maintenance so concurrently edited memories survive.
    pub fn delete_if_current(&self, memory_id: &str, expected_updated_at: &str) -> Result<bool> {
        let st = self.state.lock();
        let current: Option<String> = st
            .conn
            .query_row(
                "SELECT updated FROM facts WHERE id = ?1",
                params![memory_id],
                |r| r.get(0),
            )
            .optional()?;
        match current {
            Some(ref ts) if ts == expected_updated_at => {
                st.conn
                    .execute("DELETE FROM facts WHERE id = ?1", params![memory_id])?;
                Ok(true)
            }
            _ => Ok(false),
        }
    }

    pub fn get(&self, memory_id: &str) -> Result<Option<Value>> {
        let st = self.state.lock();
        let row: Option<(String, String)> = st
            .conn
            .query_row(
                "SELECT id, payload FROM facts WHERE id = ?1",
                params![memory_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        Ok(row.and_then(|(id, payload)| format_fact_item(&id, &payload)))
    }

    pub fn get_all(
        &self,
        section: Option<&str>,
        tags_filter: &[String],
        top_k: usize,
    ) -> Result<Vec<Value>> {
        let limit = top_k.clamp(1, 10_000);
        let sql_limit = if tags_filter.is_empty() {
            limit as i64
        } else {
            10_000_i64
        };
        let req_tags: HashSet<&str> = tags_filter.iter().map(String::as_str).collect();

        let st = self.state.lock();
        let mut results = Vec::new();
        if let Some(sec) = section.filter(|s| !s.is_empty()) {
            let mut stmt = st.conn.prepare_cached(
                "SELECT id, payload FROM facts WHERE section = ?1 ORDER BY updated DESC, id LIMIT ?2",
            )?;
            let rows = stmt.query_map(params![sec, sql_limit], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?;
            for row in rows {
                let (id, payload) = row?;
                if let Some(entry) = format_fact_item(&id, &payload) {
                    if matches_tags(&entry, &req_tags) {
                        results.push(entry);
                        if results.len() >= limit {
                            break;
                        }
                    }
                }
            }
        } else {
            let mut stmt = st.conn.prepare_cached(
                "SELECT id, payload FROM facts ORDER BY updated DESC, id LIMIT ?1",
            )?;
            let rows = stmt.query_map(params![sql_limit], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?;
            for row in rows {
                let (id, payload) = row?;
                if let Some(entry) = format_fact_item(&id, &payload) {
                    if matches_tags(&entry, &req_tags) {
                        results.push(entry);
                        if results.len() >= limit {
                            break;
                        }
                    }
                }
            }
        }
        Ok(results)
    }

    /// Hybrid lexical (inverted postings index) + semantic (cosine) search with Mem0 scoring.
    pub fn search(
        &self,
        query: &str,
        section: Option<&str>,
        tags_filter: &[String],
        top_k: usize,
    ) -> Result<Vec<Value>> {
        let q_prefix = truncate_chars(query, 512);
        let mut seen = HashSet::new();
        let mut tokens = Vec::new();
        for tok in terms(q_prefix) {
            if seen.insert(tok.clone()) {
                tokens.push(tok);
                if tokens.len() >= 20 {
                    break;
                }
            }
        }

        if tokens.is_empty() && !self.has_embedder() {
            return Ok(Vec::new());
        }

        let limit = top_k.clamp(1, 50);
        let req_tags: HashSet<&str> = tags_filter.iter().map(String::as_str).collect();

        // Compute query vector outside SQLite lock (remote embedder may do HTTP I/O).
        let (query_vec, target_model) = self.embed_text(q_prefix);

        let st = self.state.lock();
        let mut lexical: HashMap<String, f64> = HashMap::new();
        let mut candidate_order: Vec<String> = Vec::new();
        let mut candidate_seen: HashSet<String> = HashSet::new();

        if !tokens.is_empty() {
            let placeholders = vec!["?"; tokens.len()].join(",");
            let condition = if section.is_some_and(|s| !s.is_empty()) {
                " AND f.section = ?"
            } else {
                ""
            };
            let sql = format!(
                "SELECT p.id, COUNT(*), SUM(1.0 - 1.0 / (1 + frequency))
                 FROM postings p JOIN facts f ON f.id = p.id
                 WHERE p.term IN ({placeholders}) {condition}
                 GROUP BY p.id
                 ORDER BY COUNT(*) DESC, 3 DESC, MAX(f.updated) DESC, p.id
                 LIMIT 256"
            );
            let mut sql_params: Vec<&dyn rusqlite::ToSql> =
                tokens.iter().map(|t| t as &dyn rusqlite::ToSql).collect();
            let sec_owned = section.filter(|s| !s.is_empty()).map(ToOwned::to_owned);
            if let Some(ref sec) = sec_owned {
                sql_params.push(sec);
            }
            let mut stmt = st.conn.prepare(&sql)?;
            let rows = stmt.query_map(sql_params.as_slice(), |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, i64>(1)?,
                    r.get::<_, f64>(2)?,
                ))
            })?;
            let token_len = tokens.len() as f64;
            for r in rows {
                let (mid, n, freq) = r?;
                let n_f = n as f64;
                let score = (0.56 + 0.38 * n_f / token_len + 0.06 * freq / n_f).min(1.0);
                if candidate_seen.insert(mid.clone()) {
                    candidate_order.push(mid.clone());
                }
                lexical.insert(mid, score);
            }
        }

        let mut semantic: HashMap<String, f64> = HashMap::new();
        if let Some(ref qv) = query_vec {
            if !qv.is_empty() && !target_model.is_empty() {
                let qv_len = qv.len() as i64;
                if let Some(sec) = section.filter(|s| !s.is_empty()) {
                    let mut stmt = st.conn.prepare_cached(
                        "SELECT id, vector FROM facts
                         WHERE vector_model = ?1 AND length(vector) = ?2 AND section = ?3",
                    )?;
                    let rows = stmt.query_map(params![target_model, qv_len, sec], |r| {
                        Ok((r.get::<_, String>(0)?, r.get::<_, Vec<u8>>(1)?))
                    })?;
                    for r in rows {
                        let (mid, vec) = r?;
                        let sim = cosine(qv, &vec) as f64;
                        if sim.is_finite() && sim >= 0.46 {
                            if candidate_seen.insert(mid.clone()) {
                                candidate_order.push(mid.clone());
                            }
                            semantic.insert(mid, (sim + 0.1).min(1.0));
                        }
                    }
                } else {
                    let mut stmt = st.conn.prepare_cached(
                        "SELECT id, vector FROM facts
                         WHERE vector_model = ?1 AND length(vector) = ?2",
                    )?;
                    let rows = stmt.query_map(params![target_model, qv_len], |r| {
                        Ok((r.get::<_, String>(0)?, r.get::<_, Vec<u8>>(1)?))
                    })?;
                    for r in rows {
                        let (mid, vec) = r?;
                        let sim = cosine(qv, &vec) as f64;
                        if sim.is_finite() && sim >= 0.46 {
                            if candidate_seen.insert(mid.clone()) {
                                candidate_order.push(mid.clone());
                            }
                            semantic.insert(mid, (sim + 0.1).min(1.0));
                        }
                    }
                }
            }
        }

        let candidates: Vec<ScoredCandidate> = candidate_order
            .into_iter()
            .map(|mid| {
                let lex = lexical.get(&mid).copied().unwrap_or(0.0);
                let sem = semantic.get(&mid).copied().unwrap_or(0.0);
                let mut primary = lex.max(sem);
                if lex > 0.0 && sem > 0.0 {
                    primary = (primary + 0.05 * sem).min(1.0);
                }
                ScoredCandidate {
                    id: mid,
                    score: primary,
                }
            })
            .collect();

        let rank_limit = if req_tags.is_empty() {
            limit
        } else {
            candidates.len()
        };
        let empty = HashMap::new();
        let ranked = score_and_rank(&candidates, &empty, &empty, 0.55, rank_limit);

        let mut results = Vec::new();
        for cand in ranked {
            let row: Option<String> = st
                .conn
                .query_row(
                    "SELECT payload FROM facts WHERE id = ?1",
                    params![cand.id],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(payload) = row {
                if let Some(mut entry) = format_fact_item(&cand.id, &payload) {
                    if matches_tags(&entry, &req_tags) {
                        entry["score"] = json!(cand.score);
                        results.push(entry);
                        if results.len() >= limit {
                            break;
                        }
                    }
                }
            }
        }
        Ok(results)
    }

    pub fn touch_access(&self, entries: &[Value]) {
        if entries.is_empty() {
            return;
        }
        let now = now_iso_utc();
        for mem in entries {
            let Some(mid) = mem.get("id").and_then(Value::as_str) else {
                continue;
            };
            let count = mem
                .get("metadata")
                .and_then(|m| m.get("access_count"))
                .and_then(Value::as_i64)
                .unwrap_or(0)
                + 1;
            let mut patch = Map::new();
            patch.insert("last_accessed".into(), json!(now));
            patch.insert("access_count".into(), json!(count));
            let _ = self.update_metadata(mid, &patch);
        }
    }

    /// Context search: scores with source boost, removes near-duplicates (>0.8 Gestalt similarity),
    /// caps at 5 items, and records access counts.
    pub fn context_search(&self, query: &str, top_k: usize) -> Value {
        let Ok(mems) = self.search(query, None, &[], top_k) else {
            return json!({ "memories": [] });
        };
        let mut scored: Vec<(f64, Value, Value)> = Vec::new();
        for m in mems {
            let cos = m.get("score").and_then(Value::as_f64).unwrap_or(0.0);
            if cos < COSINE_FLOOR {
                continue;
            }
            let text = m.get("memory").and_then(Value::as_str).unwrap_or("");
            if text.is_empty() {
                continue;
            }
            let meta = m.get("metadata").cloned().unwrap_or_else(|| json!({}));
            let section = meta.get("section").and_then(Value::as_str).unwrap_or("");
            let source = meta
                .get("source")
                .and_then(Value::as_str)
                .unwrap_or("explicit");
            let created_at = meta.get("created_at").and_then(Value::as_str).unwrap_or("");
            let boost = match source {
                "explicit" => 0.05,
                "sensor" => 0.03,
                _ => 0.01,
            };
            let final_score = round3(cos + boost);
            let item = json!({
                "id": m.get("id").and_then(Value::as_str).unwrap_or(""),
                "text": text,
                "section": section,
                "source": source,
                "created_at": created_at,
                "cosine": round3(cos),
                "score": final_score,
            });
            scored.push((final_score, item, m));
        }

        scored.sort_by(|a, b| b.0.partial_cmp(&a.0).unwrap_or(std::cmp::Ordering::Equal));

        let mut deduped: Vec<Value> = Vec::new();
        let mut matched_raw: Vec<Value> = Vec::new();
        for (_, item, raw) in scored {
            let text = item["text"].as_str().unwrap_or("");
            let is_dup = deduped.iter().any(|existing| {
                sequence_similarity(text, existing["text"].as_str().unwrap_or("")) > 0.8
            });
            if !is_dup {
                deduped.push(item);
                matched_raw.push(raw);
                if deduped.len() >= 5 {
                    break;
                }
            }
        }
        self.touch_access(&matched_raw);
        json!({ "memories": deduped })
    }

    /// Structured fallback profile when living profile is disabled or not yet generated.
    pub fn structured_profile(&self) -> String {
        let mut parts = Vec::new();
        for section in ["who", "preferences", "projects", "goals_plans"] {
            if let Ok(rows) = self.get_all(Some(section), &[], 3) {
                for m in rows {
                    if let Some(text) = m.get("memory").and_then(Value::as_str) {
                        parts.push(format!("[{section}] {}", truncate_chars(text, 300)));
                    }
                }
            }
        }
        parts.join("\n")
    }

    pub fn section_counts(&self) -> Result<Value> {
        let st = self.state.lock();
        let mut stmt = st
            .conn
            .prepare_cached("SELECT section, COUNT(*) FROM facts GROUP BY section")?;
        let rows = stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))?;
        let mut counts = Map::new();
        for r in rows {
            let (sec, cnt) = r?;
            counts.insert(sec, json!(cnt));
        }
        Ok(json!({ "sections": Value::Object(counts) }))
    }

    pub fn status(&self, stored_profile: &(String, i64)) -> Result<Value> {
        let st = self.state.lock();
        let total: i64 = st
            .conn
            .query_row("SELECT COUNT(*) FROM facts", [], |r| r.get(0))?;
        let indexed: i64 = if !st.active_model.is_empty() {
            st.conn.query_row(
                "SELECT COUNT(*) FROM facts WHERE vector_model = ?1 AND length(vector) > 0",
                params![st.active_model],
                |r| r.get(0),
            )?
        } else {
            0
        };
        Ok(json!({
            "count": total,
            "semantic": st.embedder.is_some(),
            "mode": st.embedder_mode,
            "embedder_id": st.active_model,
            "indexed": indexed,
            "indexing": st.indexing,
            "error": st.last_error,
            "has_profile": !stored_profile.0.is_empty(),
            "profile_updated_at": stored_profile.1,
            "living_profile": self.living_profile_enabled(),
        }))
    }

    #[cfg(test)]
    pub fn clear_all_facts(&self) -> Result<()> {
        let st = self.state.lock();
        st.conn.execute("DELETE FROM facts", [])?;
        Ok(())
    }

    #[cfg(test)]
    pub fn changes_count(&self) -> Result<i64> {
        let st = self.state.lock();
        Ok(st
            .conn
            .query_row("SELECT COUNT(*) FROM changes", [], |r| r.get(0))?)
    }
}

fn find_semantic_duplicate(
    conn: &Connection,
    section: &str,
    active_model: &str,
    vector: &[u8],
) -> Result<Option<String>> {
    let mut stmt = conn.prepare_cached(
        "SELECT id, vector FROM facts WHERE section = ?1 AND vector_model = ?2 AND length(vector) = ?3",
    )?;
    let rows = stmt.query_map(params![section, active_model, vector.len() as i64], |r| {
        Ok((r.get::<_, String>(0)?, r.get::<_, Vec<u8>>(1)?))
    })?;
    let mut best_id = None;
    let mut best_score = DEDUP_COSINE_THRESHOLD;
    for r in rows {
        let (mid, existing) = r?;
        let sim = cosine(vector, &existing);
        if sim.is_finite() && sim >= best_score {
            best_score = sim;
            best_id = Some(mid);
        }
    }
    Ok(best_id)
}

fn upsert_fact_and_postings(
    tx: &Connection,
    vector_id: &str,
    section: &str,
    normalized: &str,
    payload: &Map<String, Value>,
    vector: Option<&[u8]>,
    vector_model: &str,
) -> Result<()> {
    let text = payload.get("data").and_then(Value::as_str).unwrap_or("");
    let updated = payload
        .get("updated_at")
        .and_then(Value::as_str)
        .unwrap_or("");
    let tags_str = payload
        .get("tags")
        .and_then(Value::as_str)
        .and_then(|s| serde_json::from_str::<Vec<String>>(s).ok())
        .map(|v| v.join(" "))
        .unwrap_or_default();
    let active_model = if vector.is_some() { vector_model } else { "" };

    tx.execute(
        "INSERT INTO facts(id, section, normalized, payload, vector, updated, vector_model)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
         ON CONFLICT(id) DO UPDATE SET
            normalized = excluded.normalized,
            section = excluded.section,
            payload = excluded.payload,
            vector = excluded.vector,
            updated = excluded.updated,
            vector_model = excluded.vector_model",
        params![
            vector_id,
            section,
            normalized,
            serde_json::to_string(payload)?,
            vector,
            updated,
            active_model
        ],
    )?;

    tx.execute("DELETE FROM postings WHERE id = ?1", params![vector_id])?;
    let mut counts: HashMap<String, i64> = HashMap::new();
    for term in terms(&format!("{section} {tags_str} {text}")) {
        *counts.entry(term).or_insert(0) += 1;
    }
    let mut stmt = tx.prepare_cached("INSERT INTO postings VALUES (?1, ?2, ?3)")?;
    for (term, freq) in counts {
        stmt.execute(params![term, vector_id, freq])?;
    }
    Ok(())
}

fn format_fact_item(mid: &str, raw_payload: &str) -> Option<Value> {
    let mut meta: Map<String, Value> = serde_json::from_str(raw_payload).ok()?;
    let text = meta.remove("data")?.as_str()?.to_string();
    meta.remove("hash");
    let created_at = meta
        .get("created_at")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let updated_at = meta
        .get("updated_at")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    Some(json!({
        "id": mid,
        "memory": text,
        "metadata": Value::Object(meta),
        "created_at": created_at,
        "updated_at": updated_at,
    }))
}

fn matches_tags(entry: &Value, req_tags: &HashSet<&str>) -> bool {
    if req_tags.is_empty() {
        return true;
    }
    let raw_tags = entry
        .get("metadata")
        .and_then(|m| m.get("tags"))
        .and_then(Value::as_str)
        .unwrap_or("[]");
    let parsed: Vec<String> = serde_json::from_str(raw_tags).unwrap_or_default();
    let present: HashSet<&str> = parsed.iter().map(String::as_str).collect();
    req_tags.is_subset(&present)
}

fn md5_hex(text: &str) -> String {
    let digest = Md5::digest(text.as_bytes());
    let mut out = String::with_capacity(32);
    for b in digest {
        use std::fmt::Write;
        let _ = write!(&mut out, "{b:02x}");
    }
    out
}

#[inline]
fn round3(v: f64) -> f64 {
    (v * 1000.0).round() / 1000.0
}
