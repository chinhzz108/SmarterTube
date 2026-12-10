//! TubeTube Kakashi Edition — Native Rust Core (`libtubetube_rust.so`)
//!
//! Focuses strictly on CPU/text/allocation-heavy paths where native Rust outperforms JVM:
//! 1. Vietnamese + Latin Unicode diacritic folding & multi-word fuzzy search ranking
//!    (powers Settings search so e.g. "toc do" matches "Tốc độ", "phu de" matches "Phụ đề").
//! 2. Zero-GC FNV-1a 64-bit video feed deduplication + Shorts filtering in a single linear pass.
//! 3. Tactile rubber-band & spring gesture physics used by DesignBookmark-style UI interactions.

use std::collections::HashSet;
use std::panic;

use jni::objects::{JBooleanArray, JClass, JObjectArray, JString};
use jni::sys::{jboolean, jfloat, jint, jintArray, jstring};
use jni::JNIEnv;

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

/// Checks if two ASCII lowercase tokens are within Levenshtein edit distance <= 1 (typo tolerance).
fn is_fuzzy_match_distance_1(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let la = ab.len();
    let lb = bb.len();
    if la < 4 || lb < 4 {
        return false;
    }
    if la.abs_diff(lb) > 1 {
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

fn contains_or_fuzzy(haystack: &str, needle: &str) -> (bool, bool) {
    if haystack.contains(needle) {
        return (true, false);
    }
    if needle.len() >= 4 {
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

/// Fast 64-bit FNV-1a hash for video IDs (zero heap copies per lookup).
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
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    panic::catch_unwind(panic::AssertUnwindSafe(|| {
        env.new_string("tubetube-rust-0.1.0")
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut())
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
            Err(_) => return std::ptr::null_mut(),
        };
        let folded = fold_vietnamese_ascii(&s);
        env.new_string(folded)
            .map(|out| out.into_raw())
            .unwrap_or(std::ptr::null_mut())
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
            Err(_) => return std::ptr::null_mut(),
        };
        let folded_query = fold_vietnamese_ascii(raw_query.trim());
        let words: Vec<&str> = folded_query.split_whitespace().collect();
        let len = match env.get_array_length(&titles) {
            Ok(n) if n >= 0 => n as usize,
            _ => return std::ptr::null_mut(),
        };
        let mut scores: Vec<jint> = Vec::with_capacity(len);
        for i in 0..len {
            let idx = i as jint;
            let t = get_jstring_at(&mut env, &titles, idx);
            let c = get_jstring_at(&mut env, &contexts, idx);
            let s = get_jstring_at(&mut env, &summaries, idx);
            let e = get_jstring_at(&mut env, &extras, idx);
            scores.push(score_settings_entry(&t, &c, &s, &e, &words));
        }
        match env.new_int_array(scores.len() as jint) {
            Ok(arr) => {
                if env.set_int_array_region(&arr, 0, &scores).is_ok() {
                    arr.into_raw()
                } else {
                    std::ptr::null_mut()
                }
            }
            Err(_) => std::ptr::null_mut(),
        }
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
        let len = match env.get_array_length(&video_ids) {
            Ok(n) if n >= 0 => n as usize,
            _ => return std::ptr::null_mut(),
        };
        let mut shorts_buf = vec![0u8; len];
        if env
            .get_boolean_array_region(&is_shorts, 0, &mut shorts_buf)
            .is_err()
        {
            return std::ptr::null_mut();
        }
        let mut id_strings: Vec<String> = Vec::with_capacity(len);
        for i in 0..len {
            id_strings.push(get_jstring_at(&mut env, &video_ids, i as jint));
        }
        let id_refs: Vec<&str> = id_strings.iter().map(|s| s.as_str()).collect();
        let shorts_bool: Vec<bool> = shorts_buf.iter().map(|&b| b != 0).collect();
        let kept = filter_dedup_indices(&id_refs, &shorts_bool, hide_shorts != 0);
        match env.new_int_array(kept.len() as jint) {
            Ok(arr) => {
                if env.set_int_array_region(&arr, 0, &kept).is_ok() {
                    arr.into_raw()
                } else {
                    std::ptr::null_mut()
                }
            }
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

fn get_jstring_at(env: &mut JNIEnv, arr: &JObjectArray, idx: jint) -> String {
    match env.get_object_array_element(arr, idx) {
        Ok(obj) if !obj.is_null() => {
            let jstr = JString::from(obj);
            let res = env.get_string(&jstr).map(String::from).unwrap_or_default();
            let _ = env.delete_local_ref(jstr);
            res
        }
        _ => String::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
}
