//! Native Rust Notification Seen-ID Vault (`TTNS`) & zero-decode TTFC header probe.
//!
//! Replaces `MobileNotificationPrefs.KEY_SEEN` (300 newline-joined video IDs pinned inside
//! `SharedPreferences` XML in `ContextImpl` memory + regex `split("\n")` on every poll) and
//! makes `hasHistory()` O(1) with zero Java `Video` object allocations.

use std::fs;
use std::path::Path;

use crate::offheap::write_file_atomic;
use crate::{crc32_ieee, fnv1a_64, lz_compress, lz_decompress};

const TTNS_MAGIC: &[u8; 4] = b"TTNS";
const TTNS_VERSION: u8 = 1;
const TTNS_FLAG_COMPRESSED: u8 = 1;
const TTNS_HEADER_LEN: usize = 18; // magic(4)+ver(1)+flags(1)+count(4)+raw_len(4)+crc(4)

const TTFC_MAGIC: &[u8; 4] = b"TTFC";
const TTFC_HEADER_LEN: usize = 22;

/// O(1) check whether a `TTFC` cache file exists and carries a non-empty payload, without
/// decompressing or allocating any Java objects.
pub fn ttfc_has_records(path: &str) -> bool {
    if path.is_empty() {
        return false;
    }
    let p = Path::new(path);
    let mut f = match fs::File::open(p) {
        Ok(f) => f,
        Err(_) => return false,
    };
    let mut hdr = [0u8; TTFC_HEADER_LEN];
    use std::io::Read;
    if f.read_exact(&mut hdr).is_err() {
        return false;
    }
    if &hdr[0..4] != TTFC_MAGIC || hdr[4] != 1 || (hdr[5] & !1) != 0 {
        return false;
    }
    let file_len = match f.metadata() {
        Ok(m) if m.is_file() => m.len(),
        _ => return false,
    };
    if file_len <= TTFC_HEADER_LEN as u64 {
        return false;
    }
    // raw_len is at bytes 14..18 in TTFC v1 header (magic 4 + ver 1 + flags 1 + ts 8 = 14)
    let raw_len = u32::from_le_bytes(hdr[14..18].try_into().unwrap()) as usize;
    // Empty Binary-v2 flat-video payload is 6 bytes ("TTV2" + u16 count=0); >= 12 bytes means >=1 record.
    raw_len >= 12 && raw_len <= 8 * 1024 * 1024
}

/// Loads newline-delimited seen video IDs from a `TTNS` binary file.
pub fn notif_seen_load(path: &str) -> Vec<u8> {
    if path.is_empty() {
        return Vec::new();
    }
    let p = Path::new(path);
    let meta = match fs::metadata(p) {
        Ok(m) if m.is_file() && m.len() >= TTNS_HEADER_LEN as u64 && m.len() <= 512 * 1024 => m,
        _ => return Vec::new(),
    };
    let _ = meta;
    let blob = match fs::read(p) {
        Ok(b) => b,
        Err(_) => return Vec::new(),
    };
    unpack_ttns(&blob).unwrap_or_default()
}

/// Merges `freshest` (newline-delimited UTF-8 IDs) followed by `older` (newline-delimited UTF-8 IDs),
/// deduplicating in order via 64-bit FNV-1a, capping at `max_seen`, and writing atomically to `TTNS`.
pub fn notif_seen_save(path: &str, freshest: &[u8], older: &[u8], max_seen: usize) -> bool {
    if path.is_empty() {
        return false;
    }
    let cap = max_seen.clamp(1, 2000);
    let mut seen_hashes: Vec<u64> = Vec::with_capacity(cap);
    let mut merged: Vec<u8> = Vec::with_capacity(cap * 12);
    let mut count = 0usize;

    for source in [freshest, older] {
        for slice in source.split(|&b| b == b'\n') {
            if slice.is_empty() || count >= cap {
                continue;
            }
            let h = fnv1a_64(slice);
            if seen_hashes.contains(&h) {
                continue;
            }
            seen_hashes.push(h);
            if count > 0 {
                merged.push(b'\n');
            }
            merged.extend_from_slice(slice);
            count += 1;
        }
    }

    let blob = pack_ttns(&merged, count as u32);
    write_file_atomic(Path::new(path), &blob)
}

/// Removes the `TTNS` file (called on account switch / `clearSeenIds`).
pub fn notif_seen_clear(path: &str) -> bool {
    if path.is_empty() {
        return false;
    }
    match fs::remove_file(Path::new(path)) {
        Ok(_) => true,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => true,
        Err(_) => false,
    }
}

fn pack_ttns(raw: &[u8], count: u32) -> Vec<u8> {
    let crc = crc32_ieee(raw);
    let comp = lz_compress(raw);
    let (flags, body): (u8, &[u8]) = if comp.len() + 8 < raw.len() {
        (TTNS_FLAG_COMPRESSED, &comp)
    } else {
        (0, raw)
    };
    let mut out = Vec::with_capacity(TTNS_HEADER_LEN + body.len());
    out.extend_from_slice(TTNS_MAGIC);
    out.push(TTNS_VERSION);
    out.push(flags);
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&(raw.len() as u32).to_le_bytes());
    out.extend_from_slice(&crc.to_le_bytes());
    out.extend_from_slice(body);
    out
}

fn unpack_ttns(blob: &[u8]) -> Option<Vec<u8>> {
    if blob.len() < TTNS_HEADER_LEN || &blob[0..4] != TTNS_MAGIC || blob[4] != TTNS_VERSION {
        return None;
    }
    let flags = blob[5];
    if (flags & !TTNS_FLAG_COMPRESSED) != 0 {
        return None;
    }
    let raw_len = u32::from_le_bytes(blob[10..14].try_into().ok()?) as usize;
    let expected_crc = u32::from_le_bytes(blob[14..18].try_into().ok()?);
    if raw_len > 512 * 1024 {
        return None;
    }
    let body = &blob[TTNS_HEADER_LEN..];
    let raw = if (flags & TTNS_FLAG_COMPRESSED) != 0 {
        lz_decompress(body, raw_len)?
    } else {
        if body.len() != raw_len {
            return None;
        }
        body.to_vec()
    };
    if crc32_ieee(&raw) != expected_crc {
        return None;
    }
    Some(raw)
}
