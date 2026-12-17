use std::collections::HashMap;
use std::path::Path;

use crate::config::LOCAL_EMBEDDER_ID;
use crate::error::{CoreError, Result};
use crate::memory::Embedder;
use crate::text::words;

const ROW_STRIDE: usize = 132; // 4-byte f32 scale + 128 int8 weights
const EMBED_DIM: usize = 128;

/// Offline WordPiece + per-row int8-quantized 128-d Potion-base-4M embedder.
pub struct PotionEmbedder {
    tokens: HashMap<String, usize>,
    weights: Vec<u8>,
}

impl PotionEmbedder {
    pub fn load(dir: &Path) -> Result<Self> {
        let vocab_path = dir.join("vocab.txt");
        let weights_path = dir.join("weights.bin");
        let vocab_text = std::fs::read_to_string(&vocab_path).map_err(|e| {
            CoreError::Io(format!(
                "Failed to load Potion vocab at {}: {e}",
                vocab_path.display()
            ))
        })?;
        let weights = std::fs::read(&weights_path).map_err(|e| {
            CoreError::Io(format!(
                "Failed to load Potion weights at {}: {e}",
                weights_path.display()
            ))
        })?;

        let mut tokens = HashMap::new();
        let mut vocab_count = 0usize;
        for (i, line) in vocab_text.lines().enumerate() {
            tokens.insert(line.to_string(), i);
            vocab_count = i + 1;
        }
        if weights.len() != ROW_STRIDE * vocab_count {
            return Err(CoreError::Validation("Invalid embedding weights".into()));
        }
        Ok(Self { tokens, weights })
    }

    fn pieces(&self, word: &str) -> Vec<usize> {
        let chars: Vec<char> = word.chars().collect();
        if chars.len() > 100 {
            return Vec::new();
        }
        let mut start = 0usize;
        let mut ids = Vec::new();
        let mut buf = String::with_capacity(word.len() + 2);
        while start < chars.len() {
            let mut matched = None;
            for end in (start + 1..=chars.len()).rev() {
                buf.clear();
                if start > 0 {
                    buf.push_str("##");
                }
                for &c in &chars[start..end] {
                    buf.push(c);
                }
                if let Some(&id) = self.tokens.get(buf.as_str()) {
                    matched = Some((id, end));
                    break;
                }
            }
            match matched {
                Some((id, end)) => {
                    ids.push(id);
                    start = end;
                }
                None => return Vec::new(),
            }
        }
        ids
    }

    pub fn encode_text(&self, text: &str) -> Option<Vec<u8>> {
        let mut pooled = [0.0_f64; EMBED_DIM];
        let mut count = 0usize;

        for word in words(text).into_iter().take(128) {
            for token in self.pieces(&word) {
                let offset = ROW_STRIDE * token;
                let scale =
                    f32::from_le_bytes(self.weights[offset..offset + 4].try_into().unwrap()) as f64;
                let row = &self.weights[offset + 4..offset + ROW_STRIDE];
                for (acc, &q) in pooled.iter_mut().zip(row.iter()) {
                    *acc += scale * (q as i8 as f64);
                }
                count += 1;
            }
        }
        if count == 0 {
            return None;
        }
        let sq_sum: f64 = pooled.iter().map(|v| v * v).sum();
        let norm = sq_sum.sqrt();
        if norm == 0.0 || !norm.is_finite() {
            return None;
        }
        let inv = 1.0 / norm;
        let mut out = Vec::with_capacity(EMBED_DIM * 4);
        for v in pooled {
            out.extend_from_slice(&((v * inv) as f32).to_le_bytes());
        }
        Some(out)
    }
}

impl Embedder for PotionEmbedder {
    fn embedder_id(&self) -> &str {
        LOCAL_EMBEDDER_ID
    }

    fn is_remote(&self) -> bool {
        false
    }

    fn encode_batch(&self, texts: &[String]) -> Result<Vec<Option<Vec<u8>>>> {
        Ok(texts.iter().map(|t| self.encode_text(t)).collect())
    }
}
