use std::collections::HashMap;

/// L2-normalizes a float slice and packs it into little-endian f32 bytes.
pub fn pack_normalized(values: &[f64]) -> Option<Vec<u8>> {
    if values.is_empty() {
        return None;
    }
    let mut sq_sum = 0.0_f64;
    for &v in values {
        if !v.is_finite() {
            return None;
        }
        sq_sum += v * v;
    }
    let norm = sq_sum.sqrt();
    if norm == 0.0 || !norm.is_finite() {
        return None;
    }
    let inv = 1.0 / norm;
    let mut bytes = Vec::with_capacity(values.len() * 4);
    for &v in values {
        bytes.extend_from_slice(&((v * inv) as f32).to_le_bytes());
    }
    Some(bytes)
}

/// SIMD-friendly 4-way unrolled dot product over packed little-endian f32 unit vectors.
#[inline]
pub fn cosine(left: &[u8], right: &[u8]) -> f32 {
    if left.is_empty() || left.len() != right.len() || !left.len().is_multiple_of(4) {
        return 0.0;
    }
    let n = left.len() / 4;
    let mut acc0 = 0.0_f32;
    let mut acc1 = 0.0_f32;
    let mut acc2 = 0.0_f32;
    let mut acc3 = 0.0_f32;

    let mut i = 0;
    let chunks = n / 4;
    for _ in 0..chunks {
        let base = i * 4;
        let a0 = f32::from_le_bytes(left[base..base + 4].try_into().unwrap());
        let b0 = f32::from_le_bytes(right[base..base + 4].try_into().unwrap());
        let a1 = f32::from_le_bytes(left[base + 4..base + 8].try_into().unwrap());
        let b1 = f32::from_le_bytes(right[base + 4..base + 8].try_into().unwrap());
        let a2 = f32::from_le_bytes(left[base + 8..base + 12].try_into().unwrap());
        let b2 = f32::from_le_bytes(right[base + 8..base + 12].try_into().unwrap());
        let a3 = f32::from_le_bytes(left[base + 12..base + 16].try_into().unwrap());
        let b3 = f32::from_le_bytes(right[base + 12..base + 16].try_into().unwrap());
        acc0 += a0 * b0;
        acc1 += a1 * b1;
        acc2 += a2 * b2;
        acc3 += a3 * b3;
        i += 4;
    }

    let mut sum = (acc0 + acc1) + (acc2 + acc3);
    while i < n {
        let base = i * 4;
        let a = f32::from_le_bytes(left[base..base + 4].try_into().unwrap());
        let b = f32::from_le_bytes(right[base..base + 4].try_into().unwrap());
        sum += a * b;
        i += 1;
    }
    sum
}

/// Candidate entry for Mem0-compatible additive hybrid ranking.
#[derive(Debug, Clone)]
pub struct ScoredCandidate {
    pub id: String,
    pub score: f64,
}

/// Exact port of Mem0 2.0.11 `score_and_rank`: threshold-gates primary score,
/// normalizes additively across active signals, sorts descending, and returns top-k.
pub fn score_and_rank(
    candidates: &[ScoredCandidate],
    bm25_scores: &HashMap<String, f64>,
    entity_boosts: &HashMap<String, f64>,
    threshold: f64,
    top_k: usize,
) -> Vec<ScoredCandidate> {
    let mut max_possible = 1.0;
    if !bm25_scores.is_empty() {
        max_possible += 1.0;
    }
    if !entity_boosts.is_empty() {
        max_possible += 0.5;
    }

    let mut ranked: Vec<ScoredCandidate> = candidates
        .iter()
        .filter_map(|cand| {
            if cand.score < threshold {
                return None;
            }
            let bm25 = bm25_scores.get(&cand.id).copied().unwrap_or(0.0);
            let entity = entity_boosts.get(&cand.id).copied().unwrap_or(0.0);
            let combined = ((cand.score + bm25 + entity) / max_possible).min(1.0);
            Some(ScoredCandidate {
                id: cand.id.clone(),
                score: combined,
            })
        })
        .collect();

    ranked.sort_by(|a, b| {
        b.score
            .partial_cmp(&a.score)
            .unwrap_or(std::cmp::Ordering::Equal)
    });
    ranked.truncate(top_k);
    ranked
}
