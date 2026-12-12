//! TubeTube Kakashi Edition — Native Rust Core (`libtubetube_rust.so` v0.6.0)
//!
//! Zero-array-JNI flat-buffer + Off-Heap native memory architecture:
//! 1. Pre-folded off-heap resident Vietnamese + Latin fuzzy search index + SWAR/NEON ASCII fast-path.
//! 2. Open-addressing FNV-1a 64-bit video feed deduplication + SWR change fingerprinting.
//! 3. Single-pass zero-regex rich-text scanner with ARM64 NEON/SWAR 16-byte fast skip + YT video IDs.
//! 4. `TTFC` word-accelerated LZ + Slice-by-8 CRC32 binary cache codec + unified Arena/TTFC file I/O.
//! 5. Off-heap LZ-compressed `SectionArena`, `AvatarStore` (`TTAV` + failed ring), & `TTNS` seen-ID vault.
//! 6. Shared Zero-DOM streaming JSON scanner (`json_scan`) for InnerTube `/player`, GitHub `/releases`,
//!    offline `meta.json`, and comment/error fields + zero-regex ReleaseNotes HTML formatter.
//! 7. Native offline library scanner (`scan_offline_library`) & atomic `meta.json` writer.
//! 8. Compact YouTube InnerTube Protobuf + Base64 token encoder & tactile rubber-band physics.

pub mod github_json;
pub mod json_scan;
pub mod notif_store;
pub mod offheap;
pub mod offline_store;
pub mod player_json;
pub mod settings_index;
pub mod stream_cache;

use std::panic;

use jni::objects::{JBooleanArray, JByteArray, JClass, JIntArray, JLongArray, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jfloat, jint, jintArray, jlong, jlongArray, jstring};
use jni::JNIEnv;

pub const CORE_VERSION: &str = "tubetube-rust-0.7.0";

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
/// Uses an 8-byte SWAR fast-path for contiguous pure-ASCII runs (auto-vectorized to NEON on aarch64).
pub fn fold_vietnamese_ascii(input: &str) -> String {
    let bytes = input.as_bytes();
    let len = bytes.len();
    let mut out = Vec::with_capacity(len);
    let mut i = 0usize;

    while i < len {
        // Fast SWAR path: 8 contiguous ASCII bytes at a time without UTF-8 char decoding
        while i + 8 <= len {
            let word = u64::from_le_bytes([
                bytes[i],
                bytes[i + 1],
                bytes[i + 2],
                bytes[i + 3],
                bytes[i + 4],
                bytes[i + 5],
                bytes[i + 6],
                bytes[i + 7],
            ]);
            if (word & 0x8080_8080_8080_8080) != 0 {
                break;
            }
            for &b in &bytes[i..i + 8] {
                out.push(if b.is_ascii_uppercase() { b + 32 } else { b });
            }
            i += 8;
        }
        if i >= len {
            break;
        }
        let b = bytes[i];
        if b < 0x80 {
            out.push(if b.is_ascii_uppercase() { b + 32 } else { b });
            i += 1;
            continue;
        }
        let ch = input[i..].chars().next().unwrap();
        i += ch.len_utf8();
        let mapped = match ch {
            'đ' | 'Đ' => b'd',
            'á' | 'à' | 'ả' | 'ã' | 'ạ' | 'ă' | 'ắ' | 'ằ' | 'ẳ' | 'ẵ' | 'ặ' | 'â' | 'ấ' | 'ầ'
            | 'ẩ' | 'ẫ' | 'ậ' | 'Á' | 'À' | 'Ả' | 'Ã' | 'Ạ' | 'Ă' | 'Ắ' | 'Ằ' | 'Ẳ' | 'Ẵ'
            | 'Ặ' | 'Â' | 'Ấ' | 'Ầ' | 'Ẩ' | 'Ẫ' | 'Ậ' | 'ä' | 'Ä' | 'å' | 'Å' => b'a',
            'é' | 'è' | 'ẻ' | 'ẽ' | 'ẹ' | 'ê' | 'ế' | 'ề' | 'ể' | 'ễ' | 'ệ' | 'É' | 'È' | 'Ẻ'
            | 'Ẽ' | 'Ẹ' | 'Ê' | 'Ế' | 'Ề' | 'Ể' | 'Ễ' | 'Ệ' | 'ë' | 'Ë' => b'e',
            'í' | 'ì' | 'ỉ' | 'ĩ' | 'ị' | 'Í' | 'Ì' | 'Ỉ' | 'Ĩ' | 'Ị' | 'î' | 'Î' | 'ï' | 'Ï' => {
                b'i'
            }
            'ó' | 'ò' | 'ỏ' | 'õ' | 'ọ' | 'ô' | 'ố' | 'ồ' | 'ổ' | 'ỗ' | 'ộ' | 'ơ' | 'ớ' | 'ờ'
            | 'ở' | 'ỡ' | 'ợ' | 'Ó' | 'Ò' | 'Ỏ' | 'Õ' | 'Ọ' | 'Ô' | 'Ố' | 'Ồ' | 'Ổ' | 'Ỗ'
            | 'Ộ' | 'Ơ' | 'Ớ' | 'Ờ' | 'Ở' | 'Ỡ' | 'Ợ' | 'ö' | 'Ö' | 'ø' | 'Ø' => b'o',
            'ú' | 'ù' | 'ủ' | 'ũ' | 'ụ' | 'ư' | 'ứ' | 'ừ' | 'ử' | 'ữ' | 'ự' | 'Ú' | 'Ù' | 'Ủ'
            | 'Ũ' | 'Ụ' | 'Ư' | 'Ứ' | 'Ừ' | 'Ử' | 'Ữ' | 'Ự' | 'û' | 'Û' | 'ü' | 'Ü' => b'u',
            'ý' | 'ỳ' | 'ỷ' | 'ỹ' | 'ỵ' | 'Ý' | 'Ỳ' | 'Ỷ' | 'Ỹ' | 'Ỵ' | 'ÿ' | 'Ÿ' => b'y',
            'ñ' | 'Ñ' => b'n',
            'ç' | 'Ç' => b'c',
            // Combining diacritical marks (NFD decomposed Vietnamese text) -> skip cleanly
            '\u{0300}'..='\u{036F}' => continue,
            _ => {
                let mut enc = [0u8; 4];
                for lower in ch.to_lowercase() {
                    out.extend_from_slice(lower.encode_utf8(&mut enc).as_bytes());
                }
                continue;
            }
        };
        out.push(mapped);
    }
    // SAFETY: Every byte pushed is either valid ASCII (<0x80) or encoded from Rust `char::encode_utf8`.
    unsafe { String::from_utf8_unchecked(out) }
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
            let mut clamped = fb.len().min(u16::MAX as usize);
            while clamped > 0 && !folded.is_char_boundary(clamped) {
                clamped -= 1;
            }
            out.extend_from_slice(&(clamped as u16).to_le_bytes());
            out.extend_from_slice(&fb[..clamped]);
        }
    }
    Some(out)
}

/// Scores every entry in a pre-folded flat settings index in ONE JNI call with zero allocations.
pub fn score_settings_flat(folded_packed: &[u8], query: &str) -> Option<Vec<i32>> {
    let folded_query = fold_vietnamese_ascii(query.trim());
    score_settings_flat_with_folded(folded_packed, &folded_query)
}

pub(crate) fn score_settings_flat_with_folded(
    folded_packed: &[u8],
    folded_query: &str,
) -> Option<Vec<i32>> {
    if folded_packed.len() < 4 {
        return None;
    }
    let count = u32::from_le_bytes(folded_packed[0..4].try_into().ok()?) as usize;
    if count > (folded_packed.len() - 4) / 8 {
        return None;
    }
    let mut stack_words: [&[u8]; 8] = [&[]; 8];
    let mut heap_words: Vec<&[u8]> = Vec::new();
    let mut word_count = 0usize;
    for w in folded_query.split_whitespace() {
        let wb = w.as_bytes();
        if wb.is_empty() {
            continue;
        }
        if word_count < stack_words.len() {
            stack_words[word_count] = wb;
        } else {
            if heap_words.is_empty() {
                heap_words.extend_from_slice(&stack_words);
            }
            heap_words.push(wb);
        }
        word_count += 1;
    }
    if word_count == 0 {
        return Some(vec![-1; count]);
    }
    let words: &[&[u8]] = if heap_words.is_empty() {
        &stack_words[..word_count]
    } else {
        &heap_words
    };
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
        for &w in words {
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

/// Open-addressing hash set for pre-hashed 64-bit FNV-1a keys (eliminates SipHash overhead).
struct FastU64Set {
    slots: Vec<u64>,
    mask: usize,
    len: usize,
    has_zero: bool,
}

impl FastU64Set {
    fn with_capacity(expected: usize) -> Self {
        let cap = expected
            .saturating_mul(2)
            .max(16)
            .checked_next_power_of_two()
            .unwrap_or(1 << 20);
        Self {
            slots: vec![0u64; cap],
            mask: cap - 1,
            len: 0,
            has_zero: false,
        }
    }

    #[inline]
    fn insert(&mut self, key: u64) -> bool {
        if key == 0 {
            if self.has_zero {
                return false;
            }
            self.has_zero = true;
            return true;
        }
        if self.len.saturating_mul(2) >= self.slots.len() {
            self.grow();
        }
        let mut idx = ((key ^ (key >> 33)) as usize) & self.mask;
        loop {
            let slot = self.slots[idx];
            if slot == 0 {
                self.slots[idx] = key;
                self.len += 1;
                return true;
            }
            if slot == key {
                return false;
            }
            idx = (idx + 1) & self.mask;
        }
    }

    fn grow(&mut self) {
        let new_cap = self.slots.len().saturating_mul(2);
        let new_mask = new_cap - 1;
        let mut new_slots = vec![0u64; new_cap];
        for &key in &self.slots {
            if key != 0 {
                let mut idx = ((key ^ (key >> 33)) as usize) & new_mask;
                while new_slots[idx] != 0 {
                    idx = (idx + 1) & new_mask;
                }
                new_slots[idx] = key;
            }
        }
        self.slots = new_slots;
        self.mask = new_mask;
    }
}

/// Returns kept indices after filtering Shorts (when enabled) and deduplicating non-empty IDs.
pub fn filter_dedup_indices(ids: &[&str], shorts: &[bool], hide_shorts: bool) -> Vec<i32> {
    let len = ids.len().min(shorts.len());
    let mut seen = FastU64Set::with_capacity(len);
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
    let mut seen = FastU64Set::with_capacity(n);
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
    scan_rich_links_into(text, include_timestamps, None, &mut out);
    out
}

/// Returns true when a 16-byte slice is pure plain ASCII containing NO URL/hashtag/timestamp triggers.
/// Uses ARM64 NEON SIMD intrinsics on `aarch64` phones and SWAR bit-tests on other architectures.
#[inline]
fn is_plain_ascii_chunk16(chunk: &[u8; 16], include_timestamps: bool) -> bool {
    #[cfg(target_arch = "aarch64")]
    {
        use std::arch::aarch64::*;
        unsafe {
            let v = vld1q_u8(chunk.as_ptr());
            let non_ascii = vcgeq_u8(v, vdupq_n_u8(0x80));
            let is_h = vceqq_u8(v, vdupq_n_u8(b'h'));
            let is_hash = vceqq_u8(v, vdupq_n_u8(b'#'));
            let mut hit = vorrq_u8(non_ascii, vorrq_u8(is_h, is_hash));
            if include_timestamps {
                let ge0 = vcgeq_u8(v, vdupq_n_u8(b'0'));
                let le9 = vcleq_u8(v, vdupq_n_u8(b'9'));
                hit = vorrq_u8(hit, vandq_u8(ge0, le9));
            }
            return vmaxvq_u8(hit) == 0;
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let lo = u64::from_le_bytes(chunk[0..8].try_into().unwrap());
        let hi = u64::from_le_bytes(chunk[8..16].try_into().unwrap());
        if ((lo | hi) & 0x8080_8080_8080_8080) != 0 {
            return false;
        }
        for &b in chunk {
            if b == b'h' || b == b'#' || (include_timestamps && b.is_ascii_digit()) {
                return false;
            }
        }
        true
    }
}

/// Zero-temp-allocation rich-link scanner writing directly into `out`.
/// When `item_index` is `Some(idx)`, emits 5-int quintuples `[idx, type, start_u16, end_u16, secs]`;
/// otherwise emits 4-int quads `[type, start_u16, end_u16, secs]`.
fn scan_rich_links_into(
    text: &str,
    include_timestamps: bool,
    item_index: Option<i32>,
    out: &mut Vec<i32>,
) {
    let bytes = text.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;
    let mut utf16 = 0i32;
    let mut prev_char: Option<char> = None;

    while i < len {
        // SIMD/SWAR 16-byte fast-skip over plain ASCII prose without any entity triggers
        while i + 16 <= len {
            let chunk: &[u8; 16] = bytes[i..i + 16].try_into().unwrap();
            if !is_plain_ascii_chunk16(chunk, include_timestamps) {
                break;
            }
            prev_char = Some(chunk[15] as char);
            i += 16;
            utf16 += 16;
        }
        if i >= len {
            break;
        }
        let b = bytes[i];

        // 1) URL: http:// or https://
        if b == b'h'
            && (bytes[i..].starts_with(b"https://") || bytes[i..].starts_with(b"http://"))
        {
            let scheme_len = if bytes[i..].starts_with(b"https://") { 8 } else { 7 };
            let start_b = i;
            let start_u16 = utf16;
            let mut end_b = i + scheme_len;
            while end_b < len {
                let ub = bytes[end_b];
                if ub < 0x80 {
                    if is_url_stop(ub) {
                        break;
                    }
                    end_b += 1;
                } else {
                    let ch = text[end_b..].chars().next().unwrap();
                    if ch.is_whitespace() {
                        break;
                    }
                    end_b += ch.len_utf8();
                }
            }
            if end_b > start_b + scheme_len {
                let mut trimmed_end = end_b;
                while trimmed_end > start_b + scheme_len
                    && is_trailing_url_punct(bytes[trimmed_end - 1])
                {
                    trimmed_end -= 1;
                }
                if trimmed_end > start_b + scheme_len {
                    let matched_slice = &text[start_b..trimmed_end];
                    let matched_u16 = matched_slice.encode_utf16().count() as i32;
                    let yt_vid_u16 = extract_yt_video_id_offset_u16(matched_slice)
                        .map(|off| start_u16 + off)
                        .unwrap_or(0);
                    if let Some(idx) = item_index {
                        out.push(idx);
                    }
                    out.push(LINK_TYPE_URL);
                    out.push(start_u16);
                    out.push(start_u16 + matched_u16);
                    out.push(yt_vid_u16);

                    // Advance to trimmed_end so trailing punctuation is processed normally
                    utf16 += matched_u16;
                    prev_char = matched_slice.chars().next_back();
                    i = trimmed_end;
                    continue;
                }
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
                if let Some(idx) = item_index {
                    out.push(idx);
                }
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
                if let Some(idx) = item_index {
                    out.push(idx);
                }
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
    let mut out = Vec::with_capacity(count.min(1024).saturating_mul(10));
    let mut pos = 4usize;
    for idx in 0..count {
        let len_end = pos.checked_add(4)?;
        let len_slice = packed.get(pos..len_end)?;
        let blen = u32::from_le_bytes(len_slice.try_into().ok()?) as usize;
        pos = len_end;
        let text_end = pos.checked_add(blen)?;
        let text_bytes = packed.get(pos..text_end)?;
        pos = text_end;
        let text = String::from_utf8_lossy(text_bytes);
        scan_rich_links_into(&text, include_timestamps, Some(idx as i32), &mut out);
    }
    Some(out)
}

/// If `url` is a YouTube video watch/short URL (`youtube.com/watch?...v=<11>` or `youtu.be/<11>`),
/// returns the UTF-16 offset (relative to `url` start) of the 11-character video ID.
#[inline]
fn extract_yt_video_id_offset_u16(url: &str) -> Option<i32> {
    let bytes = url.as_bytes();
    let mut pos = if bytes.starts_with(b"https://") {
        8
    } else if bytes.starts_with(b"http://") {
        7
    } else {
        return None;
    };
    if bytes[pos..].starts_with(b"www.") {
        pos += 4;
    } else if bytes[pos..].starts_with(b"m.") {
        pos += 2;
    }
    let vid_byte_off = if bytes[pos..].starts_with(b"youtu.be/") {
        pos + 9
    } else if bytes[pos..].starts_with(b"youtube.com/watch?") {
        let mut q = pos + 18;
        let mut found = None;
        while q < bytes.len() {
            if bytes[q..].starts_with(b"v=") {
                found = Some(q + 2);
                break;
            }
            match bytes[q..].iter().position(|&b| b == b'&') {
                Some(rel) => q += rel + 1,
                None => break,
            }
        }
        found?
    } else {
        return None;
    };
    if vid_byte_off + 11 > bytes.len() {
        return None;
    }
    let id_slice = &bytes[vid_byte_off..vid_byte_off + 11];
    if !id_slice
        .iter()
        .all(|&c| c.is_ascii_alphanumeric() || c == b'_' || c == b'-')
    {
        return None;
    }
    Some(url[..vid_byte_off].encode_utf16().count() as i32)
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
// 4. TTFC Binary Cache Codec: Slice-by-8 IEEE CRC32 + Word-Accelerated LZ
// ============================================================================

/// Compile-time generated Slice-by-8 lookup tables for IEEE 802.3 CRC32 (polynomial 0xEDB8_8320).
const CRC32_TABLES: [[u32; 256]; 8] = {
    let mut tables = [[0u32; 256]; 8];
    let mut i = 0usize;
    while i < 256 {
        let mut c = i as u32;
        let mut b = 0;
        while b < 8 {
            c = if (c & 1) != 0 {
                (c >> 1) ^ 0xEDB8_8320
            } else {
                c >> 1
            };
            b += 1;
        }
        tables[0][i] = c;
        i += 1;
    }
    let mut t = 1usize;
    while t < 8 {
        let mut j = 0usize;
        while j < 256 {
            let prev = tables[t - 1][j];
            tables[t][j] = (prev >> 8) ^ tables[0][(prev & 0xFF) as usize];
            j += 1;
        }
        t += 1;
    }
    tables
};

/// IEEE 802.3 CRC32 using Slice-by-8 (8 bytes per loop iteration; 8-12x faster than bit-by-bit).
pub fn crc32_ieee(data: &[u8]) -> u32 {
    let mut crc: u32 = 0xFFFF_FFFF;
    let mut chunks = data.chunks_exact(8);
    for chunk in &mut chunks {
        let lo = u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]) ^ crc;
        let hi = u32::from_le_bytes([chunk[4], chunk[5], chunk[6], chunk[7]]);
        crc = CRC32_TABLES[7][(lo & 0xFF) as usize]
            ^ CRC32_TABLES[6][((lo >> 8) & 0xFF) as usize]
            ^ CRC32_TABLES[5][((lo >> 16) & 0xFF) as usize]
            ^ CRC32_TABLES[4][((lo >> 24) & 0xFF) as usize]
            ^ CRC32_TABLES[3][(hi & 0xFF) as usize]
            ^ CRC32_TABLES[2][((hi >> 8) & 0xFF) as usize]
            ^ CRC32_TABLES[1][((hi >> 16) & 0xFF) as usize]
            ^ CRC32_TABLES[0][((hi >> 24) & 0xFF) as usize];
    }
    for &byte in chunks.remainder() {
        crc = (crc >> 8) ^ CRC32_TABLES[0][((crc ^ byte as u32) & 0xFF) as usize];
    }
    !crc
}

/// Fast LZ-style block compressor tuned for repetitive binary/JSON/thumbnail-URL payloads.
/// Token stream (100% wire-compatible with TTFC v1):
/// - Literal run: `[0b0LLLLLLL]` (1..127 literals) followed by L raw bytes
/// - Backref match: `[0b1MMM_MMMM]` (match_len = 4..131, stored as len-4 in 7 bits) + `u16 LE distance` (1..65535)
pub fn lz_compress(input: &[u8]) -> Vec<u8> {
    let n = input.len();
    if n < 16 {
        let mut out = Vec::with_capacity(n + 2);
        emit_literals(&mut out, input);
        return out;
    }

    const HASH_BITS: usize = 13;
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
            // 8-byte word match extension for fast repetitive URL/prefix runs
            while mlen + 8 <= max_mlen {
                let a = u64::from_le_bytes(
                    input[candidate + mlen..candidate + mlen + 8]
                        .try_into()
                        .unwrap(),
                );
                let b = u64::from_le_bytes(input[ip + mlen..ip + mlen + 8].try_into().unwrap());
                let diff = a ^ b;
                if diff == 0 {
                    mlen += 8;
                } else {
                    mlen += (diff.trailing_zeros() as usize) >> 3;
                    break;
                }
            }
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
            if dist >= mlen {
                out.extend_from_within(start..start + mlen);
            } else {
                for k in 0..mlen {
                    let b = out[start + k];
                    out.push(b);
                }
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

// ============================================================================
// v0.5.0 JNI Exports: Off-Heap SectionArena, AvatarStore, Direct TTFC I/O, JSON
// ============================================================================

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSectionArenaPut(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
    raw_payload: JByteArray,
    fingerprint: jlong,
    saved_at_ms: jlong,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let k: String = match env.get_string(&key) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        let bytes = match env.convert_byte_array(&raw_payload) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        if offheap::section_arena_put(k, &bytes, fingerprint, saved_at_ms) {
            1
        } else {
            0
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSectionArenaGet(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
    out_meta: JLongArray,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let k: String = match env.get_string(&key) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let (fp, ts, raw) = match offheap::section_arena_get(&k) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        if !out_meta.is_null() {
            if let Ok(n) = env.get_array_length(&out_meta) {
                if n >= 2 && env.set_long_array_region(&out_meta, 0, &[fp, ts]).is_err() {
                    clear_pending_exception(&mut env);
                }
            }
        }
        match env.byte_array_from_slice(&raw) {
            Ok(arr) => arr.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSectionArenaPeekMeta(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
    out_meta: JLongArray,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let k: String = match env.get_string(&key) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        let (fp, ts) = match offheap::section_arena_peek_meta(&k) {
            Some(v) => v,
            None => return 0,
        };
        if !out_meta.is_null() {
            if let Ok(n) = env.get_array_length(&out_meta) {
                if n >= 2 && env.set_long_array_region(&out_meta, 0, &[fp, ts]).is_err() {
                    clear_pending_exception(&mut env);
                }
            }
        }
        1
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSectionArenaInvalidate(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
) {
    let _ = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        if let Ok(k) = env.get_string(&key) {
            let ks: String = k.into();
            offheap::section_arena_invalidate(&ks);
        } else {
            clear_pending_exception(&mut env);
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSectionArenaClear(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = panic::catch_unwind(offheap::section_arena_clear);
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSectionArenaTrim(
    _env: JNIEnv,
    _class: JClass,
    target_max_bytes: jint,
) {
    let _ = panic::catch_unwind(|| {
        offheap::section_arena_trim(target_max_bytes.max(0) as usize);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSectionArenaStats(
    mut env: JNIEnv,
    _class: JClass,
) -> jlongArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let stats = offheap::section_arena_stats();
        to_jlong_array(&mut env, &stats)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeAvatarLoadFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jint {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        offheap::avatar_load_file(&p)
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeAvatarGet(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let k: String = match env.get_string(&key) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match offheap::avatar_get(&k) {
            Some(url) => match env.new_string(&url) {
                Ok(s) => s.into_raw(),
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
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeAvatarPut(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
    url: JString,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let k: String = match env.get_string(&key) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        let u: String = match env.get_string(&url) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        if offheap::avatar_put(&k, &u) { 1 } else { 0 }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeAvatarFlushFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        if offheap::avatar_flush_file(&p) { 1 } else { 0 }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeAvatarTrim(
    _env: JNIEnv,
    _class: JClass,
    max_entries: jint,
) {
    let _ = panic::catch_unwind(|| {
        offheap::avatar_trim(max_entries.max(0) as usize);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeAvatarStats(
    mut env: JNIEnv,
    _class: JClass,
) -> jlongArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let stats = offheap::avatar_stats();
        to_jlong_array(&mut env, &stats)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSaveTtfcFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    saved_at_ms: jlong,
    payload: JByteArray,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        let bytes = match env.convert_byte_array(&payload) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        if offheap::save_ttfc_file(&p, saved_at_ms, &bytes) { 1 } else { 0 }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeLoadTtfcFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    out_saved_at_ms: JLongArray,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let (ts, raw) = match offheap::load_ttfc_file(&p) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        if !out_saved_at_ms.is_null() {
            if let Ok(n) = env.get_array_length(&out_saved_at_ms) {
                if n >= 1 && env.set_long_array_region(&out_saved_at_ms, 0, &[ts]).is_err() {
                    clear_pending_exception(&mut env);
                }
            }
        }
        match env.byte_array_from_slice(&raw) {
            Ok(arr) => arr.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeParseOfflinePlayerJson(
    mut env: JNIEnv,
    _class: JClass,
    utf8_json: JByteArray,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&utf8_json) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match player_json::parse_offline_player_json(&bytes) {
            Some(flat) => match env.byte_array_from_slice(&flat) {
                Ok(arr) => arr.into_raw(),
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

// ============================================================================
// v0.6.0 JNI Bindings: Unified Off-Heap TTFC, Avatar Negative-Cache,
// GitHub Releases JSON, ReleaseNotes HTML, Comment JSON, Offline Store,
// Notification Vault (`TTNS`), and Resident Settings Search Index
// ============================================================================

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSectionArenaPutAndSaveTtfc(
    mut env: JNIEnv,
    _class: JClass,
    arena_key: JString,
    ttfc_path: JString,
    raw_payload: JByteArray,
    fingerprint: jlong,
    saved_at_ms: jlong,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let ak: String = if arena_key.is_null() {
            String::new()
        } else {
            match env.get_string(&arena_key) {
                Ok(v) => v.into(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    return 0;
                }
            }
        };
        let tp: String = if ttfc_path.is_null() {
            String::new()
        } else {
            match env.get_string(&ttfc_path) {
                Ok(v) => v.into(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    return 0;
                }
            }
        };
        let bytes = match env.convert_byte_array(&raw_payload) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        if offheap::section_arena_put_and_save_ttfc(&ak, &tp, &bytes, fingerprint, saved_at_ms) {
            1
        } else {
            0
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSectionArenaLoadFromTtfc(
    mut env: JNIEnv,
    _class: JClass,
    arena_key: JString,
    ttfc_path: JString,
    fingerprint: jlong,
    out_saved_at_ms: JLongArray,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let ak: String = if arena_key.is_null() {
            String::new()
        } else {
            match env.get_string(&arena_key) {
                Ok(v) => v.into(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    return std::ptr::null_mut();
                }
            }
        };
        let tp: String = match env.get_string(&ttfc_path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let (ts, raw) = match offheap::section_arena_load_from_ttfc(&ak, &tp, fingerprint) {
            Some(v) => v,
            None => return std::ptr::null_mut(),
        };
        if !out_saved_at_ms.is_null() {
            if let Ok(n) = env.get_array_length(&out_saved_at_ms) {
                if n >= 1 && env.set_long_array_region(&out_saved_at_ms, 0, &[ts]).is_err() {
                    clear_pending_exception(&mut env);
                }
            }
        }
        match env.byte_array_from_slice(&raw) {
            Ok(arr) => arr.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeAvatarLookup(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let k: String = match env.get_string(&key) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match offheap::avatar_lookup(&k) {
            offheap::AvatarLookup::Hit(url) => match env.new_string(&url) {
                Ok(s) => s.into_raw(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    std::ptr::null_mut()
                }
            },
            // Empty string sentinel distinguishes known-failed from cache miss (null).
            offheap::AvatarLookup::Failed => match env.new_string("") {
                Ok(s) => s.into_raw(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    std::ptr::null_mut()
                }
            },
            offheap::AvatarLookup::Miss => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeAvatarMarkFailed(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
) {
    let _ = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        if let Ok(k) = env.get_string(&key) {
            let ks: String = k.into();
            offheap::avatar_mark_failed(&ks);
        } else {
            clear_pending_exception(&mut env);
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeParseGithubReleasesJson(
    mut env: JNIEnv,
    _class: JClass,
    utf8_json: JByteArray,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&utf8_json) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let flat = github_json::parse_github_releases_json(&bytes);
        if flat.is_empty() {
            return std::ptr::null_mut();
        }
        match env.byte_array_from_slice(&flat) {
            Ok(arr) => arr.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeFormatReleaseNotesHtml(
    mut env: JNIEnv,
    _class: JClass,
    body: JString,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let b: String = match env.get_string(&body) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match github_json::format_release_notes_html(&b) {
            Some(html) => match env.new_string(&html) {
                Ok(s) => s.into_raw(),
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
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeExtractJsonStringField(
    mut env: JNIEnv,
    _class: JClass,
    utf8_json: JByteArray,
    key: JString,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&utf8_json) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let k: String = match env.get_string(&key) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match json_scan::extract_json_string_field(&bytes, &k) {
            Some(val) => match env.new_string(&val) {
                Ok(s) => s.into_raw(),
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
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeExtractJsonErrorMessage(
    mut env: JNIEnv,
    _class: JClass,
    utf8_json: JByteArray,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&utf8_json) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match json_scan::extract_json_error_message(&bytes) {
            Some(val) => match env.new_string(&val) {
                Ok(s) => s.into_raw(),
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
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeScanOfflineLibrary(
    mut env: JNIEnv,
    _class: JClass,
    root_path: JString,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&root_path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let flat = offline_store::scan_offline_library(&p);
        match env.byte_array_from_slice(&flat) {
            Ok(arr) => arr.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeReadSavedVideoFile(
    mut env: JNIEnv,
    _class: JClass,
    meta_path: JString,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&meta_path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match offline_store::read_saved_video_file(&p) {
            Some(flat) => match env.byte_array_from_slice(&flat) {
                Ok(arr) => arr.into_raw(),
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
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeWriteSavedVideoAtomic(
    mut env: JNIEnv,
    _class: JClass,
    meta_path: JString,
    flat_record: JByteArray,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&meta_path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        let bytes = match env.convert_byte_array(&flat_record) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        if offline_store::write_saved_video_atomic(&p, &bytes) { 1 } else { 0 }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeTtfcHasRecords(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        if notif_store::ttfc_has_records(&p) { 1 } else { 0 }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeNotifSeenLoad(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jbyteArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let raw = notif_store::notif_seen_load(&p);
        match env.byte_array_from_slice(&raw) {
            Ok(arr) => arr.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeNotifSeenSave(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    freshest: JByteArray,
    older: JByteArray,
    max_seen: jint,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        let f_bytes = if freshest.is_null() {
            Vec::new()
        } else {
            match env.convert_byte_array(&freshest) {
                Ok(v) => v,
                Err(_) => {
                    clear_pending_exception(&mut env);
                    return 0;
                }
            }
        };
        let o_bytes = if older.is_null() {
            Vec::new()
        } else {
            match env.convert_byte_array(&older) {
                Ok(v) => v,
                Err(_) => {
                    clear_pending_exception(&mut env);
                    return 0;
                }
            }
        };
        if notif_store::notif_seen_save(&p, &f_bytes, &o_bytes, max_seen.max(1) as usize) {
            1
        } else {
            0
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeNotifSeenClear(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        if notif_store::notif_seen_clear(&p) { 1 } else { 0 }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSettingsIndexBuild(
    mut env: JNIEnv,
    _class: JClass,
    raw_packed: JByteArray,
    dedup_key_ids: JIntArray,
    unique_key_count: jint,
) -> jboolean {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let raw = match env.convert_byte_array(&raw_packed) {
            Ok(v) => v,
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        let len = match env.get_array_length(&dedup_key_ids) {
            Ok(n) if n >= 0 => n as usize,
            _ => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        let mut kids = vec![0i32; len];
        if len > 0 && env.get_int_array_region(&dedup_key_ids, 0, &mut kids).is_err() {
            clear_pending_exception(&mut env);
            return 0;
        }
        if settings_index::settings_index_build(&raw, &kids, unique_key_count.max(1) as usize) {
            1
        } else {
            0
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSettingsIndexQuery(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
    max_results: jint,
) -> jintArray {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let q: String = match env.get_string(&query) {
            Ok(v) => v.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        match settings_index::settings_index_query(&q, max_results.max(0) as usize) {
            Some(indices) => to_jint_array(&mut env, &indices),
            None => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeSettingsIndexClear(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = panic::catch_unwind(settings_index::settings_index_clear);
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeParseStreamUrl(
    mut env: JNIEnv,
    _class: JClass,
    uri: JString,
) -> jlongArray {
    if uri.is_null() {
        return std::ptr::null_mut();
    }
    let res = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let u: String = match env.get_string(&uri) {
            Ok(s) => s.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let p = stream_cache::parse_videoplayback_url(&u);
        let arr = [
            if p.is_cacheable_vod { 1i64 } else { 0i64 },
            p.itag as i64,
            p.clen,
            p.dur_ms,
            if p.is_audio { 1i64 } else { 0i64 },
        ];
        to_jlong_array(&mut env, &arr)
    }));
    res.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeCanonicalStreamCacheKey(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
    uri: JString,
) -> jstring {
    let res = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let vid: String = if video_id.is_null() {
            String::new()
        } else {
            match env.get_string(&video_id) {
                Ok(s) => s.into(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    return std::ptr::null_mut();
                }
            }
        };
        let u: String = if uri.is_null() {
            String::new()
        } else {
            match env.get_string(&uri) {
                Ok(s) => s.into(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    return std::ptr::null_mut();
                }
            }
        };
        let key = stream_cache::canonical_cache_key(&vid, &u);
        match env.new_string(key) {
            Ok(s) => s.into_raw(),
            Err(_) => {
                clear_pending_exception(&mut env);
                std::ptr::null_mut()
            }
        }
    }));
    res.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeStreamCacheBeginVideo(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
) -> jlong {
    let res = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let vid: String = if video_id.is_null() {
            String::new()
        } else {
            match env.get_string(&video_id) {
                Ok(s) => s.into(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    return 0;
                }
            }
        };
        stream_cache::begin_video(&vid)
    }));
    res.unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeStreamCacheClear(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    panic::catch_unwind(stream_cache::clear_tracker).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeStreamCacheRecordSpan(
    _env: JNIEnv,
    _class: JClass,
    generation: jlong,
    is_audio: jboolean,
    itag: jint,
    start: jlong,
    end: jlong,
    clen: jlong,
    dur_ms: jlong,
) -> jlong {
    if start < 0 || end <= start {
        return -1;
    }
    let res = panic::catch_unwind(|| {
        stream_cache::record_span(
            generation,
            is_audio != 0,
            itag,
            start as u64,
            end as u64,
            clen.max(0) as u64,
            dur_ms.max(0) as u64,
        )
    });
    res.unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeStreamCacheRemoveSpan(
    _env: JNIEnv,
    _class: JClass,
    generation: jlong,
    is_audio: jboolean,
    itag: jint,
    start: jlong,
    end: jlong,
) -> jlong {
    if start < 0 || end <= start {
        return -1;
    }
    let res = panic::catch_unwind(|| {
        stream_cache::remove_span(generation, is_audio != 0, itag, start as u64, end as u64)
    });
    res.unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeStreamCacheIngestSidx(
    mut env: JNIEnv,
    _class: JClass,
    generation: jlong,
    is_audio: jboolean,
    itag: jint,
    base_offset: jlong,
    bytes: JByteArray,
) -> jint {
    if base_offset < 0 || bytes.is_null() {
        return 0;
    }
    let res = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let buf = match env.convert_byte_array(&bytes) {
            Ok(b) => b,
            Err(_) => {
                clear_pending_exception(&mut env);
                return 0;
            }
        };
        stream_cache::ingest_sidx(generation, is_audio != 0, itag, base_offset as u64, &buf)
    }));
    res.unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeStreamCachePlanPrefetch(
    mut env: JNIEnv,
    _class: JClass,
    generation: jlong,
    is_audio: jboolean,
    itag: jint,
    cursor_byte: jlong,
    max_ahead_bytes: jlong,
    chunk_bytes: jlong,
    total_budget_bytes: jlong,
) -> jlongArray {
    let res = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let plan = if cursor_byte < 0 || max_ahead_bytes <= 0 || chunk_bytes <= 0 || total_budget_bytes <= 0 {
            [-1i64, 0i64]
        } else {
            stream_cache::plan_next_prefetch(
                generation,
                is_audio != 0,
                itag,
                cursor_byte as u64,
                max_ahead_bytes as u64,
                chunk_bytes as u64,
                total_budget_bytes as u64,
            )
        };
        to_jlong_array(&mut env, &plan)
    }));
    res.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeStreamCacheDiskBufferedMs(
    _env: JNIEnv,
    _class: JClass,
    generation: jlong,
    exo_pos_ms: jlong,
    exo_buffered_ms: jlong,
    duration_ms: jlong,
    exo_video_byte_end: jlong,
) -> jlong {
    let res = panic::catch_unwind(|| {
        stream_cache::compute_disk_buffered_ms(
            generation,
            exo_pos_ms,
            exo_buffered_ms,
            duration_ms,
            exo_video_byte_end,
        )
    });
    res.unwrap_or(exo_buffered_ms.max(exo_pos_ms).max(0))
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeStreamCacheStats(
    mut env: JNIEnv,
    _class: JClass,
    generation: jlong,
    exo_video_byte_end: jlong,
) -> jlongArray {
    let res = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let stats = stream_cache::tracker_stats(generation, exo_video_byte_end);
        to_jlong_array(&mut env, &stats)
    }));
    res.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativeScanUmpFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    expected_itag: jint,
) -> jlongArray {
    if path.is_null() {
        return std::ptr::null_mut();
    }
    let res = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(s) => s.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let meta = stream_cache::scan_ump_file(&p, expected_itag);
        to_jlong_array(&mut env, &meta)
    }));
    res.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativePlanUmpSeekRanges(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    expected_itag: jint,
    target_time_ms: jlong,
    min_seq: jlong,
) -> jlongArray {
    if path.is_null() {
        return std::ptr::null_mut();
    }
    let res = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(s) => s.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let ranges = stream_cache::plan_ump_slice_ranges(&p, expected_itag, target_time_ms, min_seq);
        to_jlong_array(&mut env, &ranges)
    }));
    res.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_liskovsoft_smartyoutubetv2_mobile_nativecore_TubeTubeRustBridge_nativePlanUmpWindowRanges(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    expected_itag: jint,
    target_time_ms: jlong,
    min_seq: jlong,
    max_window_ms: jlong,
) -> jlongArray {
    if path.is_null() {
        return std::ptr::null_mut();
    }
    let res = panic::catch_unwind(panic::AssertUnwindSafe(|| {
        let p: String = match env.get_string(&path) {
            Ok(s) => s.into(),
            Err(_) => {
                clear_pending_exception(&mut env);
                return std::ptr::null_mut();
            }
        };
        let ranges = stream_cache::plan_ump_window_ranges(
            &p,
            expected_itag,
            target_time_ms,
            min_seq,
            max_window_ms,
        );
        to_jlong_array(&mut env, &ranges)
    }));
    res.unwrap_or(std::ptr::null_mut())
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

fn to_jlong_array(env: &mut JNIEnv, values: &[jlong]) -> jlongArray {
    match env.new_long_array(values.len() as jint) {
        Ok(arr) => {
            if env.set_long_array_region(&arr, 0, values).is_ok() {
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
        let (t2, u2, vid_off) = extract(2);
        assert_eq!(t2, LINK_TYPE_URL);
        assert_eq!(u2, "https://youtu.be/dQw4w9WgXcQ");
        assert_eq!(
            String::from_utf16(&utf16[vid_off as usize..vid_off as usize + 11]).unwrap(),
            "dQw4w9WgXcQ"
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
    fn slice_by_8_crc32_matches_ieee_standard_and_reference_across_lengths() {
        assert_eq!(crc32_ieee(b""), 0x0000_0000);
        assert_eq!(crc32_ieee(b"123456789"), 0xCBF4_3926);
        fn ref_crc32(data: &[u8]) -> u32 {
            let mut crc = 0xFFFF_FFFFu32;
            for &b in data {
                crc ^= b as u32;
                for _ in 0..8 {
                    let mask = (crc & 1).wrapping_neg();
                    crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
                }
            }
            !crc
        }
        let buf: Vec<u8> = (0..137u8).map(|i| i.wrapping_mul(37).wrapping_add(13)).collect();
        for len in 0..=buf.len() {
            assert_eq!(crc32_ieee(&buf[..len]), ref_crc32(&buf[..len]), "mismatch at len={}", len);
        }
    }

    #[test]
    fn lz_handles_overlapping_and_non_overlapping_matches_accurately() {
        // Overlapping RLE-like runs (dist < mlen) + non-overlapping long URL repeats (dist >= mlen)
        let mut data = Vec::new();
        data.extend_from_slice(&[b'A'; 300]);
        for i in 0..20 {
            data.extend_from_slice(format!("https://i.ytimg.com/vi/abc{:03}/hqdefault.jpg|", i).as_bytes());
        }
        data.extend_from_slice(&b"xyz".repeat(80));
        let comp = lz_compress(&data);
        assert!(comp.len() < data.len() / 2);
        let decomp = lz_decompress(&comp, data.len()).expect("decompress");
        assert_eq!(decomp, data);
    }

    #[test]
    fn rich_link_scanner_rejects_bare_scheme_and_stops_on_unicode_whitespace() {
        // Bare scheme followed only by punctuation must NOT emit a URL.
        assert!(scan_rich_links("Look at https://... or http://!?", true).is_empty());

        // NBSP (\u00A0) and ideographic space (\u3000) must stop URLs cleanly.
        let s = "https://youtu.be/abc\u{00A0}next\u{3000}https://example.org/x";
        let utf16: Vec<u16> = s.encode_utf16().collect();
        let quads = scan_rich_links(s, false);
        assert_eq!(quads.len(), 2 * 4);
        assert_eq!(
            String::from_utf16(&utf16[quads[1] as usize..quads[2] as usize]).unwrap(),
            "https://youtu.be/abc"
        );
        assert_eq!(
            String::from_utf16(&utf16[quads[5] as usize..quads[6] as usize]).unwrap(),
            "https://example.org/x"
        );
    }

    #[test]
    fn native_rust_throughput_smoke_benchmark() {
        use std::hint::black_box;

        fn median_us<F: FnMut()>(warmup: usize, rounds: usize, mut f: F) -> f64 {
            for _ in 0..warmup {
                f();
            }
            let mut samples = Vec::with_capacity(rounds);
            for _ in 0..rounds {
                let t = Instant::now();
                f();
                samples.push(t.elapsed().as_nanos() as f64 / 1000.0);
            }
            samples.sort_by(|a, b| a.partial_cmp(b).unwrap());
            samples[rounds / 2]
        }

        // 1) Realistic 9-shelf / 144-video feed payload (~24 KB)
        let mut payload = String::with_capacity(26 * 1024);
        for i in 0..144 {
            payload.push_str(&format!(
                "{}\tHome Shelf {}\tvid_{:04}\tVideo Âm Nhạc Việt Nam Số {} Official MV\tKênh Âm Nhạc {}\t1.2M views • 2 days ago\thttps://i.ytimg.com/vi/vid_{:04}/hqdefault.jpg\t12:34\tUCchan{:03}\t42\t0\n",
                i / 16, i / 16, i, i, i % 12, i, i % 12
            ));
        }
        let raw = payload.as_bytes();
        let crc_us = median_us(5, 11, || {
            black_box(crc32_ieee(black_box(raw)));
        });
        let comp = lz_compress(raw);
        let lz_comp_us = median_us(3, 9, || {
            black_box(lz_compress(black_box(raw)));
        });
        let lz_decomp_us = median_us(5, 11, || {
            let d = lz_decompress(black_box(&comp), raw.len()).unwrap();
            black_box(d);
        });
        let blob = pack_feed_blob(1796870000000, raw);
        let pack_us = median_us(3, 9, || {
            black_box(pack_feed_blob(1796870000000, black_box(raw)));
        });
        let unpack_us = median_us(5, 11, || {
            let (_, u) = unpack_feed_blob(black_box(&blob)).unwrap();
            black_box(u);
        });

        // 2) Batch rich-links 500 comments
        let sample = "🔥 Đoạn hay 02:35 và 1:05:09 xem thêm https://youtu.be/dQw4w9WgXcQ. #HàiHước #NhạcTrẻ";
        let mut packed_comments = Vec::with_capacity(500 * (sample.len() + 4) + 4);
        packed_comments.extend_from_slice(&500u32.to_le_bytes());
        for _ in 0..500 {
            packed_comments.extend_from_slice(&(sample.len() as u32).to_le_bytes());
            packed_comments.extend_from_slice(sample.as_bytes());
        }
        let batch_scan_us = median_us(3, 9, || {
            let r = scan_rich_links_batch(black_box(&packed_comments), true).unwrap();
            assert_eq!(r.len(), 500 * 5 * 5);
            black_box(r);
        });

        // 3) Vietnamese fuzzy settings search 180 items x 20 queries
        let mut raw_settings = Vec::with_capacity(180 * 120);
        raw_settings.extend_from_slice(&180u32.to_le_bytes());
        for i in 0..180 {
            let title = if i % 5 == 0 {
                format!("Phụ đề & Tốc độ phát video {}", i)
            } else {
                format!("Cài đặt chất lượng âm thanh {}", i)
            };
            let rec = [
                title.as_str(),
                "Trình phát video",
                "Tùy chỉnh hiển thị độ phân giải và bộ đệm mạng",
                "1080p60 4K HDR Subtitles Speed",
            ];
            for field in rec {
                let fb = field.as_bytes();
                raw_settings.extend_from_slice(&(fb.len() as u16).to_le_bytes());
                raw_settings.extend_from_slice(fb);
            }
        }
        let folded = build_folded_settings_index(&raw_settings).unwrap();
        let search_us = median_us(3, 9, || {
            let mut acc = 0usize;
            for _ in 0..20 {
                acc += score_settings_flat(black_box(&folded), "phu de subtitls").unwrap().len();
            }
            black_box(acc);
        });

        // 4) Open-addressing dedup 500 x 10 + FNV-1a fingerprint
        let mut ids_buf = Vec::with_capacity(500 * 12);
        let mut shorts = Vec::with_capacity(500);
        for i in 0..500 {
            ids_buf.extend_from_slice(format!("dQw4w9Wg{:03}\n", i % 380).as_bytes());
            shorts.push(i % 7 == 0);
        }
        let dedup_us = median_us(3, 9, || {
            let mut acc = 0usize;
            for _ in 0..10 {
                acc += filter_dedup_flat(black_box(&ids_buf), black_box(&shorts), true).len();
            }
            black_box(acc);
        });
        let fp_us = median_us(5, 11, || {
            black_box(feed_fingerprint(black_box(raw)));
        });

        let mb = raw.len() as f64 / (1024.0 * 1024.0);
        println!(
            "RUST_BENCH_CSV,crc32_ieee,{:.2},{:.1}MB/s,raw={}B",
            crc_us,
            mb / (crc_us / 1_000_000.0),
            raw.len()
        );
        println!(
            "RUST_BENCH_CSV,lz_compress,{:.2},{:.1}MB/s,comp={}B,ratio={:.2}x",
            lz_comp_us,
            mb / (lz_comp_us / 1_000_000.0),
            comp.len(),
            raw.len() as f64 / comp.len() as f64
        );
        println!(
            "RUST_BENCH_CSV,lz_decompress,{:.2},{:.1}MB/s,raw={}B",
            lz_decomp_us,
            mb / (lz_decomp_us / 1_000_000.0),
            raw.len()
        );
        println!(
            "RUST_BENCH_CSV,ttfc_pack_144v,{:.2},blob={}B,ratio={:.2}x",
            pack_us,
            blob.len(),
            raw.len() as f64 / blob.len() as f64
        );
        println!("RUST_BENCH_CSV,ttfc_unpack_144v,{:.2},raw={}B", unpack_us, raw.len());
        println!("RUST_BENCH_CSV,scan_rich_batch_500,{:.2},matches=2500", batch_scan_us);
        println!("RUST_BENCH_CSV,score_settings_180x20,{:.2},queries=20", search_us);
        println!("RUST_BENCH_CSV,filter_dedup_500x10,{:.2},passes=10", dedup_us);
        println!(
            "RUST_BENCH_CSV,feed_fingerprint,{:.2},{:.1}MB/s",
            fp_us,
            mb / (fp_us / 1_000_000.0)
        );

        // 5) v0.5.0 Off-Heap SectionArena put + get (144-video payload)
        let mut arena = offheap::SectionArena::new(16, 2 * 1024 * 1024);
        let arena_put_us = median_us(3, 9, || {
            assert!(arena.put("guest:home".to_string(), black_box(raw), 42, 1796870000000));
        });
        let arena_get_us = median_us(5, 11, || {
            let (_, _, out) = arena.get("guest:home").unwrap();
            assert_eq!(out.len(), raw.len());
            black_box(out);
        });
        let st = arena.stats();
        println!(
            "RUST_BENCH_CSV,section_arena_put,{:.2},comp={}B,raw={}B,ratio={:.2}x",
            arena_put_us,
            st[1],
            st[2],
            st[2] as f64 / st[1].max(1) as f64
        );
        println!("RUST_BENCH_CSV,section_arena_get,{:.2},raw={}B", arena_get_us, raw.len());

        // 6) v0.5.0 Zero-DOM Streaming InnerTube /player JSON parser (~180 KB realistic payload)
        let mut big_json = String::with_capacity(200 * 1024);
        big_json.push_str(r#"{"responseContext":{"serviceTrackingParams":["#);
        for i in 0..800 {
            if i > 0 { big_json.push(','); }
            big_json.push_str(&format!(
                r#"{{"service":"GFEEDBACK","params":[{{"key":"logged_in","value":"{}"}},{{"key":"e","value":"2400{},51234567,98765432"}}]}}"#,
                i % 2, i
            ));
        }
        big_json.push_str(r#"]},"playabilityStatus":{"status":"OK","reason":""},"videoDetails":{"videoId":"dQw4w9WgXcQ","title":"Nh\u1ea1c Vi\u1ec7t \uD83D\uDD25 Official MV","lengthSeconds":"213","author":"K\u00eanh Nh\u1ea1c","isLiveContent":false,"thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/vi/dQw4w9WgXcQ/default.jpg","width":120},{"url":"https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg","width":1280}]}},"streamingData":{"formats":[{"itag":18,"url":"https://rr1.googlevideo.com/videoplayback?itag=18","mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","height":360,"qualityLabel":"360p","contentLength":"12345678"},{"itag":22,"url":"https://rr1.googlevideo.com/videoplayback?itag=22","mimeType":"video/mp4; codecs=\"avc1.64001F, mp4a.40.2\"","height":720,"qualityLabel":"720p","contentLength":"45678901"}],"adaptiveFormats":["#);
        for i in 0..35 {
            if i > 0 { big_json.push(','); }
            big_json.push_str(&format!(
                r#"{{"itag":{},"url":"https://rr1.googlevideo.com/videoplayback?id={}&clen=9999999","mimeType":"video/webm; codecs=\"vp9\"","bitrate":3500000,"width":1920,"height":1080,"initRange":{{"start":"0","end":"740"}},"indexRange":{{"start":"741","end":"3200"}}}}"#,
                240 + i, i
            ));
        }
        big_json.push_str(r#"]},"microformat":{"playerMicroformatRenderer":{"description":{"simpleText":"ignored metadata"}}}}"#);
        let json_bytes = big_json.as_bytes();
        let json_us = median_us(5, 11, || {
            let flat = player_json::parse_offline_player_json(black_box(json_bytes)).unwrap();
            black_box(flat);
        });
        let json_mb = json_bytes.len() as f64 / (1024.0 * 1024.0);
        println!(
            "RUST_BENCH_CSV,player_json_stream,{:.2},{:.1}MB/s,size={}B",
            json_us,
            json_mb / (json_us / 1_000_000.0),
            json_bytes.len()
        );
    }

    #[test]
    fn offheap_section_arena_compresses_evicts_and_trims() {
        let mut arena = offheap::SectionArena::new(3, 64 * 1024);
        let payload = "https://i.ytimg.com/vi/abc123/hqdefault.jpg|Tiêu đề Tiếng Việt\n".repeat(40);
        let raw = payload.as_bytes();
        assert!(arena.put("k1".into(), raw, 101, 1000));
        assert!(arena.put("k2".into(), raw, 102, 2000));
        assert!(arena.put("k3".into(), raw, 103, 3000));
        assert_eq!(arena.peek_meta("k2"), Some((102, 2000)));
        // Touch k1 so k2 becomes LRU
        let (fp, ts, got) = arena.get("k1").expect("k1 present");
        assert_eq!((fp, ts), (101, 1000));
        assert_eq!(got, raw);
        // Inserting k4 must evict k2 (oldest untouched)
        assert!(arena.put("k4".into(), raw, 104, 4000));
        assert!(arena.peek_meta("k2").is_none());
        assert!(arena.peek_meta("k1").is_some());
        let st = arena.stats();
        assert_eq!(st[0], 3);
        assert!(st[1] < st[2] / 3, "expected >3x compression in off-heap arena: {:?}", st);
        arena.trim(0);
        assert_eq!(arena.stats(), [0, 0, 0]);
    }

    #[test]
    fn avatar_store_ttav_roundtrip_and_lru_eviction() {
        let mut store = offheap::AvatarStore::new(20);
        for i in 0..25 {
            assert!(store.put(
                &format!("UCchan{:03}", i),
                &format!("https://yt3.ggpht.com/ytc/avatar_{:03}=s88-c-k-c0x00ffffff-no-rj", i)
            ));
        }
        assert_eq!(store.stats()[0], 20);
        // Oldest 5 evicted, newest 20 kept
        assert!(store.get("UCchan000").is_none());
        assert_eq!(
            store.get("UCchan024").as_deref(),
            Some("https://yt3.ggpht.com/ytc/avatar_024=s88-c-k-c0x00ffffff-no-rj")
        );
        let blob = store.pack_ttav();
        let mut reloaded = offheap::AvatarStore::new(20);
        assert_eq!(reloaded.load_ttav(&blob), 20);
        assert_eq!(
            reloaded.get("UCchan024").as_deref(),
            Some("https://yt3.ggpht.com/ytc/avatar_024=s88-c-k-c0x00ffffff-no-rj")
        );
        // Bit flip must be rejected by CRC32
        let mut bad = blob.clone();
        let last = bad.len() - 1;
        bad[last] ^= 0xFF;
        let mut empty = offheap::AvatarStore::new(20);
        assert_eq!(empty.load_ttav(&bad), 0);
    }

    #[test]
    fn direct_ttfc_file_io_saves_and_loads_atomically() {
        let dir = std::env::temp_dir().join("tubetube_rust_v05_test");
        let path = dir.join("home_feed.ttfc");
        let p_str = path.to_string_lossy().to_string();
        let raw = b"shelf_v2_payload_repeated_repeated_repeated_1234567890".repeat(20);
        assert!(offheap::save_ttfc_file(&p_str, 1796875555000, &raw));
        let (ts, loaded) = offheap::load_ttfc_file(&p_str).expect("load direct ttfc");
        assert_eq!(ts, 1796875555000);
        assert_eq!(loaded, raw);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn streaming_player_json_extracts_highest_progressive_mp4_and_unescapes_unicode() {
        let sample = br#"{
            "responseContext": {"nested": [1, {"skip": "escaped \"quote\""}, true, null]},
            "playabilityStatus": {"status": "OK", "reason": ""},
            "videoDetails": {
                "videoId": "abc12345678",
                "title": "Nh\u1ea1c Vi\u1ec7t \uD83D\uDD25 \"HD\"",
                "author": "K\u00eanh \u00c2m Nh\u1ea1c",
                "isLiveContent": true,
                "lengthSeconds": "245",
                "thumbnail": {
                    "thumbnails": [
                        {"url": "https://i.ytimg.com/vi/abc/default.jpg"},
                        {"url": "https://i.ytimg.com/vi/abc/hqdefault.jpg"}
                    ]
                }
            },
            "streamingData": {
                "formats": [
                    {"itag": 18, "url": "https://cdn/360.mp4", "mimeType": "video/mp4; codecs=\"avc1, mp4a.40.2\"", "height": 360, "qualityLabel": "360p", "contentLength": "5000000"},
                    {"itag": 99, "url": "https://cdn/webm.webm", "mimeType": "video/webm; codecs=\"vp9\"", "height": 1080},
                    {"itag": 22, "url": "https://cdn/720.mp4", "mimeType": "video/mp4; codecs=\"avc1, mp4a.40.2\"", "height": 720, "contentLength": "18000000"}
                ]
            }
        }"#;
        let parsed = player_json::parse_offline_player_struct(sample).expect("parse ok");
        assert_eq!(parsed.status, "OK");
        assert_eq!(parsed.video_id, "abc12345678");
        assert_eq!(parsed.title, "Nhạc Việt 🔥 \"HD\"");
        assert_eq!(parsed.author, "Kênh Âm Nhạc");
        assert_eq!(parsed.duration_sec, 245);
        assert!(!parsed.live); // isLiveContent=true but duration > 0 -> archived VOD!
        assert_eq!(parsed.thumbnail_url, "https://i.ytimg.com/vi/abc/hqdefault.jpg");
        assert_eq!(parsed.url, "https://cdn/720.mp4");
        assert_eq!(parsed.itag, 22);
        assert_eq!(parsed.height, 720);
        assert_eq!(parsed.quality_label, "720p");
        assert_eq!(parsed.content_length, 18_000_000);
    }

    #[test]
    fn v06_github_releases_json_and_release_notes_html() {
        let sample = br###"[
            {
                "id": 999,
                "author": {"login": "bot", "avatar_url": "https://ignored"},
                "tag_name": "v1.0.20+st32.93",
                "prerelease": false,
                "html_url": "https://github.com/chinhzz108/SmarterTube/releases/tag/v1.0.20+st32.93",
                "body": "## What's new\n- **Rust v0.6** zero-DOM parser (#46, #47)\n  - Nested `code` & [link](https://example.com) <ok>\n## Checksums\n- ignored",
                "assets": [
                    {"name": "TubeTube-v1.0.20-st32.93-arm64-v8a.apk", "uploader": {"id": 1}, "browser_download_url": "https://github.com/a.apk"}
                ]
            },
            {"tag_name": "", "assets": []}
        ]"###;
        let flat = github_json::parse_github_releases_json(sample);
        assert!(flat.len() > 20);
        assert_eq!(&flat[0..4], b"TTGH");
        assert_eq!(flat[4], 1);
        let count = u32::from_le_bytes(flat[5..9].try_into().unwrap());
        assert_eq!(count, 1);

        let html = github_json::format_release_notes_html(
            "## What's new\n- **Rust v0.6** zero-DOM parser (#46, #47)\n  - Nested `code` & [link](https://example.com) <ok>\n## Checksums\n- ignored",
        )
        .expect("html");
        assert_eq!(
            html,
            "\u{2022}&nbsp;<b>Rust v0.6</b> zero-DOM parser<br>&nbsp;&nbsp;&nbsp;&nbsp;\u{25E6}&nbsp;Nested code &amp; link &lt;ok&gt;"
        );
    }

    #[test]
    fn v06_offline_store_scan_and_atomic_codec() {
        let dir = std::env::temp_dir().join("tubetube_rust_v06_offline");
        let _ = std::fs::remove_dir_all(&dir);
        let v1_dir = dir.join("dQw4w9WgXcQ");
        let v2_dir = dir.join("abcDEF123_-");
        std::fs::create_dir_all(&v1_dir).unwrap();
        std::fs::create_dir_all(&v2_dir).unwrap();
        let m1 = v1_dir.join("meta.json");
        let m2 = v2_dir.join("meta.json");
        let j1 = offline_store::encode_saved_video_json(&offline_store::SavedVideoRec {
            video_id: "dQw4w9WgXcQ".into(),
            title: Some("Rick \"HD\"".into()),
            author: Some("Official".into()),
            duration_sec: 212,
            state: "DONE".into(),
            reason: None,
            total_bytes: 12345,
            itag: 22,
            max_height: 720,
            video_bytes: 10000,
            audio_itag: 140,
            audio_bytes: 2345,
            quality_label: Some("720p".into()),
            created_at: 1000,
            position_ms: 5000,
        });
        std::fs::write(&m1, &j1).unwrap();
        std::fs::write(v1_dir.join("video.mp4"), vec![0u8; 4096]).unwrap();
        std::fs::write(v1_dir.join("thumb.jpg"), vec![1u8; 512]).unwrap();

        let j2 = offline_store::encode_saved_video_json(&offline_store::SavedVideoRec {
            video_id: "abcDEF123_-".into(),
            title: Some("Newer".into()),
            state: "DOWNLOADING".into(),
            created_at: 2000,
            ..Default::default()
        });
        std::fs::write(&m2, &j2).unwrap();
        std::fs::write(v2_dir.join("video.mp4.part"), vec![0u8; 1024]).unwrap();

        let flat1 = offline_store::read_saved_video_file(&m1.to_string_lossy()).expect("read flat");
        assert!(offline_store::write_saved_video_atomic(&m1.to_string_lossy(), &flat1));
        let scanned = offline_store::scan_offline_library(&dir.to_string_lossy());
        assert_eq!(&scanned[0..4], b"TTOL");
        let total_used = i64::from_le_bytes(scanned[5..13].try_into().unwrap());
        let count = u32::from_le_bytes(scanned[13..17].try_into().unwrap());
        assert_eq!(count, 2);
        assert!(total_used >= 4096 + 512 + 1024);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn v06_notif_seen_ttns_and_ttfc_probe_and_resident_settings_index() {
        let dir = std::env::temp_dir().join("tubetube_rust_v06_notif");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let seen_path = dir.join("seen.ttns").to_string_lossy().to_string();
        assert!(notif_store::notif_seen_save(&seen_path, b"id1\nid2\nid1", b"id2\nid3\nid4", 3));
        let loaded = String::from_utf8(notif_store::notif_seen_load(&seen_path)).unwrap();
        assert_eq!(loaded, "id1\nid2\nid3");

        let ttfc_path = dir.join("hist.ttfc").to_string_lossy().to_string();
        assert!(offheap::section_arena_put_and_save_ttfc(
            "s1:guest:5",
            &ttfc_path,
            b"TTV2_payload_repeated_repeated_1234567890",
            42,
            1796875555000
        ));
        assert!(notif_store::ttfc_has_records(&ttfc_path));
        assert!(offheap::section_arena_get("s1:guest:5").is_some());
        offheap::section_arena_invalidate("s1:guest:5");
        let (ts, raw) = offheap::section_arena_load_from_ttfc("s1:guest:5", &ttfc_path, 42).unwrap();
        assert_eq!(ts, 1796875555000);
        assert_eq!(raw, b"TTV2_payload_repeated_repeated_1234567890");
        assert!(offheap::section_arena_get("s1:guest:5").is_some());

        // Avatar failed negative-cache
        offheap::avatar_mark_failed("UC_missing_test");
        assert_eq!(offheap::avatar_lookup("UC_missing_test"), offheap::AvatarLookup::Failed);
        assert!(offheap::avatar_put("UC_missing_test", "https://yt3/a.jpg"));
        assert_eq!(
            offheap::avatar_lookup("UC_missing_test"),
            offheap::AvatarLookup::Hit("https://yt3/a.jpg".into())
        );

        // Resident off-heap SettingsSearchIndex
        let mut packed = Vec::new();
        packed.extend_from_slice(&2u32.to_le_bytes());
        for (t, c, s, e) in [
            ("Chất lượng video", "Player", "Tự động 1080p", ""),
            ("Giao diện tối", "UI", "Chế độ ban đêm", ""),
        ] {
            for f in [t, c, s, e] {
                packed.extend_from_slice(&(f.len() as u16).to_le_bytes());
                packed.extend_from_slice(f.as_bytes());
            }
        }
        assert!(settings_index::settings_index_build(&packed, &[0, 1], 2));
        assert_eq!(settings_index::settings_index_query("chat luong", 10), Some(vec![0]));
        assert_eq!(settings_index::settings_index_query("ban dem", 10), Some(vec![1]));
        settings_index::settings_index_clear();
        assert_eq!(settings_index::settings_index_query("chat luong", 10), None);
        // Clamping extreme unique_key_count must not panic/OOM
        assert!(settings_index::settings_index_build(&packed, &[0, 1], 10_000_000));
        assert_eq!(settings_index::settings_index_query("chat luong", 10), Some(vec![0]));
        settings_index::settings_index_clear();

        // Escaped Vietnamese/emoji UTF-8 fast decoding & lone high surrogate handling in json_scan
        let vi_json = "{\"msg\":\"Xin ch\\u00e0o Vi\\u1ec7t Nam \\\"tiếng Việt\\\" \\uD800\\u0041 🔥\"}".as_bytes();
        assert_eq!(
            json_scan::extract_json_string_field(vi_json, "msg").as_deref(),
            Some("Xin chào Việt Nam \"tiếng Việt\" \u{FFFD}A 🔥")
        );

        // ttfc_has_records must reject 22-byte header-only file and bad flags
        let hdr_only = dir.join("hdr_only.ttfc");
        let mut hdr = [0u8; 22];
        hdr[0..4].copy_from_slice(b"TTFC");
        hdr[4] = 1;
        hdr[5] = 0;
        hdr[14..18].copy_from_slice(&128u32.to_le_bytes());
        std::fs::write(&hdr_only, hdr).unwrap();
        assert!(!notif_store::ttfc_has_records(hdr_only.to_str().unwrap()));
        let bad_flags = dir.join("bad_flags.ttfc");
        let mut bad = Vec::from(hdr);
        bad[5] = 0xFE;
        bad.extend_from_slice(b"payload");
        std::fs::write(&bad_flags, bad).unwrap();
        assert!(!notif_store::ttfc_has_records(bad_flags.to_str().unwrap()));

        // JSON field & error message zero-DOM extractors
        let next_json = br#"{"x":"\"createCommentParams\":\"fake\"","nested":{"createCommentParams":"Eg0SC2FiYzEyMzQ1Njc4"}}"#;
        assert_eq!(
            json_scan::extract_json_string_field(next_json, "createCommentParams").as_deref(),
            Some("Eg0SC2FiYzEyMzQ1Njc4")
        );
        let err_json = br#"{"error":{"code":403,"message":"Channel required"}}"#;
        assert_eq!(
            json_scan::extract_json_error_message(err_json).as_deref(),
            Some("Channel required")
        );

        // Single-pass YouTube video URL ID offset in scan_rich_links
        let desc = "Xem https://youtu.be/dQw4w9WgXcQ va https://www.youtube.com/watch?list=PL1&v=abcDEF123_-";
        let q = scan_rich_links(desc, false);
        assert_eq!(q.len(), 8);
        assert_eq!(q[0], LINK_TYPE_URL);
        let u16s: Vec<u16> = desc.encode_utf16().collect();
        let id1 = String::from_utf16(&u16s[q[3] as usize..q[3] as usize + 11]).unwrap();
        let id2 = String::from_utf16(&u16s[q[7] as usize..q[7] as usize + 11]).unwrap();
        assert_eq!(id1, "dQw4w9WgXcQ");
        assert_eq!(id2, "abcDEF123_-");

        let _ = std::fs::remove_dir_all(&dir);
    }
}
