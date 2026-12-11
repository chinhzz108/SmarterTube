//! Off-heap resident `SettingsSearchIndex` — keeps the pre-folded settings buffer completely off
//! the Android ART Java heap and executes each keystroke search (fold + score + title-prefix
//! tie-breaker + dedup + sort + cap) in ONE tiny JNI call returning `int[<=80]`.
//!
//! Eliminates:
//! - ~100 KB `byte[] foldedFlatIndex` + 600+ `String[] foldedTitles` on Java heap
//! - ~100 KB JNI byte-array copy on every single keystroke
//! - Extra `foldText()` JNI round-trip per keystroke.

use std::sync::{Mutex, OnceLock};

use crate::{build_folded_settings_index, fold_vietnamese_ascii, score_settings_flat_with_folded};

struct ResidentSettingsIndex {
    folded_flat: Box<[u8]>,
    title_ranges: Box<[(u32, u32)]>,
    dedup_key_ids: Box<[i32]>,
    unique_key_count: usize,
    entry_count: usize,
}

impl ResidentSettingsIndex {
    fn build(raw_packed: &[u8], dedup_key_ids: &[i32], unique_key_count: usize) -> Option<Self> {
        let folded_vec = build_folded_settings_index(raw_packed)?;
        if folded_vec.len() < 4 {
            return None;
        }
        let count = u32::from_le_bytes(folded_vec[0..4].try_into().ok()?) as usize;
        if count != dedup_key_ids.len() {
            return None;
        }
        let mut title_ranges = Vec::with_capacity(count);
        let mut pos = 4usize;
        for _ in 0..count {
            let mut t_start = 0u32;
            let mut t_end = 0u32;
            for f in 0..4 {
                if pos + 2 > folded_vec.len() {
                    return None;
                }
                let flen = u16::from_le_bytes([folded_vec[pos], folded_vec[pos + 1]]) as usize;
                pos += 2;
                if pos + flen > folded_vec.len() {
                    return None;
                }
                if f == 0 {
                    t_start = pos as u32;
                    t_end = (pos + flen) as u32;
                }
                pos += flen;
            }
            title_ranges.push((t_start, t_end));
        }
        Some(Self {
            folded_flat: folded_vec.into_boxed_slice(),
            title_ranges: title_ranges.into_boxed_slice(),
            dedup_key_ids: dedup_key_ids.to_vec().into_boxed_slice(),
            unique_key_count: unique_key_count.max(1),
            entry_count: count,
        })
    }

    fn query(&self, query: &str, max_results: usize) -> Vec<i32> {
        let trimmed = query.trim();
        if trimmed.is_empty() || self.entry_count == 0 || max_results == 0 {
            return Vec::new();
        }
        let folded_query = fold_vietnamese_ascii(trimmed);
        let first_word = match folded_query.split_whitespace().next() {
            Some(w) if !w.is_empty() => w.as_bytes(),
            _ => return Vec::new(),
        };
        let raw_scores = match score_settings_flat_with_folded(&self.folded_flat, &folded_query) {
            Some(s) if s.len() >= self.entry_count => s,
            _ => return Vec::new(),
        };

        let mut seen = vec![false; self.unique_key_count];
        let mut packed: Vec<u64> = Vec::with_capacity(max_results.min(self.entry_count));

        for i in 0..self.entry_count {
            let raw = raw_scores[i];
            if raw < 0 {
                continue;
            }
            let kid = self.dedup_key_ids[i];
            if kid >= 0 {
                let kidx = kid as usize;
                if kidx < seen.len() {
                    if seen[kidx] {
                        continue;
                    }
                    seen[kidx] = true;
                }
            }
            let mut rank = (raw as u32) * 2;
            if raw == 0 {
                let (ts, te) = self.title_ranges[i];
                let title_bytes = &self.folded_flat[ts as usize..te as usize];
                if !title_bytes.starts_with(first_word) {
                    rank = 1; // exact title starting with first word beats substring title match
                }
            }
            packed.push(((rank as u64) << 32) | (i as u32 as u64));
        }

        packed.sort_unstable();
        let limit = packed.len().min(max_results);
        let mut out = Vec::with_capacity(limit);
        for &p in &packed[..limit] {
            out.push((p & 0xFFFF_FFFF) as i32);
        }
        out
    }
}

fn global_settings_index() -> &'static Mutex<Option<ResidentSettingsIndex>> {
    static IDX: OnceLock<Mutex<Option<ResidentSettingsIndex>>> = OnceLock::new();
    IDX.get_or_init(|| Mutex::new(None))
}

pub fn settings_index_build(
    raw_packed: &[u8],
    dedup_key_ids: &[i32],
    unique_key_count: usize,
) -> bool {
    let built = match ResidentSettingsIndex::build(raw_packed, dedup_key_ids, unique_key_count) {
        Some(idx) => idx,
        None => return false,
    };
    match global_settings_index().lock() {
        Ok(mut g) => {
            *g = Some(built);
            true
        }
        Err(_) => false,
    }
}

pub fn settings_index_query(query: &str, max_results: usize) -> Vec<i32> {
    match global_settings_index().lock() {
        Ok(g) => match g.as_ref() {
            Some(idx) => idx.query(query, max_results),
            None => Vec::new(),
        },
        Err(_) => Vec::new(),
    }
}

pub fn settings_index_clear() {
    if let Ok(mut g) = global_settings_index().lock() {
        *g = None;
    }
}
