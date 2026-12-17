use std::collections::HashSet;
use std::sync::OnceLock;

use unicode_normalization::UnicodeNormalization;

const STOP_WORDS: &[&str] = &[
    "a", "an", "the", "i", "am", "is", "are", "was", "were", "be", "do", "does", "did", "have",
    "has", "had", "my", "me", "you", "your", "it", "in", "on", "at", "to", "off", "can", "could",
    "would", "should", "what", "when", "where", "how", "why", "who", "which", "and", "or", "if",
    "so", "of", "for", "with", "that", "this", "these", "there", "about", "please", "tell",
    "remember",
];

fn stop_set() -> &'static HashSet<&'static str> {
    static SET: OnceLock<HashSet<&'static str>> = OnceLock::new();
    SET.get_or_init(|| STOP_WORDS.iter().copied().collect())
}

/// Unicode NFKD case-folded word extraction matching Python's `re.findall(r"[^\W_]+", ...)`
/// after stripping Unicode combining marks (Mn/Mc/Me).
pub fn words(text: &str) -> Vec<String> {
    let folded: String = text
        .to_lowercase()
        .nfkd()
        .filter(|&c| !is_combining_mark(c))
        .collect();

    let mut out = Vec::new();
    let mut current = String::new();
    for ch in folded.chars() {
        if ch.is_alphanumeric() {
            current.push(ch);
        } else if !current.is_empty() {
            out.push(std::mem::take(&mut current));
        }
    }
    if !current.is_empty() {
        out.push(current);
    }
    out
}

/// Strips stop words and truncates each token to 80 characters.
pub fn terms(text: &str) -> Vec<String> {
    let stops = stop_set();
    words(text)
        .into_iter()
        .filter(|w| !stops.contains(w.as_str()))
        .map(|w| w.chars().take(80).collect())
        .collect()
}

/// Normalizes text for exact deduplication (`" ".join(text.casefold().split())`).
pub fn normalize_fact(text: &str) -> String {
    text.to_lowercase()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

/// Conservative 4-char/token estimator matching the Python core.
pub fn estimate_tokens(text: &str) -> usize {
    (text.chars().count() / 4).max(1)
}

/// Safe UTF-8 character prefix truncation (never slices mid-codepoint).
pub fn truncate_chars(text: &str, max_chars: usize) -> &str {
    match text.char_indices().nth(max_chars) {
        Some((idx, _)) => &text[..idx],
        None => text,
    }
}

/// Gestalt pattern-matching similarity ratio (`2 * M / T`), equivalent to
/// Python's `difflib.SequenceMatcher(None, a, b).ratio()`.
pub fn sequence_similarity(a: &str, b: &str) -> f64 {
    let a_chars: Vec<char> = a.chars().collect();
    let b_chars: Vec<char> = b.chars().collect();
    let total = a_chars.len() + b_chars.len();
    if total == 0 {
        return 1.0;
    }
    let matched = gestalt_matches(&a_chars, &b_chars);
    (2.0 * matched as f64) / (total as f64)
}

fn gestalt_matches(a: &[char], b: &[char]) -> usize {
    if a.is_empty() || b.is_empty() {
        return 0;
    }
    // Find longest contiguous common substring via two-row DP.
    let mut prev = vec![0usize; b.len() + 1];
    let mut curr = vec![0usize; b.len() + 1];
    let mut best_len = 0usize;
    let mut best_a_end = 0usize;
    let mut best_b_end = 0usize;

    for (i, &ca) in a.iter().enumerate() {
        for (j, &cb) in b.iter().enumerate() {
            if ca == cb {
                let len = prev[j] + 1;
                curr[j + 1] = len;
                if len > best_len {
                    best_len = len;
                    best_a_end = i + 1;
                    best_b_end = j + 1;
                }
            } else {
                curr[j + 1] = 0;
            }
        }
        std::mem::swap(&mut prev, &mut curr);
        curr.fill(0);
    }

    if best_len == 0 {
        return 0;
    }
    let a_start = best_a_end - best_len;
    let b_start = best_b_end - best_len;
    best_len
        + gestalt_matches(&a[..a_start], &b[..b_start])
        + gestalt_matches(&a[best_a_end..], &b[best_b_end..])
}

#[inline]
fn is_combining_mark(c: char) -> bool {
    let u = c as u32;
    matches!(
        u,
        0x0300..=0x036F
            | 0x1AB0..=0x1AFF
            | 0x1DC0..=0x1DFF
            | 0x20D0..=0x20FF
            | 0xFE20..=0xFE2F
    )
}
