//! Off-heap compressed caches & direct zero-copy TTFC/TTAV file I/O.
//!
//! Keeps browse tab payloads and channel avatar URLs completely off the Android ART Java heap
//! inside compact LZ-compressed native `Box<[u8]>` slabs, eliminating GC mark-sweep churn and
//! slashing idle/background RAM footprint.

use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};

use crate::{crc32_ieee, fnv1a_64, lz_compress, lz_decompress, pack_feed_blob, unpack_feed_blob};

const MAX_ARENA_ENTRIES: usize = 16;
const MAX_ARENA_BYTES: usize = 2 * 1024 * 1024; // 2 MiB compressed (~8-12 MiB raw feeds)
const MAX_CACHE_FILE_BYTES: u64 = 8 * 1024 * 1024;

const MAX_AVATAR_ENTRIES: usize = 600;
const MAX_FAILED_AVATARS: usize = 512;
const TTFC_MAGIC: &[u8; 4] = b"TTFC";
const TTFC_VERSION: u8 = 1;
const TTFC_FLAG_COMPRESSED: u8 = 1;
const TTFC_HEADER_LEN: usize = 22;
const TTAV_MAGIC: &[u8; 4] = b"TTAV";
const TTAV_VERSION: u8 = 1;
const TTAV_FLAG_COMPRESSED: u8 = 1;
const TTAV_HEADER_LEN: usize = 22; // magic(4)+ver(1)+flags(1)+count(4)+raw_len(4)+crc(4)+reserved(4)

// ============================================================================
// 1. Off-Heap Compressed Section Arena (L1.5 native LRU for Browse sections)
// ============================================================================

struct SectionEntry {
    data: Box<[u8]>,
    raw_len: u32,
    compressed: bool,
    fingerprint: i64,
    saved_at_ms: i64,
    touch_seq: u64,
}

pub struct SectionArena {
    entries: HashMap<String, SectionEntry>,
    total_compressed_bytes: usize,
    total_raw_bytes: usize,
    seq: u64,
    max_entries: usize,
    max_bytes: usize,
}

impl SectionArena {
    pub fn new(max_entries: usize, max_bytes: usize) -> Self {
        Self {
            entries: HashMap::with_capacity(max_entries.min(32)),
            total_compressed_bytes: 0,
            total_raw_bytes: 0,
            seq: 0,
            max_entries: max_entries.max(1),
            max_bytes: max_bytes.max(16 * 1024),
        }
    }

    pub fn put(&mut self, key: String, raw: &[u8], fingerprint: i64, saved_at_ms: i64) -> bool {
        if raw.is_empty() || raw.len() > (MAX_CACHE_FILE_BYTES as usize) {
            return false;
        }
        // Remove previous entry bytes if replacing
        if let Some(old) = self.entries.remove(&key) {
            self.total_compressed_bytes = self.total_compressed_bytes.saturating_sub(old.data.len());
            self.total_raw_bytes = self.total_raw_bytes.saturating_sub(old.raw_len as usize);
        }

        let comp = lz_compress(raw);
        let (stored, compressed) = if comp.len() + 8 < raw.len() {
            (comp.into_boxed_slice(), true)
        } else {
            (raw.to_vec().into_boxed_slice(), false)
        };

        let stored_len = stored.len();
        if stored_len > self.max_bytes {
            return false;
        }

        self.seq = self.seq.wrapping_add(1);
        let touch_seq = self.seq;
        self.total_compressed_bytes += stored_len;
        self.total_raw_bytes += raw.len();
        self.entries.insert(
            key,
            SectionEntry {
                data: stored,
                raw_len: raw.len() as u32,
                compressed,
                fingerprint,
                saved_at_ms,
                touch_seq,
            },
        );
        self.evict_to_limits(self.max_entries, self.max_bytes);
        true
    }

    /// Inserts already-compressed (or raw) payload bytes directly into the arena without
    /// re-compressing — shared by `section_arena_put_and_save_ttfc` and `section_arena_load_from_ttfc`.
    pub fn put_precompressed(
        &mut self,
        key: String,
        stored: Box<[u8]>,
        raw_len: usize,
        compressed: bool,
        fingerprint: i64,
        saved_at_ms: i64,
    ) -> bool {
        if raw_len == 0 || raw_len > (MAX_CACHE_FILE_BYTES as usize) {
            return false;
        }
        if let Some(old) = self.entries.remove(&key) {
            self.total_compressed_bytes = self.total_compressed_bytes.saturating_sub(old.data.len());
            self.total_raw_bytes = self.total_raw_bytes.saturating_sub(old.raw_len as usize);
        }
        let stored_len = stored.len();
        if stored_len > self.max_bytes {
            return false;
        }
        self.seq = self.seq.wrapping_add(1);
        let touch_seq = self.seq;
        self.total_compressed_bytes += stored_len;
        self.total_raw_bytes += raw_len;
        self.entries.insert(
            key,
            SectionEntry {
                data: stored,
                raw_len: raw_len as u32,
                compressed,
                fingerprint,
                saved_at_ms,
                touch_seq,
            },
        );
        self.evict_to_limits(self.max_entries, self.max_bytes);
        true
    }

    pub fn get(&mut self, key: &str) -> Option<(i64, i64, Vec<u8>)> {
        self.seq = self.seq.wrapping_add(1);
        let next_seq = self.seq;
        let entry = self.entries.get_mut(key)?;
        entry.touch_seq = next_seq;
        let payload = if entry.compressed {
            lz_decompress(&entry.data, entry.raw_len as usize)?
        } else {
            entry.data.to_vec()
        };
        Some((entry.fingerprint, entry.saved_at_ms, payload))
    }

    pub fn peek_meta(&self, key: &str) -> Option<(i64, i64)> {
        let entry = self.entries.get(key)?;
        Some((entry.fingerprint, entry.saved_at_ms))
    }

    pub fn invalidate(&mut self, key: &str) {
        if let Some(old) = self.entries.remove(key) {
            self.total_compressed_bytes = self.total_compressed_bytes.saturating_sub(old.data.len());
            self.total_raw_bytes = self.total_raw_bytes.saturating_sub(old.raw_len as usize);
        }
    }

    pub fn clear(&mut self) {
        self.entries.clear();
        self.entries.shrink_to(0);
        self.total_compressed_bytes = 0;
        self.total_raw_bytes = 0;
    }

    pub fn trim(&mut self, target_max_bytes: usize) {
        if target_max_bytes == 0 {
            self.clear();
            return;
        }
        self.evict_to_limits(self.max_entries, target_max_bytes);
        self.entries.shrink_to_fit();
    }

    pub fn stats(&self) -> [i64; 3] {
        [
            self.entries.len() as i64,
            self.total_compressed_bytes as i64,
            self.total_raw_bytes as i64,
        ]
    }

    fn evict_to_limits(&mut self, max_entries: usize, max_bytes: usize) {
        while self.entries.len() > max_entries || self.total_compressed_bytes > max_bytes {
            let oldest_key = self
                .entries
                .iter()
                .min_by_key(|(_, e)| e.touch_seq)
                .map(|(k, _)| k.clone());
            match oldest_key {
                Some(k) => self.invalidate(&k),
                None => break,
            }
        }
    }
}

fn global_section_arena() -> &'static Mutex<SectionArena> {
    static ARENA: OnceLock<Mutex<SectionArena>> = OnceLock::new();
    ARENA.get_or_init(|| Mutex::new(SectionArena::new(MAX_ARENA_ENTRIES, MAX_ARENA_BYTES)))
}

pub fn section_arena_put(key: String, raw: &[u8], fingerprint: i64, saved_at_ms: i64) -> bool {
    match global_section_arena().lock() {
        Ok(mut g) => g.put(key, raw, fingerprint, saved_at_ms),
        Err(_) => false,
    }
}

pub fn section_arena_get(key: &str) -> Option<(i64, i64, Vec<u8>)> {
    global_section_arena().lock().ok()?.get(key)
}

pub fn section_arena_peek_meta(key: &str) -> Option<(i64, i64)> {
    global_section_arena().lock().ok()?.peek_meta(key)
}

pub fn section_arena_invalidate(key: &str) {
    if let Ok(mut g) = global_section_arena().lock() {
        g.invalidate(key);
    }
}

pub fn section_arena_clear() {
    if let Ok(mut g) = global_section_arena().lock() {
        g.clear();
    }
}

pub fn section_arena_trim(target_max_bytes: usize) {
    if let Ok(mut g) = global_section_arena().lock() {
        g.trim(target_max_bytes);
    }
}

pub fn section_arena_stats() -> [i64; 3] {
    match global_section_arena().lock() {
        Ok(g) => g.stats(),
        Err(_) => [0, 0, 0],
    }
}

/// Compresses `raw` ONCE, stores the compressed `Box<[u8]>` in `SectionArena` (when `arena_key`
/// is non-empty), AND atomically writes the exact same compressed bytes with `TTFC` header + CRC32
/// to `ttfc_path` (when non-empty). Eliminates double-encode and double-LZ across L1.5 and L2!
pub fn section_arena_put_and_save_ttfc(
    arena_key: &str,
    ttfc_path: &str,
    raw: &[u8],
    fingerprint: i64,
    saved_at_ms: i64,
) -> bool {
    if raw.is_empty() || raw.len() > (MAX_CACHE_FILE_BYTES as usize) {
        return false;
    }
    let comp = lz_compress(raw);
    let compressed = comp.len() + 8 < raw.len();
    let body: &[u8] = if compressed { &comp } else { raw };

    let mut arena_ok = true;
    if !arena_key.is_empty() {
        let boxed = body.to_vec().into_boxed_slice();
        arena_ok = match global_section_arena().lock() {
            Ok(mut g) => {
                g.put_precompressed(arena_key.to_string(), boxed, raw.len(), compressed, fingerprint, saved_at_ms)
            }
            Err(_) => false,
        };
    }

    let mut file_ok = true;
    if !ttfc_path.is_empty() {
        let crc = crc32_ieee(raw);
        let flags: u8 = if compressed { TTFC_FLAG_COMPRESSED } else { 0 };
        let mut blob = Vec::with_capacity(TTFC_HEADER_LEN + body.len());
        blob.extend_from_slice(TTFC_MAGIC);
        blob.push(TTFC_VERSION);
        blob.push(flags);
        blob.extend_from_slice(&saved_at_ms.to_le_bytes());
        blob.extend_from_slice(&(raw.len() as u32).to_le_bytes());
        blob.extend_from_slice(&crc.to_le_bytes());
        blob.extend_from_slice(body);
        file_ok = write_file_atomic(Path::new(ttfc_path), &blob);
    }

    arena_ok && file_ok
}

/// Reads a `TTFC` disk file in Rust, verifies CRC32, decompresses once, AND seeds `SectionArena`
/// directly with the file's already-compressed bytes (zero re-compression!) when `arena_key` is
/// non-empty.
pub fn section_arena_load_from_ttfc(
    arena_key: &str,
    ttfc_path: &str,
    fingerprint: i64,
) -> Option<(i64, Vec<u8>)> {
    if ttfc_path.is_empty() {
        return None;
    }
    let p = Path::new(ttfc_path);
    let meta = fs::metadata(p).ok()?;
    if !meta.is_file() || meta.len() < TTFC_HEADER_LEN as u64 || meta.len() > MAX_CACHE_FILE_BYTES {
        return None;
    }
    let blob = fs::read(p).ok()?;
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
    if raw_len == 0 || raw_len > (MAX_CACHE_FILE_BYTES as usize) {
        return None;
    }
    let body = &blob[TTFC_HEADER_LEN..];
    let compressed = (flags & TTFC_FLAG_COMPRESSED) != 0;
    let raw = if compressed {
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
    if !arena_key.is_empty() {
        let boxed = body.to_vec().into_boxed_slice();
        if let Ok(mut g) = global_section_arena().lock() {
            g.put_precompressed(
                arena_key.to_string(),
                boxed,
                raw_len,
                compressed,
                fingerprint,
                saved_at_ms,
            );
        }
    }
    Some((saved_at_ms, raw))
}

// ============================================================================
// 2. Off-Heap Compact Avatar Vault (`AvatarStore` + `TTAV` binary file)
// ============================================================================

struct AvatarEntry {
    url: Box<[u8]>,
    touch_seq: u64,
}

#[derive(Debug, PartialEq, Eq)]
pub enum AvatarLookup {
    Hit(String),
    Failed,
    Miss,
}

pub struct AvatarStore {
    entries: HashMap<u64, AvatarEntry>,
    failed_set: HashSet<u64>,
    failed_ring: VecDeque<u64>,
    total_bytes: usize,
    seq: u64,
    dirty: bool,
    max_entries: usize,
}

impl AvatarStore {
    pub fn new(max_entries: usize) -> Self {
        Self {
            entries: HashMap::with_capacity(64),
            failed_set: HashSet::new(),
            failed_ring: VecDeque::new(),
            total_bytes: 0,
            seq: 0,
            dirty: false,
            max_entries: max_entries.max(16),
        }
    }

    pub fn lookup(&mut self, key: &str) -> AvatarLookup {
        let hash = fnv1a_64(key.as_bytes());
        if let Some(entry) = self.entries.get_mut(&hash) {
            self.seq = self.seq.wrapping_add(1);
            entry.touch_seq = self.seq;
            if let Ok(s) = String::from_utf8(entry.url.to_vec()) {
                return AvatarLookup::Hit(s);
            }
        }
        if self.failed_set.contains(&hash) {
            return AvatarLookup::Failed;
        }
        AvatarLookup::Miss
    }

    pub fn mark_failed(&mut self, key: &str) {
        if key.is_empty() {
            return;
        }
        let hash = fnv1a_64(key.as_bytes());
        if self.entries.contains_key(&hash) || !self.failed_set.insert(hash) {
            return;
        }
        self.failed_ring.push_back(hash);
        while self.failed_ring.len() > MAX_FAILED_AVATARS {
            if let Some(old) = self.failed_ring.pop_front() {
                self.failed_set.remove(&old);
            }
        }
    }

    pub fn get(&mut self, key: &str) -> Option<String> {
        let hash = fnv1a_64(key.as_bytes());
        self.seq = self.seq.wrapping_add(1);
        let next_seq = self.seq;
        let entry = self.entries.get_mut(&hash)?;
        entry.touch_seq = next_seq;
        String::from_utf8(entry.url.to_vec()).ok()
    }

    pub fn put(&mut self, key: &str, url: &str) -> bool {
        if key.is_empty() || url.is_empty() || url.len() > 2048 {
            return false;
        }
        let hash = fnv1a_64(key.as_bytes());
        self.failed_set.remove(&hash);
        let url_bytes = url.as_bytes();
        if let Some(existing) = self.entries.get_mut(&hash) {
            self.seq = self.seq.wrapping_add(1);
            existing.touch_seq = self.seq;
            if existing.url.as_ref() == url_bytes {
                return false; // unchanged
            }
            self.total_bytes = self.total_bytes.saturating_sub(existing.url.len());
            existing.url = url_bytes.to_vec().into_boxed_slice();
            self.total_bytes += existing.url.len();
            self.dirty = true;
            return true;
        }
        self.seq = self.seq.wrapping_add(1);
        let boxed = url_bytes.to_vec().into_boxed_slice();
        self.total_bytes += boxed.len();
        self.entries.insert(
            hash,
            AvatarEntry {
                url: boxed,
                touch_seq: self.seq,
            },
        );
        self.dirty = true;
        self.evict_to(self.max_entries);
        true
    }

    pub fn trim(&mut self, max_entries: usize) {
        self.evict_to(max_entries);
        self.entries.shrink_to_fit();
        self.failed_set.clear();
        self.failed_set.shrink_to(0);
        self.failed_ring.clear();
        self.failed_ring.shrink_to(0);
    }

    pub fn stats(&self) -> [i64; 2] {
        [self.entries.len() as i64, self.total_bytes as i64]
    }

    pub fn pack_ttav(&self) -> Vec<u8> {
        let count = self.entries.len();
        let mut raw = Vec::with_capacity(count * 96);
        for (&hash, entry) in &self.entries {
            let ulen = entry.url.len().min(u16::MAX as usize) as u16;
            raw.extend_from_slice(&hash.to_le_bytes());
            raw.extend_from_slice(&ulen.to_le_bytes());
            raw.extend_from_slice(&entry.url[..ulen as usize]);
        }
        let crc = crc32_ieee(&raw);
        let comp = lz_compress(&raw);
        let (flags, body): (u8, &[u8]) = if comp.len() + 8 < raw.len() {
            (TTAV_FLAG_COMPRESSED, &comp)
        } else {
            (0, &raw)
        };
        let mut out = Vec::with_capacity(TTAV_HEADER_LEN + body.len());
        out.extend_from_slice(TTAV_MAGIC);
        out.push(TTAV_VERSION);
        out.push(flags);
        out.extend_from_slice(&(count as u32).to_le_bytes());
        out.extend_from_slice(&(raw.len() as u32).to_le_bytes());
        out.extend_from_slice(&crc.to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(body);
        out
    }

    pub fn load_ttav(&mut self, blob: &[u8]) -> usize {
        if blob.len() < TTAV_HEADER_LEN
            || &blob[0..4] != TTAV_MAGIC
            || blob[4] != TTAV_VERSION
        {
            return 0;
        }
        let flags = blob[5];
        if (flags & !TTAV_FLAG_COMPRESSED) != 0 {
            return 0;
        }
        let count = u32::from_le_bytes(blob[6..10].try_into().unwrap()) as usize;
        let raw_len = u32::from_le_bytes(blob[10..14].try_into().unwrap()) as usize;
        let expected_crc = u32::from_le_bytes(blob[14..18].try_into().unwrap());
        if count > self.max_entries * 2 || raw_len > 2 * 1024 * 1024 {
            return 0;
        }
        let body = &blob[TTAV_HEADER_LEN..];
        let raw = if (flags & TTAV_FLAG_COMPRESSED) != 0 {
            match lz_decompress(body, raw_len) {
                Some(v) => v,
                None => return 0,
            }
        } else {
            if body.len() != raw_len {
                return 0;
            }
            body.to_vec()
        };
        if crc32_ieee(&raw) != expected_crc {
            return 0;
        }
        let mut pos = 0usize;
        let mut loaded = 0usize;
        for _ in 0..count {
            if pos + 10 > raw.len() {
                break;
            }
            let hash = u64::from_le_bytes(raw[pos..pos + 8].try_into().unwrap());
            let ulen = u16::from_le_bytes(raw[pos + 8..pos + 10].try_into().unwrap()) as usize;
            pos += 10;
            if pos + ulen > raw.len() || ulen == 0 || ulen > 2048 {
                break;
            }
            if !self.entries.contains_key(&hash) {
                self.seq = self.seq.wrapping_add(1);
                let boxed = raw[pos..pos + ulen].to_vec().into_boxed_slice();
                self.total_bytes += boxed.len();
                self.entries.insert(
                    hash,
                    AvatarEntry {
                        url: boxed,
                        touch_seq: self.seq,
                    },
                );
                loaded += 1;
            }
            pos += ulen;
        }
        self.evict_to(self.max_entries);
        loaded
    }

    fn evict_to(&mut self, max_entries: usize) {
        while self.entries.len() > max_entries {
            let oldest = self
                .entries
                .iter()
                .min_by_key(|(_, e)| e.touch_seq)
                .map(|(&h, _)| h);
            match oldest {
                Some(h) => {
                    if let Some(old) = self.entries.remove(&h) {
                        self.total_bytes = self.total_bytes.saturating_sub(old.url.len());
                    }
                }
                None => break,
            }
        }
    }
}

fn global_avatar_store() -> &'static Mutex<AvatarStore> {
    static STORE: OnceLock<Mutex<AvatarStore>> = OnceLock::new();
    STORE.get_or_init(|| Mutex::new(AvatarStore::new(MAX_AVATAR_ENTRIES)))
}

pub fn avatar_load_file(path: &str) -> i32 {
    let p = Path::new(path);
    let meta = match fs::metadata(p) {
        Ok(m) if m.is_file() && m.len() > 0 && m.len() <= 2 * 1024 * 1024 => m,
        _ => return 0,
    };
    let _ = meta;
    let bytes = match fs::read(p) {
        Ok(b) => b,
        Err(_) => return 0,
    };
    match global_avatar_store().lock() {
        Ok(mut g) => g.load_ttav(&bytes) as i32,
        Err(_) => 0,
    }
}

pub fn avatar_get(key: &str) -> Option<String> {
    global_avatar_store().lock().ok()?.get(key)
}

pub fn avatar_lookup(key: &str) -> AvatarLookup {
    match global_avatar_store().lock() {
        Ok(mut g) => g.lookup(key),
        Err(_) => AvatarLookup::Miss,
    }
}

pub fn avatar_mark_failed(key: &str) {
    if let Ok(mut g) = global_avatar_store().lock() {
        g.mark_failed(key);
    }
}

pub fn avatar_put(key: &str, url: &str) -> bool {
    match global_avatar_store().lock() {
        Ok(mut g) => g.put(key, url),
        Err(_) => false,
    }
}

pub fn avatar_flush_file(path: &str) -> bool {
    let blob = match global_avatar_store().lock() {
        Ok(mut g) => {
            if !g.dirty {
                return true;
            }
            let b = g.pack_ttav();
            g.dirty = false;
            b
        }
        Err(_) => return false,
    };
    let ok = write_file_atomic(Path::new(path), &blob);
    if !ok {
        if let Ok(mut g) = global_avatar_store().lock() {
            g.dirty = true;
        }
    }
    ok
}

pub fn avatar_trim(max_entries: usize) {
    if let Ok(mut g) = global_avatar_store().lock() {
        g.trim(max_entries);
    }
}

pub fn avatar_stats() -> [i64; 2] {
    match global_avatar_store().lock() {
        Ok(g) => g.stats(),
        Err(_) => [0, 0],
    }
}

// ============================================================================
// 3. Direct Zero-Copy Rust File I/O for TTFC Cache Files
// ============================================================================

/// Packs `payload` into a CRC32-verified LZ-compressed TTFC blob and writes it atomically in Rust,
/// avoiding allocating the compressed blob on the Java heap.
pub fn save_ttfc_file(path: &str, saved_at_ms: i64, payload: &[u8]) -> bool {
    if path.is_empty() || payload.len() > (MAX_CACHE_FILE_BYTES as usize) {
        return false;
    }
    let blob = pack_feed_blob(saved_at_ms, payload);
    write_file_atomic(Path::new(path), &blob)
}

/// Reads a TTFC file directly in Rust, verifies CRC32, and LZ-decompresses in native memory,
/// returning only the final raw payload to Java (eliminating 2/3 of intermediate Java byte[]).
pub fn load_ttfc_file(path: &str) -> Option<(i64, Vec<u8>)> {
    if path.is_empty() {
        return None;
    }
    let p = Path::new(path);
    let meta = fs::metadata(p).ok()?;
    if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_CACHE_FILE_BYTES {
        return None;
    }
    let blob = fs::read(p).ok()?;
    unpack_feed_blob(&blob)
}

pub(crate) fn write_file_atomic(dest: &Path, data: &[u8]) -> bool {
    use std::sync::atomic::{AtomicU64, Ordering};
    static TMP_SEQ: AtomicU64 = AtomicU64::new(1);

    if let Some(parent) = dest.parent() {
        if !parent.as_os_str().is_empty() && !parent.exists() {
            if fs::create_dir_all(parent).is_err() {
                return false;
            }
        }
    }
    let mut tmp = PathBuf::from(dest.as_os_str());
    let pid = std::process::id();
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let suffix = format!(".{}.{}.tmp", pid, seq);
    tmp.as_mut_os_string().push(suffix);

    if fs::write(&tmp, data).is_err() {
        let _ = fs::remove_file(&tmp);
        return false;
    }
    if fs::rename(&tmp, dest).is_ok() {
        return true;
    }
    // Cross-FS / Windows overwrite fallback
    let ok = fs::write(dest, data).is_ok();
    let _ = fs::remove_file(&tmp);
    ok
}
