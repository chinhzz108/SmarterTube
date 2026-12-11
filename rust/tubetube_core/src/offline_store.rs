//! Native offline video library scanner & zero-DOM `meta.json` codec.
//!
//! Replaces `OfflineStore.java` + `SavedVideo.java`'s per-second `FileInputStream` + `org.json`
//! + repeated `String.matches()` regexes + duplicate directory walks with a single native Rust
//! filesystem pass (`scan_offline_library`) and atomic JSON writer (`write_saved_video_atomic`).

use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use crate::json_scan::{push_json_string, Scanner};

const TTSV_MAGIC: &[u8; 4] = b"TTSV";
const TTOL_MAGIC: &[u8; 4] = b"TTOL";
const FORMAT_VER: u8 = 1;

static TMP_SEQ: AtomicU64 = AtomicU64::new(1);

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SavedVideoRec {
    pub video_id: String,
    pub title: Option<String>,
    pub author: Option<String>,
    pub duration_sec: i64,
    pub state: String,
    pub reason: Option<String>,
    pub total_bytes: i64,
    pub itag: i32,
    pub max_height: i32,
    pub video_bytes: i64,
    pub audio_itag: i32,
    pub audio_bytes: i64,
    pub quality_label: Option<String>,
    pub created_at: i64,
    pub position_ms: i64,
}

impl Default for SavedVideoRec {
    fn default() -> Self {
        Self {
            video_id: String::new(),
            title: None,
            author: None,
            duration_sec: 0,
            state: "QUEUED".to_string(),
            reason: None,
            total_bytes: -1,
            itag: 0,
            max_height: -1,
            video_bytes: -1,
            audio_itag: 0,
            audio_bytes: -1,
            quality_label: None,
            created_at: 0,
            position_ms: 0,
        }
    }
}

/// Zero-regex `[A-Za-z0-9_-]{1,40}` check matching `OfflineStore.isValidVideoId`.
#[inline]
pub fn is_valid_video_id(s: &str) -> bool {
    let b = s.as_bytes();
    if b.is_empty() || b.len() > 40 {
        return false;
    }
    b.iter()
        .all(|&c| c.is_ascii_alphanumeric() || c == b'_' || c == b'-')
}

/// Zero-DOM streaming parser for `SavedVideo` `meta.json`.
pub fn parse_saved_video_json(json: &[u8]) -> Option<SavedVideoRec> {
    let mut sc = Scanner::new(json);
    sc.skip_ws();
    if !sc.consume(b'{') {
        return None;
    }
    let mut v = SavedVideoRec::default();
    loop {
        sc.skip_ws();
        if sc.consume(b'}') {
            break;
        }
        let key = sc.scan_string_raw()?;
        sc.skip_ws();
        if !sc.consume(b':') {
            return None;
        }
        sc.skip_ws();
        match key {
            b"videoId" => {
                if let Some(s) = sc.read_string_opt()? {
                    v.video_id = s;
                }
            }
            b"title" => v.title = sc.read_string_opt()?,
            b"author" => v.author = sc.read_string_opt()?,
            b"durationSec" => {
                if let Some(n) = sc.read_i64_lenient()? {
                    v.duration_sec = n;
                }
            }
            b"state" => {
                if let Some(s) = sc.read_string_opt()? {
                    v.state = s;
                }
            }
            b"reason" => v.reason = sc.read_string_opt()?,
            b"totalBytes" => {
                if let Some(n) = sc.read_i64_lenient()? {
                    v.total_bytes = n;
                }
            }
            b"itag" => {
                if let Some(n) = sc.read_i64_lenient()? {
                    v.itag = n as i32;
                }
            }
            b"maxHeight" => {
                if let Some(n) = sc.read_i64_lenient()? {
                    v.max_height = n as i32;
                }
            }
            b"videoBytes" => {
                if let Some(n) = sc.read_i64_lenient()? {
                    v.video_bytes = n;
                }
            }
            b"audioItag" => {
                if let Some(n) = sc.read_i64_lenient()? {
                    v.audio_itag = n as i32;
                }
            }
            b"audioBytes" => {
                if let Some(n) = sc.read_i64_lenient()? {
                    v.audio_bytes = n;
                }
            }
            b"qualityLabel" => v.quality_label = sc.read_string_opt()?,
            b"createdAt" => {
                if let Some(n) = sc.read_i64_lenient()? {
                    v.created_at = n;
                }
            }
            b"positionMs" => {
                if let Some(n) = sc.read_i64_lenient()? {
                    v.position_ms = n;
                }
            }
            _ => sc.skip_value()?,
        }
        sc.skip_ws();
        if sc.consume(b',') {
            continue;
        }
        if sc.consume(b'}') {
            break;
        }
        return None;
    }
    if v.video_id.is_empty() {
        return None;
    }
    Some(v)
}

/// Fast UTF-8 JSON serializer matching `SavedVideo.toJson()`.
pub fn encode_saved_video_json(v: &SavedVideoRec) -> Vec<u8> {
    let mut out = Vec::with_capacity(256);
    out.push(b'{');
    let mut first = true;
    let mut push_key = |buf: &mut Vec<u8>, key: &str| {
        if !first {
            buf.push(b',');
        }
        first = false;
        buf.push(b'"');
        buf.extend_from_slice(key.as_bytes());
        buf.extend_from_slice(b"\":");
    };

    push_key(&mut out, "videoId");
    push_json_string(&mut out, &v.video_id);
    if let Some(ref s) = v.title {
        push_key(&mut out, "title");
        push_json_string(&mut out, s);
    }
    if let Some(ref s) = v.author {
        push_key(&mut out, "author");
        push_json_string(&mut out, s);
    }
    push_key(&mut out, "durationSec");
    out.extend_from_slice(v.duration_sec.to_string().as_bytes());
    push_key(&mut out, "state");
    push_json_string(&mut out, &v.state);
    if let Some(ref s) = v.reason {
        push_key(&mut out, "reason");
        push_json_string(&mut out, s);
    }
    push_key(&mut out, "totalBytes");
    out.extend_from_slice(v.total_bytes.to_string().as_bytes());
    push_key(&mut out, "itag");
    out.extend_from_slice(v.itag.to_string().as_bytes());
    push_key(&mut out, "maxHeight");
    out.extend_from_slice(v.max_height.to_string().as_bytes());
    push_key(&mut out, "videoBytes");
    out.extend_from_slice(v.video_bytes.to_string().as_bytes());
    push_key(&mut out, "audioItag");
    out.extend_from_slice(v.audio_itag.to_string().as_bytes());
    push_key(&mut out, "audioBytes");
    out.extend_from_slice(v.audio_bytes.to_string().as_bytes());
    if let Some(ref s) = v.quality_label {
        push_key(&mut out, "qualityLabel");
        push_json_string(&mut out, s);
    }
    push_key(&mut out, "createdAt");
    out.extend_from_slice(v.created_at.to_string().as_bytes());
    push_key(&mut out, "positionMs");
    out.extend_from_slice(v.position_ms.to_string().as_bytes());
    out.push(b'}');
    out
}

/// Reads a single `meta.json` file in Rust and returns a compact `TTSV` binary record.
pub fn read_saved_video_file(meta_path: &str) -> Option<Vec<u8>> {
    if meta_path.is_empty() {
        return None;
    }
    let p = Path::new(meta_path);
    let meta = fs::metadata(p).ok()?;
    if !meta.is_file() || meta.len() == 0 || meta.len() > 256 * 1024 {
        return None;
    }
    let bytes = fs::read(p).ok()?;
    let rec = parse_saved_video_json(&bytes)?;
    let mut out = Vec::with_capacity(128);
    out.extend_from_slice(TTSV_MAGIC);
    out.push(FORMAT_VER);
    write_rec_flat(&mut out, &rec);
    Some(out)
}

/// Decodes a `TTSV` flat record from Java, formats JSON in Rust, and writes atomically with fsync.
pub fn write_saved_video_atomic(meta_path: &str, flat: &[u8]) -> bool {
    if meta_path.is_empty() || flat.len() < 5 || &flat[0..4] != TTSV_MAGIC || flat[4] != FORMAT_VER
    {
        return false;
    }
    let mut pos = 5usize;
    let rec = match read_rec_flat(flat, &mut pos) {
        Some(r) if is_valid_video_id(&r.video_id) => r,
        _ => return false,
    };
    let json = encode_saved_video_json(&rec);
    let dest = Path::new(meta_path);
    if let Some(parent) = dest.parent() {
        if !parent.as_os_str().is_empty() && !parent.exists() {
            if fs::create_dir_all(parent).is_err() {
                return false;
            }
        }
    }
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let mut tmp = PathBuf::from(dest.as_os_str());
    tmp.as_mut_os_string()
        .push(format!(".{}.{}.tmp", std::process::id(), seq));

    let write_ok = (|| -> std::io::Result<()> {
        let mut f = File::create(&tmp)?;
        f.write_all(&json)?;
        let _ = f.sync_all();
        Ok(())
    })();
    if write_ok.is_err() {
        let _ = fs::remove_file(&tmp);
        return false;
    }
    if fs::rename(&tmp, dest).is_ok() {
        return true;
    }
    // Cross-FS / Windows replace fallback
    let _ = fs::remove_file(dest);
    if fs::rename(&tmp, dest).is_ok() {
        return true;
    }
    let fallback = fs::write(dest, &json).is_ok();
    let _ = fs::remove_file(&tmp);
    fallback
}

/// Single native filesystem pass over `<root>`:
/// - Sums `totalUsedBytes` across all entries under `<root>`
/// - Parses each valid `<videoId>/meta.json` via zero-DOM `json_scan`
/// - Stats `video.mp4`, `video.mp4.part`, `audio.m4a`, `audio.m4a.part` (`bytesOnDisk`) and `thumb.jpg`
/// - Sorts newest-first (`createdAt` DESC)
/// - Returns compact `TTOL` v1 binary buffer.
pub fn scan_offline_library(root_path: &str) -> Vec<u8> {
    let mut total_used: i64 = 0;
    let mut items: Vec<(SavedVideoRec, i64, bool)> = Vec::new();
    let root = Path::new(root_path);

    if let Ok(rd) = fs::read_dir(root) {
        for entry in rd.flatten() {
            let path = entry.path();
            let ft = match entry.file_type() {
                Ok(t) => t,
                Err(_) => continue,
            };
            if ft.is_file() {
                if let Ok(m) = entry.metadata() {
                    total_used = total_used.saturating_add(m.len() as i64);
                }
                continue;
            }
            if !ft.is_dir() {
                continue;
            }
            let dir_name = entry.file_name();
            let dir_name_str = dir_name.to_str().unwrap_or("");
            let valid_dir = is_valid_video_id(dir_name_str);

            let mut dir_total: i64 = 0;
            let mut media_bytes: i64 = 0;
            let mut has_thumb = false;
            let mut meta_path: Option<PathBuf> = None;

            if let Ok(kids) = fs::read_dir(&path) {
                for kid in kids.flatten() {
                    let kpath = kid.path();
                    let kft = match kid.file_type() {
                        Ok(t) => t,
                        Err(_) => continue,
                    };
                    if kft.is_dir() {
                        dir_total = dir_total.saturating_add(dir_size_recursive(&kpath, 0));
                        continue;
                    }
                    if !kft.is_file() {
                        continue;
                    }
                    let klen = kid.metadata().map(|m| m.len() as i64).unwrap_or(0);
                    dir_total = dir_total.saturating_add(klen);
                    let kname = kid.file_name();
                    match kname.to_str() {
                        Some("video.mp4") | Some("video.mp4.part") | Some("audio.m4a")
                        | Some("audio.m4a.part") => {
                            media_bytes = media_bytes.saturating_add(klen);
                        }
                        Some("thumb.jpg") => {
                            has_thumb = klen > 0;
                        }
                        Some("meta.json") => {
                            if valid_dir && klen > 0 && klen <= 256 * 1024 {
                                meta_path = Some(kpath);
                            }
                        }
                        _ => {}
                    }
                }
            }
            total_used = total_used.saturating_add(dir_total);

            if let Some(mp) = meta_path {
                if let Ok(bytes) = fs::read(&mp) {
                    if let Some(rec) = parse_saved_video_json(&bytes) {
                        if is_valid_video_id(&rec.video_id) && rec.video_id == dir_name_str {
                            items.push((rec, media_bytes, has_thumb));
                        }
                    }
                }
            }
        }
    }

    // Newest first (`createdAt` DESC), matching `OfflineStore.list()`.
    items.sort_by(|a, b| b.0.created_at.cmp(&a.0.created_at));

    let mut out = Vec::with_capacity(20 + items.len() * 144);
    out.extend_from_slice(TTOL_MAGIC);
    out.push(FORMAT_VER);
    out.extend_from_slice(&total_used.to_le_bytes());
    out.extend_from_slice(&(items.len() as u32).to_le_bytes());
    for (rec, bytes_on_disk, has_thumb) in &items {
        write_rec_flat(&mut out, rec);
        out.extend_from_slice(&bytes_on_disk.to_le_bytes());
        out.push(if *has_thumb { 1 } else { 0 });
    }
    out
}

fn dir_size_recursive(dir: &Path, depth: usize) -> i64 {
    if depth >= 6 {
        return 0;
    }
    let mut sum: i64 = 0;
    if let Ok(rd) = fs::read_dir(dir) {
        for e in rd.flatten() {
            if let Ok(ft) = e.file_type() {
                if ft.is_file() {
                    if let Ok(m) = e.metadata() {
                        sum = sum.saturating_add(m.len() as i64);
                    }
                } else if ft.is_dir() {
                    sum = sum.saturating_add(dir_size_recursive(&e.path(), depth + 1));
                }
            }
        }
    }
    sum
}

fn write_opt_str16(out: &mut Vec<u8>, s: Option<&str>) {
    match s {
        Some(v) => {
            out.push(1);
            let mut len = v.len().min(u16::MAX as usize);
            while len > 0 && !v.is_char_boundary(len) {
                len -= 1;
            }
            out.extend_from_slice(&(len as u16).to_le_bytes());
            out.extend_from_slice(&v.as_bytes()[..len]);
        }
        None => out.push(0),
    }
}

fn read_opt_str16(data: &[u8], pos: &mut usize) -> Option<Option<String>> {
    if *pos >= data.len() {
        return None;
    }
    let present = data[*pos];
    *pos += 1;
    if present == 0 {
        return Some(None);
    }
    if *pos + 2 > data.len() {
        return None;
    }
    let len = u16::from_le_bytes(data[*pos..*pos + 2].try_into().ok()?) as usize;
    *pos += 2;
    if *pos + len > data.len() {
        return None;
    }
    let s = String::from_utf8_lossy(&data[*pos..*pos + len]).into_owned();
    *pos += len;
    Some(Some(s))
}

fn read_i64(data: &[u8], pos: &mut usize) -> Option<i64> {
    if *pos + 8 > data.len() {
        return None;
    }
    let v = i64::from_le_bytes(data[*pos..*pos + 8].try_into().ok()?);
    *pos += 8;
    Some(v)
}

fn read_i32(data: &[u8], pos: &mut usize) -> Option<i32> {
    if *pos + 4 > data.len() {
        return None;
    }
    let v = i32::from_le_bytes(data[*pos..*pos + 4].try_into().ok()?);
    *pos += 4;
    Some(v)
}

fn write_rec_flat(out: &mut Vec<u8>, r: &SavedVideoRec) {
    write_opt_str16(out, Some(&r.video_id));
    write_opt_str16(out, r.title.as_deref());
    write_opt_str16(out, r.author.as_deref());
    out.extend_from_slice(&r.duration_sec.to_le_bytes());
    write_opt_str16(out, Some(&r.state));
    write_opt_str16(out, r.reason.as_deref());
    out.extend_from_slice(&r.total_bytes.to_le_bytes());
    out.extend_from_slice(&r.itag.to_le_bytes());
    out.extend_from_slice(&r.max_height.to_le_bytes());
    out.extend_from_slice(&r.video_bytes.to_le_bytes());
    out.extend_from_slice(&r.audio_itag.to_le_bytes());
    out.extend_from_slice(&r.audio_bytes.to_le_bytes());
    write_opt_str16(out, r.quality_label.as_deref());
    out.extend_from_slice(&r.created_at.to_le_bytes());
    out.extend_from_slice(&r.position_ms.to_le_bytes());
}

fn read_rec_flat(data: &[u8], pos: &mut usize) -> Option<SavedVideoRec> {
    let video_id = read_opt_str16(data, pos)?.unwrap_or_default();
    let title = read_opt_str16(data, pos)?;
    let author = read_opt_str16(data, pos)?;
    let duration_sec = read_i64(data, pos)?;
    let state = read_opt_str16(data, pos)?.unwrap_or_else(|| "QUEUED".to_string());
    let reason = read_opt_str16(data, pos)?;
    let total_bytes = read_i64(data, pos)?;
    let itag = read_i32(data, pos)?;
    let max_height = read_i32(data, pos)?;
    let video_bytes = read_i64(data, pos)?;
    let audio_itag = read_i32(data, pos)?;
    let audio_bytes = read_i64(data, pos)?;
    let quality_label = read_opt_str16(data, pos)?;
    let created_at = read_i64(data, pos)?;
    let position_ms = read_i64(data, pos)?;
    Some(SavedVideoRec {
        video_id,
        title,
        author,
        duration_sec,
        state,
        reason,
        total_bytes,
        itag,
        max_height,
        video_bytes,
        audio_itag,
        audio_bytes,
        quality_label,
        created_at,
        position_ms,
    })
}
