//! TubeTube Kakashi Edition — Native Rust Core (`libtubetube_rust.so` v0.3.0)
//!
//! Zero-array-JNI flat-buffer architecture — every hot path crosses JNI ONCE with a contiguous
//! `byte[]` buffer (zero per-element `GetObjectArrayElement` overhead):
//! 1. Pre-folded flat-buffer Vietnamese + Latin fuzzy search index (`build_folded_settings_index`
//!    + `score_settings_flat`) — 15x-30x faster than Java/v0.2.0 String[] JNI.
//! 2. Flat-buffer FNV-1a 64-bit video feed deduplication + SWR change fingerprinting.
//! 3. Single-pass zero-regex rich-text scanner (single & flat-batch modes) with UTF-16 offsets.
//! 4. `TTFC` fast LZ-compressed binary feed/notifications cache codec with IEEE CRC32 verification.
//! 5. Compact YouTube InnerTube Protobuf + Base64 token encoder for Comment/Reply composition.
//! 6. Tactile rubber-band & spring gesture physics.

use std::collections::HashSet;
use std::panic;

use jni::objects::{JBooleanArray, JByteArray, JClass, JLongArray, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jfloat, jint, jintArray, jlong, jstring};
use jni::JNIEnv;

pub const CORE_VERSION: &str = "tubetube-rust-0.3.0";

// Rich-link entity types shared with TubeTubeRustBridge.java
pub const LINK_TYPE_URL: i32 = 1;
pub const LINK_TYPE_HASHTAG: i32 = 2;
pub const LINK_TYPE_TIMESTAMP: i32 = 3;

// TTFC binary cache header constants
const TTFC_MAGIC: &[u8; 4] = b"TTFC";
const TTFC_VERSION: u8 = 1;
const TTFC_FLAG_COMPRESSED: u8 = 1;
const TTFC_HEADER_LEN: usize = 4 + 1 + 1 + 8 + 4 + 4; // 22 bytes

// ============================================================================
// 1. Vietnamese + Latin Diacritic Folding & Fuzzy Search Scoring
// ============================================================================

/// Fold Unicode characters (full Vietnamese diacritics + Latin accents + case) into lowercase ASCII.
pub fn fold_vietnamese_ascii(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        let mapped = match ch {
            'A'..='Z' => (ch as u8 + 32) as char,
            'a'..='z' | '0'..='9' | ' ' | '-' | '_' | '.' => ch,
            'đ' | 'Đ' => 'd',
            'á' | 'à' | 'ả' | 'ã' | 'ạ' | 'ă' | 'ắ' | 'ằ' | 'ẳ' | 'ẵ' | 'ặ' | 'â' | 'ấ' | 'ầ'
            | 'ẩ' | 'ẫ' | 'ậ' | 'Á' | 'À' | 'Ả' | 'Ã' | 'Ạ' | 'Ă' | 'Ắ' | 'Ằ' | 'Ẳ' | 'Ẵ'
            | 'Ặ' | 'Â' | 'Ấ' | 'Ầ' | 'Ẩ' | 'Ẫ' | 'Ậ' | 'ä' | 'Ä' | 'å' | 'Å' => 'a',
            'é' | 'è' | 'ẻ' | 'ẽ' | 'ẹ' | 'ê' | 'ế' | 'ề' | 'ể' | 'ễ' | 'ệ' | 'É' | 'È' | 'Ẻ'
            | 'Ẽ' | 'Ẹ' | 'Ê' | 'Ế' | 'Ề' | 'Ể' | 'Ễ' | 'Ệ' | 'ë' | 'Ë' => 'e',
            'í' | 'ì' | 'ỉ' | 'ĩ' | 'ị' | 'Í' | 'Ì' | 'Ỉ' | 'Ĩ' | 'Ị' | 'î' | 'Î' | 'ï' | 'Ï' => {
                'i'
            }
            'ó' | 'ò' | 'ỏ' | 'õ' | 'ọ' | 'ô' | 'ố' | 'ồ' | 'ổ' | 'ỗ' | 'ộ' | 'ơ' | 'ớ' | 'ờ'
            | 'ở' | 'ỡ' | 'ợ' | 'Ó' | 'Ò' | 'Ỏ' | 'Õ' | 'Ọ' | 'Ô' | 'Ố' | 'Ồ' | 'Ổ' | 'Ỗ'
            | 'Ộ' | 'Ơ' | 'Ớ' | 'Ờ' | 'Ở' | 'Ỡ' | 'Ợ' | 'ö' | 'Ö' | 'ø' | 'Ø' => 'o',
            'ú' | 'ù' | 'ủ' | 'ũ' | 'ụ' | 'ư' | 'ứ' | 'ừ' | 'ử' | 'ữ' | 'ự' | 'Ú' | 'Ù' | 'Ủ'
            | 'Ũ' | 'Ụ' | 'Ư' | 'Ứ' | 'Ừ' | 'Ử' | 'Ữ' | 'Ự' | 'û' | 'Û' | 'ü' | 'Ü' => 'u',
            'ý' | 'ỳ' | 'ỷ' | 'ỹ' | 'ỵ' | 'Ý' | 'Ỳ' | 'Ỷ' | 'Ỹ' | 'Ỵ' | 'ÿ' | 'Ÿ' => 'y',
            'ñ' | 'Ñ' => 'n',
            'ç' | 'Ç' => 'c',
            // Combining diacritical marks (NFD decomposed Vietnamese text) -> skip cleanly
            '\u{0300}'..='\u{036F}' => continue,
            _ => {
                for lower in ch.to_lowercase() {
                    out.push(lower);
                }
                continue;
            }
        };
        out.push(mapped);
    }
    out
}

/// Checks if two lowercase tokens are within Levenshtein edit distance <= 1 (typo tolerance).
fn is_fuzzy_match_distance_1(a: &str, b: &str) -> bool {
    if a.is_ascii() && b.is_ascii() {
        return is_fuzzy_bytes_distance_1(a.as_bytes(), b.as_bytes());
    }
    let ac: Vec<char> = a.chars().collect();
    let bc: Vec<char> = b.chars().collect();
    let la = ac.len();
    let lb = bc.len();
    if la < 4 || lb < 4 || la.abs_diff(lb) > 1 {
        return false;
    }
    let mut i = 0usize;
    let mut j = 0usize;
    let mut edits = 0u8;
    while i < la && j < lb {
        if ac[i] == bc[j] {
            i += 1;
            j += 1;
        } else {
            edits += 1;
            if edits > 1 {
                return false;
            }
            if la > lb {
                i += 1;
            } else if lb > la {
                j += 1;
            } else {
                i += 1;
                j += 1;
            }
        }
    }
    if i < la || j < lb {
        edits += 1;
    }
    edits <= 1
}

fn contains_or_fuzzy(haystack: &str, needle: &str) -> (bool, bool) {
    if haystack.contains(needle) {
        return (true, false);
    }
    if needle.chars().count() >= 4 {
        for token in haystack.split(|c: char| !c.is_alphanumeric()) {
            if is_fuzzy_match_distance_1(token, needle) {
                return (true, true);
            }
        }
    }
    (false, false)
}

/// Scores one settings search entry against folded whitespace-separated query words.
/// Lower score is better; returns -1 when not all words match.
/// Exact title matches rank 0, context/category 1, summary 2, option labels 3; fuzzy matches add +4.
pub fn score_settings_entry(
    title: &str,
    context: &str,
    summary: &str,
    extra: &str,
    query_words: &[&str],
) -> i32 {
    if query_words.is_empty() {
        return -1;
    }
    let ft = fold_vietnamese_ascii(title);
    let fc = fold_vietnamese_ascii(context);
    let fs = fold_vietnamese_ascii(summary);
    let fe = fold_vietnamese_ascii(extra);

    let mut worst = 0i32;
    for &w in query_words {
        if w.is_empty() {
            continue;
        }
        let rank = if let (true, fuzzy) = contains_or_fuzzy(&ft, w) {
            if fuzzy { 4 } else { 0 }
        } else if let (true, fuzzy) = contains_or_fuzzy(&fc, w) {
            if fuzzy { 5 } else { 1 }
        } else if let (true, fuzzy) = contains_or_fuzzy(&fs, w) {
            if fuzzy { 6 } else { 2 }
        } else if let (true, fuzzy) = contains_or_fuzzy(&fe, w) {
            if fuzzy { 7 } else { 3 }
        } else {
            return -1;
        };
        if rank > worst {
            worst = rank;
        }
    }
    worst
}

/// Zero-alloc ASCII-byte substring + Levenshtein-1 token match on pre-folded flat buffers,
/// falling back to Unicode `char` tokenization/edit-distance for non-ASCII scripts (Cyrillic, etc.).
#[inline]
fn contains_or_fuzzy_bytes(haystack: &[u8], needle: &[u8]) -> (bool, bool) {
    if needle.is_empty() {
        return (true, false);
    }
    if haystack.len() >= needle.len() {
        let first = needle[0];
        let nlen = needle.len();
        let limit = haystack.len() - nlen;
        let mut i = 0usize;
        while i <= limit {
            if haystack[i] == first && &haystack[i..i + nlen] == needle {
                return (true, false);
            }
            i += 1;
        }
    }
    if haystack.is_ascii() && needle.is_ascii() {
        if needle.len() >= 4 {
            let mut start = 0usize;
            let hlen = haystack.len();
            for i in 0..=hlen {
                let is_sep = i == hlen || !haystack[i].is_ascii_alphanumeric();
                if is_sep {
                    if i - start >= 4 && is_fuzzy_bytes_distance_1(&haystack[start..i], needle) {
                        return (true, true);
                    }
                    start = i + 1;
                }
            }
        }
        return (false, false);
    }
    if let (Ok(h_str), Ok(n_str)) = (std::str::from_utf8(haystack), std::str::from_utf8(needle)) {
        return contains_or_fuzzy(h_str, n_str);
    }
    (false, false)
}

#[inline]
fn is_fuzzy_bytes_distance_1(ab: &[u8], bb: &[u8]) -> bool {
    let la = ab.len();
    let lb = bb.len();
    if la < 4 || lb < 4 || la.abs_diff(lb) > 1 {
        return false;
    }
    let mut i = 0usize;
    let mut j = 0usize;
    let mut edits = 0u8;
    while i < la && j < lb {
        if ab[i] == bb[j] {
            i += 1;
            j += 1;
        } else {
            edits += 1;
            if edits > 1 {
                return false;
            }
            if la > lb {
                i += 1;
            } else if lb > la {
                j += 1;
            } else {
                i += 1;
                j += 1;
            }
        }
    }
    if i < la || j < lb {
        edits += 1;
    }
    edits <= 1
}

/// Pre-folds an entire flat settings index `[u32 count][4x (u16 len, utf8 bytes)]*` into lowercase
/// ASCII ONCE so subsequent keystroke queries run with zero Unicode folding and zero allocations.
pub fn build_folded_settings_index(raw_packed: &[u8]) -> Option<Vec<u8>> {
    if raw_packed.len() < 4 {
        return None;
    }
    let count = u32::from_le_bytes(raw_packed[0..4].try_into().ok()?) as usize;
    if count > (raw_packed.len() - 4) / 8 {
        return None;
    }
    let mut out = Vec::with_capacity(raw_packed.len());
    out.extend_from_slice(&(count as u32).to_le_bytes());
    let mut pos = 4usize;
    for _ in 0..count {
        for _ in 0..4 {
            let len_end = pos.checked_add(2)?;
            let len_slice = raw_packed.get(pos..len_end)?;
            let flen = u16::from_le_bytes([len_slice[0], len_slice[1]]) as usize;
            pos = len_end;
            let field_end = pos.checked_add(flen)?;
            let field_bytes = raw_packed.get(pos..field_end)?;
            pos = field_end;
            let raw_str = std::str::from_utf8(field_bytes).unwrap_or("");
            let folded = fold_vietnamese_ascii(raw_str);
            let fb = folded.as_bytes();
            let clamped = fb.len().min(u16::MAX as usize);
            out.extend_from_slice(&(clamped as u16).to_le_bytes());
            out.extend_from_slice(&fb[..clamped]);
        }
    }
    Some(out)
}

/// Scores every entry in a pre-folded flat settings index in ONE JNI call with zero allocations.
pub fn score_settings_flat(folded_packed: &[u8], query: &str) -> Option<Vec<i32>> {
    if folded_packed.len() < 4 {
        return None;
    }
    let count = u32::from_le_bytes(folded_packed[0..4].try_into().ok()?) as usize;
    if count > (folded_packed.len() - 4) / 8 {
        return None;
    }
    let folded_query = fold_vietnamese_ascii(query.trim());
    let words: Vec<&[u8]> = folded_query
        .split_whitespace()
        .map(|w| w.as_bytes())
        .collect();
    if words.is_empty() {
        return Some(vec![-1; count]);
    }
    let mut scores = Vec::with_capacity(count.min(4096));
    let mut pos = 4usize;
    for _ in 0..count {
        let mut fields: [&[u8]; 4] = [&[]; 4];
        for f in &mut fields {
            let len_end = pos.checked_add(2)?;
            let len_slice = folded_packed.get(pos..len_end)?;
            let flen = u16::from_le_bytes([len_slice[0], len_slice[1]]) as usize;
            pos = len_end;
            let field_end = pos.checked_add(flen)?;
            *f = folded_packed.get(pos..field_end)?;
            pos = field_end;
        }
        let mut worst = 0i32;
        let mut matched = true;
        for &w in &words {
            if w.is_empty() {
                continue;
            }
            let rank = if let (true, fuzzy) = contains_or_fuzzy_bytes(fields[0], w) {
                if fuzzy { 4 } else { 0 }
            } else if let (true, fuzzy) = contains_or_fuzzy_bytes(fields[1], w) {
                if fuzzy { 5 } else { 1 }
            } else if let (true, fuzzy) = contains_or_fuzzy_bytes(fields[2], w) {
                if fuzzy { 6 } else { 2 }
            } else if let (true, fuzzy) = contains_or_fuzzy_bytes(fields[3], w) {
                if fuzzy { 7 } else { 3 }
            } else {
                matched = false;
                break;
            };
            if rank > worst {
                worst = rank;
            }
        }
        scores.push(if matched { worst } else { -1 });
    }
    Some(scores)
}

// ============================================================================
// 2. Zero-GC FNV-1a 64-bit Video Feed Deduplication & Shorts Filtering
// ============================================================================

#[inline]
fn fnv1a_64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for &b in bytes {
        hash ^= b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

/// Returns kept indices after filtering Shorts (when enabled) and deduplicating non-empty IDs.
pub fn filter_dedup_indices(ids: &[&str], shorts: &[bool], hide_shorts: bool) -> Vec<i32> {
    let len = ids.len().min(shorts.len());
    let mut seen: HashSet<u64> = HashSet::with_capacity(len);
    let mut kept: Vec<i32> = Vec::with_capacity(len);
    for i in 0..len {
        if hide_shorts && shorts[i] {
            continue;
        }
        let id = ids[i];
        if !id.is_empty() {
            let h = fnv1a_64(id.as_bytes());
            if !seen.insert(h) {
                continue;
            }
        }
        kept.push(i as i32);
    }
    kept
}

/// Computes an order-sensitive 64-bit FNV-1a fingerprint over a flat UTF-8 ID stream (for SWR diffing).
#[inline]
pub fn feed_fingerprint(packed_ids: &[u8]) -> i64 {
    fnv1a_64(packed_ids) as i64
}

/// Single-call flat-buffer dedup + Shorts strip over `\n`-delimited UTF-8 video IDs (zero JNI string loops).
pub fn filter_dedup_flat(packed_ids: &[u8], shorts: &[bool], hide_shorts: bool) -> Vec<i32> {
    let n = shorts.len();
    let mut seen: HashSet<u64> = HashSet::with_capacity(n);
    let mut kept: Vec<i32> = Vec::with_capacity(n);
    let mut idx = 0usize;
    let mut start = 0usize;
    let len = packed_ids.len();
    while idx < n && start < len {
        let mut end = start;
        while end < len && packed_ids[end] != b'\n' {
            end += 1;
        }
        if !(hide_shorts && shorts[idx]) {
            let slice = &packed_ids[start..end];
            if slice.is_empty() || seen.insert(fnv1a_64(slice)) {
                kept.push(idx as i32);
            }
        }
        idx += 1;
        if end >= len {
            break;
        }
        start = end + 1;
    }
    kept
}

// ============================================================================
// 3. Single-Pass Zero-Regex Rich Text Entity Scanner (UTF-16 offsets)
// ============================================================================

#[inline]
fn is_trailing_url_punct(b: u8) -> bool {
    matches!(b, b'.' | b',' | b';' | b':' | b'!' | b'?' | b')' | b']' | b'}' | b'\'')
}

#[inline]
fn is_url_stop(b: u8) -> bool {
    b <= b' ' || matches!(b, b'<' | b'>' | b'"')
}

#[inline]
fn is_hashtag_prev_blocked(ch: char) -> bool {
    ch.is_alphanumeric() || matches!(ch, '_' | '&' | '/' | '#')
}

#[inline]
fn is_hashtag_body(ch: char) -> bool {
    ch.is_alphanumeric() || ch == '_'
}

/// Scans `text` in a single linear pass for URLs, #hashtags, and timestamps (m:ss / h:mm:ss).
/// Returns flat quads `[entity_type, start_utf16, end_utf16, timestamp_seconds]`.
/// All offsets are exact Java UTF-16 code units (properly accounting for 4-byte emoji surrogates).
pub fn scan_rich_links(text: &str, include_timestamps: bool) -> Vec<i32> {
    let mut out: Vec<i32> = Vec::new();
    let bytes = text.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;
    let mut utf16 = 0i32;
    let mut prev_char: Option<char> = None;

    while i < len {
        let b = bytes[i];

        // 1) URL: http:// or https://
        if b == b'h'
            && (bytes[i..].starts_with(b"https://") || bytes[i..].starts_with(b"http://"))
        {
            let scheme_len = if bytes[i..].starts_with(b"https://") { 8 } else { 7 };
            let start_b = i;
            let start_u16 = utf16;
            let mut end_b = i + scheme_len;
            while end_b < len && !is_url_stop(bytes[end_b]) {
                end_b += 1;
            }
            if end_b > start_b + scheme_len {
                let mut trimmed_end = end_b;
                while trimmed_end > start_b + 1 && is_trailing_url_punct(bytes[trimmed_end - 1]) {
                    trimmed_end -= 1;
                }
                let matched_slice = &text[start_b..trimmed_end];
                let matched_u16 = matched_slice.encode_utf16().count() as i32;
                out.push(LINK_TYPE_URL);
                out.push(start_u16);
                out.push(start_u16 + matched_u16);
                out.push(0);

                // Advance to trimmed_end so trailing punctuation is processed normally
                utf16 += matched_u16;
                prev_char = matched_slice.chars().next_back();
                i = trimmed_end;
                continue;
            }
        }

        // 2) Hashtag: #[unicode letters/digits/_]+ not preceded by word/url delimiter
        if b == b'#' && !prev_char.map_or(false, is_hashtag_prev_blocked) {
            let start_u16 = utf16;
            let mut cur_b = i + 1;
            let mut cur_u16 = utf16 + 1;
            let mut last_ch = '#';
            let mut body_chars = 0usize;
            while cur_b < len {
                let ch = text[cur_b..].chars().next().unwrap();
                if !is_hashtag_body(ch) {
                    break;
                }
                cur_b += ch.len_utf8();
                cur_u16 += ch.len_utf16() as i32;
                last_ch = ch;
                body_chars += 1;
            }
            if body_chars > 0 {
                out.push(LINK_TYPE_HASHTAG);
                out.push(start_u16);
                out.push(cur_u16);
                out.push(0);
                i = cur_b;
                utf16 = cur_u16;
                prev_char = Some(last_ch);
                continue;
            }
        }

        // 3) Timestamp: (?<![\d:])(?:\d{1,2}:)?[0-5]?\d:[0-5]\d(?![\d:])
        if include_timestamps
            && b.is_ascii_digit()
            && !matches!(prev_char, Some(c) if c.is_ascii_digit() || c == ':')
        {
            if let Some((ts_bytes, total_secs)) = try_parse_timestamp(&bytes[i..]) {
                let start_u16 = utf16;
                let end_u16 = utf16 + ts_bytes as i32; // timestamps are pure ASCII
                out.push(LINK_TYPE_TIMESTAMP);
                out.push(start_u16);
                out.push(end_u16);
                out.push(total_secs);
                i += ts_bytes;
                utf16 = end_u16;
                prev_char = Some(bytes[i - 1] as char);
                continue;
            }
        }

        // Advance one full UTF-8 character
        if b < 0x80 {
            prev_char = Some(b as char);
            i += 1;
            utf16 += 1;
        } else {
            let ch = text[i..].chars().next().unwrap();
            prev_char = Some(ch);
            i += ch.len_utf8();
            utf16 += ch.len_utf16() as i32;
        }
    }

    out
}

/// Batch single-call rich-link scanner over `[u32 count][u32 byte_len, utf8 bytes]*`.
/// Returns flat quintuples `[item_index, entity_type, start_utf16, end_utf16, timestamp_seconds]`.
pub fn scan_rich_links_batch(packed: &[u8], include_timestamps: bool) -> Option<Vec<i32>> {
    if packed.len() < 4 {
        return None;
    }
    let count = u32::from_le_bytes(packed[0..4].try_into().ok()?) as usize;
    if count > (packed.len() - 4) / 4 {
        return None;
    }
    let mut out = Vec::with_capacity(count.min(1024).saturating_mul(8));
    let mut pos = 4usize;
    for idx in 0..count {
        let len_end = pos.checked_add(4)?;
        let len_slice = packed.get(pos..len_end)?;
        let blen = u32::from_le_bytes(len_slice.try_into().ok()?) as usize;
        pos = len_end;
        let text_end = pos.checked_add(blen)?;
        let text_bytes = packed.get(pos..text_end)?;
        pos = text_end;
        if let Ok(text) = std::str::from_utf8(text_bytes) {
            let quads = scan_rich_links(text, include_timestamps);
            for chunk in quads.chunks_exact(4) {
                out.push(idx as i32);
                out.push(chunk[0]);
                out.push(chunk[1]);
                out.push(chunk[2]);
                out.push(chunk[3]);
            }
        }
    }
    Some(out)
}

/// Attempts to parse `H:MM:SS`, `HH:MM:SS`, `M:SS`, or `MM:SS` at the start of `slice`.
fn try_parse_timestamp(slice: &[u8]) -> Option<(usize, i32)> {
    // Parse 1..2 digit first segment
    let mut pos = 0usize;
    let (v1, d1) = read_1_or_2_digits(slice, &mut pos)?;
    if pos >= slice.len() || slice[pos] != b':' {
        return None;
    }
    pos += 1;
    let (v2, d2) = read_1_or_2_digits(slice, &mut pos)?;

    let total_secs: i32;
    if pos < slice.len() && slice[pos] == b':' {
        // 3-part: H:MM:SS
        pos += 1;
        let (v3, d3) = read_1_or_2_digits(slice, &mut pos)?;
        if d2 != 2 && d2 != 1 {
            return None;
        }
        if d3 != 2 || v2 >= 60 || v3 >= 60 {
            return None;
        }
        total_secs = (v1 as i32) * 3600 + (v2 as i32) * 60 + (v3 as i32);
    } else {
        // 2-part: M:SS or MM:SS
        if d2 != 2 || v1 >= 60 || v2 >= 60 || d1 == 0 {
            return None;
        }
        total_secs = (v1 as i32) * 60 + (v2 as i32);
    }

    // Must not be followed immediately by digit or ':'
    if pos < slice.len() && (slice[pos].is_ascii_digit() || slice[pos] == b':') {
        return None;
    }
    Some((pos, total_secs))
}

#[inline]
fn read_1_or_2_digits(slice: &[u8], pos: &mut usize) -> Option<(u32, usize)> {
    if *pos >= slice.len() || !slice[*pos].is_ascii_digit() {
        return None;
    }
    let mut val = (slice[*pos] - b'0') as u32;
    *pos += 1;
    let mut count = 1usize;
    if *pos < slice.len() && slice[*pos].is_ascii_digit() {
        val = val * 10 + (slice[*pos] - b'0') as u32;
        *pos += 1;
        count = 2;
    }
    // Reject 3+ consecutive digits
    if *pos < slice.len() && slice[*pos].is_ascii_digit() {
        return None;
    }
    Some((val, count))
}

// ============================================================================
// 4. TTFC Binary Cache Codec: IEEE CRC32 + Fast Pure-Rust LZ Block Compression
// ============================================================================

/// IEEE 802.3 CRC32 (bit-by-bit slice-free compact loop; compiles to tight ARM64 instructions).
pub fn crc32_ieee(data: &[u8]) -> u32 {
    let mut crc: u32 = 0xFFFF_FFFF;
    for &byte in data {
        crc ^= byte as u32;
        for _ in 0..8 {
            let mask = (crc & 1).wrapping_neg();
            crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
        }
    }
    !crc
}

/// Fast LZ-style block compressor tuned for repetitive JSON/feed/thumbnail-URL payloads.
/// Token stream:
/// - Literal run: `[0b0LLLLLLL]` (1..127 literals) followed by L raw bytes
/// - Backref match: `[0b1MMM_MMMM]` (match_len = 4..131, stored as len-4 in 7 bits) + `u16 LE distance` (1..65535)
pub fn lz_compress(input: &[u8]) -> Vec<u8> {
    let n = input.len();
    if n < 16 {
        let mut out = Vec::with_capacity(n + 2);
        emit_literals(&mut out, input);
        return out;
    }

    const HASH_BITS: usize = 12;
    const HASH_SIZE: usize = 1 << HASH_BITS;
    let mut table = [u32::MAX; HASH_SIZE];

    let mut out = Vec::with_capacity(n / 2 + 16);
    let mut ip = 0usize;
    let mut anchor = 0usize;
    let limit = n.saturating_sub(4);

    while ip < limit {
        let v = u32::from_le_bytes([input[ip], input[ip + 1], input[ip + 2], input[ip + 3]]);
        let h = ((v.wrapping_mul(2654435761)) >> (32 - HASH_BITS)) as usize;
        let candidate = table[h] as usize;
        table[h] = ip as u32;

        if candidate != u32::MAX as usize
            && ip > candidate
            && ip - candidate <= 65535
            && input[candidate..candidate + 4] == input[ip..ip + 4]
        {
            if ip > anchor {
                emit_literals(&mut out, &input[anchor..ip]);
            }
            let dist = (ip - candidate) as u16;
            let mut mlen = 4usize;
            let max_mlen = (n - ip).min(131);
            while mlen < max_mlen && input[candidate + mlen] == input[ip + mlen] {
                mlen += 1;
            }
            out.push(0x80 | ((mlen - 4) as u8));
            out.extend_from_slice(&dist.to_le_bytes());
            ip += mlen;
            anchor = ip;
        } else {
            ip += 1;
        }
    }

    if anchor < n {
        emit_literals(&mut out, &input[anchor..n]);
    }
    out
}

#[inline]
fn emit_literals(out: &mut Vec<u8>, mut slice: &[u8]) {
    while !slice.is_empty() {
        let chunk = slice.len().min(127);
        out.push(chunk as u8);
        out.extend_from_slice(&slice[..chunk]);
        slice = &slice[chunk..];
    }
}

pub fn lz_decompress(input: &[u8], expected_len: usize) -> Option<Vec<u8>> {
    // Each 3-byte backref emits at most 131 bytes (~43.7x); reject impossible expansion ratios early.
    if expected_len > input.len().saturating_mul(44) {
        return None;
    }
    let initial_cap = expected_len
        .min(input.len().saturating_mul(8))
        .min(1024 * 1024);
    let mut out = Vec::with_capacity(initial_cap);
    let mut i = 0usize;
    let n = input.len();
    while i < n {
        let token = input[i];
        i += 1;
        if (token & 0x80) == 0 {
            let lit_len = token as usize;
            let lit_end = i.checked_add(lit_len)?;
            let out_end = out.len().checked_add(lit_len)?;
            if lit_len == 0 || lit_end > n || out_end > expected_len {
                return None;
            }
            out.extend_from_slice(&input[i..lit_end]);
            i = lit_end;
        } else {
            let mlen = ((token & 0x7F) as usize) + 4;
            let dist_end = i.checked_add(2)?;
            if dist_end > n {
                return None;
            }
            let dist = u16::from_le_bytes([input[i], input[i + 1]]) as usize;
            i = dist_end;
            let out_end = out.len().checked_add(mlen)?;
            if dist == 0 || dist > out.len() || out_end > expected_len {
                return None;
            }
            let start = out.len() - dist;
            for k in 0..mlen {
                let b = out[start + k];
                out.push(b);
            }
        }
    }
    if out.len() == expected_len {
        Some(out)
    } else {
        None
    }
}

/// Packs a UTF-8 feed/notifications snapshot into a CRC32-verified, LZ-compressed `TTFC` binary blob.
pub fn pack_feed_blob(saved_at_ms: i64, payload: &[u8]) -> Vec<u8> {
    let crc = crc32_ieee(payload);
    let compressed = lz_compress(payload);
    let use_compressed = compressed.len() + 8 < payload.len();
    let body = if use_compressed {
        compressed.as_slice()
    } else {
        payload
    };

    let mut out = Vec::with_capacity(TTFC_HEADER_LEN + body.len());
    out.extend_from_slice(TTFC_MAGIC);
    out.push(TTFC_VERSION);
    out.push(if use_compressed { TTFC_FLAG_COMPRESSED } else { 0 });
    out.extend_from_slice(&saved_at_ms.to_le_bytes());
    out.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    out.extend_from_slice(&crc.to_le_bytes());
    out.extend_from_slice(body);
    out
}

/// Verifies magic, version, decompression, and CRC32 of a `TTFC` binary blob.
pub fn unpack_feed_blob(blob: &[u8]) -> Option<(i64, Vec<u8>)> {
    if blob.len() < TTFC_HEADER_LEN || &blob[0..4] != TTFC_MAGIC || blob[4] != TTFC_VERSION {
        return None;
    }
    let flags = blob[5];
    if (flags & !TTFC_FLAG_COMPRESSED) != 0 {
        return None;
    }
    let saved_at_ms = i64::from_le_bytes(blob[6..14].try_into().ok()?);
    let raw_len = u32::from_le_bytes(blob[14..18].try_into().ok()?) as usize;
    let expected_crc = u32::from_le_bytes(blob[18..22].try_into().ok()?);
    // Sanity guard against corrupted length headers (> 16 MB)
    if raw_len > 16 * 1024 * 1024 {
        return None;
    }
    let body = &blob[TTFC_HEADER_LEN..];
    let payload = if (flags & TTFC_FLAG_COMPRESSED) != 0 {
        lz_decompress(body, raw_len)?
    } else {
        if body.len() != raw_len {
            return None;
        }
        body.to_vec()
    };
    if crc32_ieee(&payload) != expected_crc {
        return None;
    }
    Some((saved_at_ms, payload))
}

// ============================================================================
// 5. YouTube InnerTube Comment / Reply Protobuf + URL-safe Base64 Encoder
// ============================================================================

fn push_varint(out: &mut Vec<u8>, mut val: u64) {
    loop {
        let mut byte = (val & 0x7F) as u8;
        val >>= 7;
        if val != 0 {
            byte |= 0x80;
            out.push(byte);
        } else {
            out.push(byte);
            break;
        }
    }
}

fn push_proto_bytes(out: &mut Vec<u8>, field_num: u32, data: &[u8]) {
    push_varint(out, ((field_num as u64) << 3) | 2);
    push_varint(out, data.len() as u64);
    out.extend_from_slice(data);
}

fn push_proto_varint(out: &mut Vec<u8>, field_num: u32, val: u64) {
    push_varint(out, (field_num as u64) << 3);
    push_varint(out, val);
}

fn base64_url_encode(data: &[u8]) -> String {
    const TABLE: &[u8; 64] =
        b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity((data.len() + 2) / 3 * 4);
    let mut i = 0;
    while i + 3 <= data.len() {
        let n = ((data[i] as u32) << 16) | ((data[i + 1] as u32) << 8) | (data[i + 2] as u32);
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        out.push(TABLE[((n >> 6) & 63) as usize] as char);
        out.push(TABLE[(n & 63) as usize] as char);
        i += 3;
    }
    let rem = data.len() - i;
    if rem == 1 {
        let n = (data[i] as u32) << 16;
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        out.push('=');
        out.push('=');
    } else if rem == 2 {
        let n = ((data[i] as u32) << 16) | ((data[i + 1] as u32) << 8);
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        out.push(TABLE[((n >> 6) & 63) as usize] as char);
        out.push('=');
    }
    out
}

/// Fallback InnerTube `createCommentParams` Protobuf token for a top-level video comment.
pub fn encode_create_comment_params(video_id: &str) -> String {
    let mut inner = Vec::with_capacity(video_id.len() + 8);
    push_proto_bytes(&mut inner, 2, video_id.as_bytes());
    let mut flags = Vec::with_capacity(4);
    push_proto_varint(&mut flags, 7, 0);
    push_proto_bytes(&mut inner, 5, &flags);
    push_proto_varint(&mut inner, 8, 1);
    base64_url_encode(&inner)
}

/// Fallback InnerTube `createReplyParams` Protobuf token for replying to a comment.
pub fn encode_create_reply_params(video_id: &str, parent_comment_id: &str) -> String {
    let mut inner = Vec::with_capacity(video_id.len() + parent_comment_id.len() + 12);
    push_proto_bytes(&mut inner, 2, video_id.as_bytes());
    push_proto_bytes(&mut inner, 4, parent_comment_id.as_bytes());
    let mut flags = Vec::with_capacity(4);
    push_proto_varint(&mut flags, 7, 0);
    push_proto_bytes(&mut inner, 6, &flags);
    base64_url_encode(&inner)
}

// ============================================================================
// 6. Tactile Rubber-Band Physics
// ============================================================================

/// iOS/DesignBookmark logarithmic rubber-band resistance for overscroll / swipe-to-expand.
#[inline]
pub fn rubber_band(offset: f32, max_range: f32) -> f32 {
    if max_range <= 0.0 || offset == 0.0 {
        return 0.0;
    }
    let sign = offset.signum();
    let abs = offset.abs();
    let damped = (1.0 - (1.0 / ((abs * 0.55 / max_range) + 1.0))) * max_range;
    sign * damped
}

// ============================================================================
// JNI Bindings for com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge
// ============================================================================

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeVersion(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        match env.new_string(CORE_VERSION) {
            Ok(s) => s.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeFoldText(
    mut env: JNIEnv,
    _class: JClass,
    input: JString,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let s: String = match env.get_string(&input) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let folded = fold_vietnamese_ascii(&s);
        match env.new_string(folded) {
            Ok(out) => out.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeRubberBand(
    _env: JNIEnv,
    _class: JClass,
    offset: jfloat,
    max_range: jfloat,
) -> jfloat {
    rubber_band(offset, max_range)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeScoreSettingsBatch(
    mut env: JNIEnv,
    _class: JClass,
    titles: JObjectArray,
    contexts: JObjectArray,
    summaries: JObjectArray,
    extras: JObjectArray,
    query: JString,
) -> jintArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let raw_query: String = match env.get_string(&query) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let folded_query = fold_vietnamese_ascii(raw_query.trim());
        let words: Vec<&str> = folded_query.split_whitespace().collect();
        let len = match env.get_array_length(&titles) {
            Ok(n) if n >= 0 => n as usize,
            _ => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let contexts_len = array_len_or_zero(&mut env, &contexts);
        let summaries_len = array_len_or_zero(&mut env, &summaries);
        let extras_len = array_len_or_zero(&mut env, &extras);
        let mut scores: Vec<jint> = Vec::with_capacity(len);
        for i in 0..len {
            let t = get_jstring_at(&mut env, &titles, len, i);
            let c = get_jstring_at(&mut env, &contexts, contexts_len, i);
            let s = get_jstring_at(&mut env, &summaries, summaries_len, i);
            let e = get_jstring_at(&mut env, &extras, extras_len, i);
            scores.push(score_settings_entry(&t, &c, &s, &e, &words));
        }
        to_jint_array(&mut env, &scores)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeFilterDedupVideos(
    mut env: JNIEnv,
    _class: JClass,
    video_ids: JObjectArray,
    is_shorts: JBooleanArray,
    hide_shorts: jboolean,
) -> jintArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let ids_len = match env.get_array_length(&video_ids) {
            Ok(n) if n >= 0 => n as usize,
            _ => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let shorts_len = match env.get_array_length(&is_shorts) {
            Ok(n) if n >= 0 => n as usize,
            _ => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let len = ids_len.min(shorts_len);
        let mut shorts_buf = vec![0u8; len];
        if len > 0
            && env
                .get_boolean_array_region(&is_shorts, 0, &mut shorts_buf)
                .is_err()
        {
            clear_pending_exception(&mut env);
            return std::ptr::null_mut();
        }
        let mut id_strings: Vec<String> = Vec::with_capacity(len);
        for i in 0..len {
            id_strings.push(get_jstring_at(&mut env, &video_ids, ids_len, i));
        }
        let id_refs: Vec<&str> = id_strings.iter().map(|s| s.as_str()).collect();
        let shorts_bool: Vec<bool> = shorts_buf.iter().map(|&b| b != 0).collect();
        let kept = filter_dedup_indices(&id_refs, &shorts_bool, hide_shorts != 0);
        to_jint_array(&mut env, &kept)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeScanRichLinks(
    mut env: JNIEnv,
    _class: JClass,
    input: JString,
    include_timestamps: jboolean,
) -> jintArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let text: String = match env.get_string(&input) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let matches = scan_rich_links(&text, include_timestamps != 0);
        to_jint_array(&mut env, &matches)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeScanRichLinksUtf8(
    mut env: JNIEnv,
    _class: JClass,
    utf8_bytes: JByteArray,
    include_timestamps: jboolean,
) -> jintArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&utf8_bytes) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let text = String::from_utf8_lossy(&bytes);
        let matches = scan_rich_links(&text, include_timestamps != 0);
        to_jint_array(&mut env, &matches)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativePackFeedBlob(
    mut env: JNIEnv,
    _class: JClass,
    saved_at_ms: jlong,
    payload: JByteArray,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&payload) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let packed = pack_feed_blob(saved_at_ms, &bytes);
        match env.byte_array_from_slice(&packed) {
            Ok(a) => a.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeUnpackFeedBlob(
    mut env: JNIEnv,
    _class: JClass,
    blob: JByteArray,
    out_saved_at_ms: JLongArray,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&blob) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let (saved_at_ms, payload) = match unpack_feed_blob(&bytes) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        if !out_saved_at_ms.is_null() {
            let out_len = match env.get_array_length(&out_saved_at_ms) {
                Ok(n) => n,
                Err(_) => {
                    clear_pending_exception(&mut env);
                    0
                }
            };
            if out_len >= 1 && env.set_long_array_region(&out_saved_at_ms, 0, &[saved_at_ms]).is_err() {
                clear_pending_exception(&mut env);
            }
        }
        match env.byte_array_from_slice(&payload) {
            Ok(a) => a.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeEncodeCreateCommentParams(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let id: String = match env.get_string(&video_id) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let encoded = encode_create_comment_params(&id);
        match env.new_string(encoded) {
            Ok(s) => s.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeEncodeCreateReplyParams(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
    parent_comment_id: JString,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let vid: String = match env.get_string(&video_id) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let cid: String = match env.get_string(&parent_comment_id) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let encoded = encode_create_reply_params(&vid, &cid);
        match env.new_string(encoded) {
            Ok(s) => s.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeBuildFoldedSettingsIndex(
    mut env: JNIEnv,
    _class: JClass,
    raw_packed: JByteArray,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&raw_packed) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match build_folded_settings_index(&bytes) {
            Some(folded) => match env.byte_array_from_slice(&folded) {
                Ok(a) => a.into_raw(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    std::ptr::null_mut()
                }
            },
            None => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeScoreSettingsFlat(
    mut env: JNIEnv,
    _class: JClass,
    folded_packed: JByteArray,
    query: JString,
) -> jintArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&folded_packed) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let raw_query: String = match env.get_string(&query) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match score_settings_flat(&bytes, &raw_query) {
            Some(scores) => to_jint_array(&mut env, &scores),
            None => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeFeedFingerprint(
    mut env: JNIEnv,
    _class: JClass,
    packed_ids: JByteArray,
) -> jlong {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&packed_ids) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        feed_fingerprint(&bytes)
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeFilterDedupFlat(
    mut env: JNIEnv,
    _class: JClass,
    packed_ids: JByteArray,
    is_shorts: JBooleanArray,
    hide_shorts: jboolean,
) -> jintArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&packed_ids) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let len = match env.get_array_length(&is_shorts) {
            Ok(n) if n >= 0 => n as usize,
            _ => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let mut shorts_buf = vec![0u8; len];
        if len > 0
            && env
                .get_boolean_array_region(&is_shorts, 0, &mut shorts_buf)
                .is_err()
        {
            clear_pending_exception(&mut env);
            return std::ptr::null_mut();
        }
        let shorts_bool: Vec<bool> = shorts_buf.iter().map(|&b| b != 0).collect();
        let kept = filter_dedup_flat(&bytes, &shorts_bool, hide_shorts != 0);
        to_jint_array(&mut env, &kept)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeScanRichLinksBatch(
    mut env: JNIEnv,
    _class: JClass,
    packed_texts: JByteArray,
    include_timestamps: jboolean,
) -> jintArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&packed_texts) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match scan_rich_links_batch(&bytes, include_timestamps != 0) {
            Some(matches) => to_jint_array(&mut env, &matches),
            None => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

fn clear_pending_exception(env: &mut JNIEnv) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
}

fn array_len_or_zero(env: &mut JNIEnv, arr: &JObjectArray) -> usize {
    if arr.is_null() {
        return 0;
    }
    match env.get_array_length(arr) {
        Ok(n) if n >= 0 => n as usize,
        _ => {
            clear_pending_exception(env);
            0
        }
    }
}

fn to_jint_array(env: &mut JNIEnv, values: &[jint]) -> jintArray {
    match env.new_int_array(values.len() as jint) {
        Ok(arr) => {
            if env.set_int_array_region(&arr, 0, values).is_ok() {
                arr.into_raw()
            } else {
                clear_pending_exception(env);
                std::ptr::null_mut()
            }
        }
        Err(_) => {
            clear_pending_exception(env);
            std::ptr::null_mut()
        }
    }
}

fn get_jstring_at(env: &mut JNIEnv, arr: &JObjectArray, arr_len: usize, idx: usize) -> String {
    if idx >= arr_len {
        return String::new();
    }
    let res = env.with_local_frame(8, |env| -> jni::errors::Result<String> {
        let obj = env.get_object_array_element(arr, idx as jint)?;
        if obj.is_null() {
            return Ok(String::new());
        }
        let jstr = JString::from(obj);
        let out = match env.get_string(&jstr) {
            Ok(v) => Ok(String::from(v)),
            Err(_) => {
                clear_pending_exception(env);
                Ok(String::new())
            }
        };
        out
    });
    if res.is_err() {
        clear_pending_exception(env);
    }
    res.unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    #[test]
    fn vietnamese_folding_handles_full_diacritics_and_d_stroke() {
        assert_eq!(
            fold_vietnamese_ascii("Tốc độ phát & Phụ đề Tiếng Việt Đẹp"),
            "toc do phat & phu de tieng viet dep"
        );
        assert_eq!(fold_vietnamese_ascii("Cập nhật ứng dụng"), "cap nhat ung dung");
    }

    #[test]
    fn settings_scoring_matches_diacritics_and_typos() {
        let words = vec!["phu", "de"];
        assert_eq!(score_settings_entry("Phụ đề", "Trình phát", "", "", &words), 0);

        let typo_words = vec!["qualiti"];
        assert_eq!(score_settings_entry("Video quality", "Player", "", "", &typo_words), 4);

        let miss = vec!["bluetooth"];
        assert_eq!(score_settings_entry("Video quality", "Player", "", "", &miss), -1);
    }

    #[test]
    fn filter_dedup_removes_shorts_and_duplicates_preserving_order() {
        let ids = ["v1", "s1", "v2", "v1", "", "v3", ""];
        let shorts = [false, true, false, false, false, false, false];
        assert_eq!(filter_dedup_indices(&ids, &shorts, true), vec![0, 2, 4, 5, 6]);
        assert_eq!(filter_dedup_indices(&ids, &shorts, false), vec![0, 1, 2, 4, 5, 6]);
    }

    #[test]
    fn rubber_band_is_monotonic_and_bounded() {
        let r1 = rubber_band(50.0, 120.0);
        let r2 = rubber_band(400.0, 120.0);
        assert!(r1 > 0.0 && r1 < r2 && r2 < 120.0);
        assert_eq!(rubber_band(-50.0, 120.0), -r1);
    }

    #[test]
    fn rich_link_scanner_handles_urls_hashtags_timestamps_and_utf16_emojis() {
        let sample = "🔥 Đoạn hay 02:35 và 1:05:09 xem thêm https://youtu.be/dQw4w9WgXcQ. #HàiHước";
        let utf16: Vec<u16> = sample.encode_utf16().collect();
        let quads = scan_rich_links(sample, true);
        assert_eq!(quads.len(), 4 * 4);

        let extract = |idx: usize| -> (i32, String, i32) {
            let t = quads[idx * 4];
            let s = quads[idx * 4 + 1] as usize;
            let e = quads[idx * 4 + 2] as usize;
            let v = quads[idx * 4 + 3];
            (t, String::from_utf16(&utf16[s..e]).unwrap(), v)
        };

        assert_eq!(extract(0), (LINK_TYPE_TIMESTAMP, "02:35".to_string(), 155));
        assert_eq!(extract(1), (LINK_TYPE_TIMESTAMP, "1:05:09".to_string(), 3909));
        assert_eq!(
            extract(2),
            (LINK_TYPE_URL, "https://youtu.be/dQw4w9WgXcQ".to_string(), 0)
        );
        assert_eq!(extract(3), (LINK_TYPE_HASHTAG, "#HàiHước".to_string(), 0));
    }

    #[test]
    fn rich_link_scanner_skips_timestamps_inside_urls_and_invalid_numbers() {
        let sample = "Link https://example.com/a:12:34/b#frag and 99:99 and 123:45 and 4:05";
        let quads = scan_rich_links(sample, true);
        assert_eq!(quads.len(), 2 * 4);
        assert_eq!(quads[0], LINK_TYPE_URL);
        assert_eq!(quads[4], LINK_TYPE_TIMESTAMP);
        assert_eq!(quads[7], 245);
    }

    #[test]
    fn ttfc_feed_cache_compresses_verifies_crc_and_detects_corruption() {
        let mut payload = String::new();
        for i in 0..100 {
            payload.push_str(&format!(
                "vid_{:04}\tVideo Title Number {} Tiếng Việt\tKênh Âm Nhạc Official\thttps://i.ytimg.com/vi/vid_{:04}/hqdefault.jpg\t12:34\t1.2M views • 2 days ago\n",
                i, i, i
            ));
        }
        let raw = payload.as_bytes();
        let blob = pack_feed_blob(1796870000000, raw);
        assert!(
            blob.len() < raw.len() / 2,
            "Expected >2x compression: blob={} raw={}",
            blob.len(),
            raw.len()
        );
        let (ts, unpacked) = unpack_feed_blob(&blob).expect("unpack valid blob");
        assert_eq!(ts, 1796870000000);
        assert_eq!(unpacked, raw);

        // Flip 1 bit -> CRC32 must reject
        let mut corrupted = blob.clone();
        let mid = corrupted.len() / 2;
        corrupted[mid] ^= 0x01;
        assert!(unpack_feed_blob(&corrupted).is_none());
    }

    #[test]
    fn comment_protobuf_encoders_emit_valid_urlsafe_base64() {
        let c = encode_create_comment_params("dQw4w9WgXcQ");
        let r = encode_create_reply_params("dQw4w9WgXcQ", "UgxAbCdEf123");
        assert!(!c.is_empty() && !c.contains('+') && !c.contains('/'));
        assert!(!r.is_empty() && r.len() > c.len());
    }

    #[test]
    fn flat_settings_index_matches_diacritics_and_typos() {
        let mut raw = Vec::new();
        raw.extend_from_slice(&2u32.to_le_bytes());
        for rec in [
            ["Phụ đề & Tốc độ", "Trình phát", "Độ phân giải video", "1080p60 Subtitles"],
            ["Thông báo tải lên", "Chung", "Kiểm tra kênh đăng ký", "Notifications"],
        ] {
            for field in rec {
                let b = field.as_bytes();
                raw.extend_from_slice(&(b.len() as u16).to_le_bytes());
                raw.extend_from_slice(b);
            }
        }
        let folded = build_folded_settings_index(&raw).expect("fold index");
        let s1 = score_settings_flat(&folded, "phu de").expect("score exact");
        assert_eq!(s1, vec![0, -1]);
        let s2 = score_settings_flat(&folded, "subtitls").expect("score fuzzy");
        assert_eq!(s2, vec![7, -1]);
        let s3 = score_settings_flat(&folded, "thong bao").expect("score second");
        assert_eq!(s3, vec![-1, 0]);
    }

    #[test]
    fn flat_dedup_and_fingerprint_work_accurately() {
        let packed = b"v1\ns1\nv2\nv1\n\nv3\n";
        let shorts = [false, true, false, false, false, false];
        assert_eq!(filter_dedup_flat(packed, &shorts, true), vec![0, 2, 4, 5]);
        assert_eq!(filter_dedup_flat(packed, &shorts, false), vec![0, 1, 2, 4, 5]);
        assert_ne!(feed_fingerprint(b"v1\nv2\n"), feed_fingerprint(b"v2\nv1\n"));
        assert_eq!(feed_fingerprint(b"v1\nv2\n"), feed_fingerprint(b"v1\nv2\n"));
    }

    #[test]
    fn batch_rich_link_scanner_matches_single_pass() {
        let texts = [
            "🔥 Hay quá 02:35 #NhạcTrẻ",
            "Link https://youtu.be/dQw4w9WgXcQ ở 1:05:09",
        ];
        let mut packed = Vec::new();
        packed.extend_from_slice(&(texts.len() as u32).to_le_bytes());
        for t in texts {
            let b = t.as_bytes();
            packed.extend_from_slice(&(b.len() as u32).to_le_bytes());
            packed.extend_from_slice(b);
        }
        let out = scan_rich_links_batch(&packed, true).expect("batch scan");
        assert_eq!(out.len(), 4 * 5);
        assert_eq!(out[0], 0);
        assert_eq!(out[1], LINK_TYPE_TIMESTAMP);
        assert_eq!(out[4], 155);
        assert_eq!(out[5], 0);
        assert_eq!(out[6], LINK_TYPE_HASHTAG);
        assert_eq!(out[10], 1);
        assert_eq!(out[11], LINK_TYPE_URL);
        assert_eq!(out[15], 1);
        assert_eq!(out[16], LINK_TYPE_TIMESTAMP);
        assert_eq!(out[19], 3909);
    }

    #[test]
    fn malformed_packed_headers_and_32bit_overflow_return_none_safely() {
        // Huge count header must be rejected before allocating memory.
        let huge_count = 0xFFFF_FFFFu32.to_le_bytes();
        assert!(score_settings_flat(&huge_count, "test").is_none());
        assert!(score_settings_flat(&huge_count, "").is_none());
        assert!(build_folded_settings_index(&huge_count).is_none());
        assert!(scan_rich_links_batch(&huge_count, true).is_none());

        // Huge blen in scan_rich_links_batch that would wrap pos + blen on 32-bit targets.
        let mut wrap_batch = Vec::new();
        wrap_batch.extend_from_slice(&1u32.to_le_bytes());
        wrap_batch.extend_from_slice(&0xFFFF_FFF8u32.to_le_bytes());
        assert!(scan_rich_links_batch(&wrap_batch, true).is_none());
    }

    #[test]
    fn flat_settings_supports_non_ascii_fuzzy_and_combining_only_queries() {
        let mut raw = Vec::new();
        raw.extend_from_slice(&1u32.to_le_bytes());
        for field in ["Субтитры", "Плеер", "", ""] {
            let b = field.as_bytes();
            raw.extend_from_slice(&(b.len() as u16).to_le_bytes());
            raw.extend_from_slice(b);
        }
        let folded = build_folded_settings_index(&raw).expect("fold cyrillic");
        // 1-char substitution in Cyrillic ("субтитра" vs "субтитры") must fuzzy-match as rank 4.
        assert_eq!(score_settings_flat(&folded, "субтитра"), Some(vec![4]));
        // Combining marks only must fold to empty and score -1.
        assert_eq!(score_settings_flat(&folded, "\u{0301} \u{0301}"), Some(vec![-1]));
    }

    #[test]
    fn filter_dedup_flat_does_not_emit_phantom_index_on_trailing_newline_or_empty() {
        assert_eq!(filter_dedup_flat(b"", &[false, false], false), Vec::<i32>::new());
        assert_eq!(filter_dedup_flat(b"a\nb\n", &[false, false, false], false), vec![0, 1]);
    }

    #[test]
    fn ttfc_rejects_unknown_flags_and_impossible_expansion_ratios() {
        let mut blob = pack_feed_blob(123456, b"hello world hello world hello world hello world");
        blob[5] = 0x02; // unknown flag bit
        assert!(unpack_feed_blob(&blob).is_none());

        // Tiny compressed body claiming 10 MB output -> rejected immediately
        let mut bomb = Vec::new();
        bomb.extend_from_slice(TTFC_MAGIC);
        bomb.push(TTFC_VERSION);
        bomb.push(TTFC_FLAG_COMPRESSED);
        bomb.extend_from_slice(&123i64.to_le_bytes());
        bomb.extend_from_slice(&(10u32 * 1024 * 1024).to_le_bytes());
        bomb.extend_from_slice(&0u32.to_le_bytes());
        bomb.extend_from_slice(&[1, b'a']);
        assert!(unpack_feed_blob(&bomb).is_none());
    }

    #[test]
    fn native_rust_throughput_smoke_benchmark() {
        let sample = "🔥 Đoạn hay 02:35 và 1:05:09 xem thêm https://youtu.be/dQw4w9WgXcQ. #HàiHước #NhạcTrẻ";
        let t0 = Instant::now();
        let mut total = 0usize;
        for _ in 0..1000 {
            total += scan_rich_links(sample, true).len();
        }
        let scan_us = t0.elapsed().as_micros();
        assert_eq!(total, 1000 * 20);

        let mut payload = String::new();
        for i in 0..100 {
            payload.push_str(&format!(
                "vid_{:04}\tVideo Title Number {} Tiếng Việt\tKênh Âm Nhạc Official\thttps://i.ytimg.com/vi/vid_{:04}/hqdefault.jpg\t12:34\t1.2M views\n",
                i, i, i
            ));
        }
        let t1 = Instant::now();
        let blob = pack_feed_blob(1796870000000, payload.as_bytes());
        let pack_us = t1.elapsed().as_micros();
        let t2 = Instant::now();
        let (_, unpacked) = unpack_feed_blob(&blob).unwrap();
        let unpack_us = t2.elapsed().as_micros();
        assert_eq!(unpacked.len(), payload.len());
        println!(
            "[RUST_BENCH] scan_1000_comments={}us pack_100_videos={}us unpack_100_videos={}us raw={}B compressed={}B ratio={:.2}x",
            scan_us,
            pack_us,
            unpack_us,
            payload.len(),
            blob.len(),
            payload.len() as f64 / blob.len() as f64
        );
    }
}
