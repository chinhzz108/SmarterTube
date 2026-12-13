//! Off-heap Single-Video Disk-Ring Stream Cache Index, URL Parser & ISO BMFF `sidx` Locator.
//!
//! Designed for TubeTube's 2-tier RAM + Flash playback architecture:
//! - Keeps ExoPlayer's Java heap RAM tiny (~12-16 MB) while prefetching 3-10+ minutes ahead
//!   for 1080p/1440p VODs directly onto internal Flash (`SimpleCache`).
//! - Zero-regex byte scanning of YouTube `/videoplayback` URLs for `itag`, `clen`, `dur`, `mime`.
//! - Coalesced byte-range interval tracker (`< 8 KB` native RAM) bound strictly to one active
//!   video generation (`generation: i64`) so switching videos or leaving the app cancels stale
//!   prefetches instantaneously.
//! - Zero-alloc ISO BMFF `sidx` box parser for exact MP4 segment byte-to-timestamp mapping,
//!   with smooth monotonic anchor+residual projection fallback for WebM (VP9/Opus).

use std::fs::File;
use std::io::{BufReader, Read, Seek, SeekFrom};
use std::sync::{Mutex, OnceLock};

use crate::fnv1a_64;

const MAX_SIDX_ENTRIES: usize = 16_384;
const MAX_SPANS_PER_TRACK: usize = 4_096;

/// Parsed metadata extracted from a YouTube `/videoplayback` stream URI.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct ParsedStreamUrl {
    pub is_cacheable_vod: bool,
    pub itag: i32,
    pub clen: i64,
    pub dur_ms: i64,
    pub is_audio: bool,
    pub has_explicit_range: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SidxEntry {
    pub byte_end: u64,
    pub time_end_ms: u64,
}

#[derive(Debug, Default)]
struct TrackState {
    itag: i32,
    clen: u64,
    dur_ms: u64,
    /// Sorted, non-overlapping, coalesced byte intervals `[start, end)`.
    spans: Vec<(u64, u64)>,
    total_bytes: u64,
    /// Optional exact MP4 `sidx` byte_end -> time_end_ms mapping.
    sidx: Vec<SidxEntry>,
}

impl TrackState {
    fn reset(&mut self, new_itag: i32) {
        self.itag = new_itag;
        self.clen = 0;
        self.dur_ms = 0;
        self.spans.clear();
        self.total_bytes = 0;
        self.sidx.clear();
    }

    fn record_span(&mut self, start: u64, end: u64) {
        if end <= start {
            return;
        }
        // Fast path: appending at or past the tail (common sequential prefetch case).
        if let Some(last) = self.spans.last_mut() {
            if start >= last.0 && start <= last.1 {
                if end > last.1 {
                    self.total_bytes += end - last.1;
                    last.1 = end;
                }
                return;
            }
            if start > last.1 {
                if self.spans.len() < MAX_SPANS_PER_TRACK {
                    self.spans.push((start, end));
                    self.total_bytes += end - start;
                }
                return;
            }
        }

        // General sorted interval insertion + coalescing.
        let idx = self.spans.partition_point(|&(s, _)| s < start);
        self.spans.insert(idx, (start, end));

        let mut merged: Vec<(u64, u64)> = Vec::with_capacity(self.spans.len());
        let mut total = 0u64;
        for &(s, e) in &self.spans {
            if let Some(prev) = merged.last_mut() {
                if s <= prev.1 {
                    if e > prev.1 {
                        total += e - prev.1;
                        prev.1 = e;
                    }
                    continue;
                }
            }
            if merged.len() < MAX_SPANS_PER_TRACK {
                merged.push((s, e));
                total += e - s;
            }
        }
        self.spans = merged;
        self.total_bytes = total;
    }

    /// Subtracts `[rem_start, rem_end)` from tracked spans (called when SimpleCache LRU evicts a span).
    fn remove_span(&mut self, rem_start: u64, rem_end: u64) {
        if rem_end <= rem_start || self.spans.is_empty() {
            return;
        }
        let mut out: Vec<(u64, u64)> = Vec::with_capacity(self.spans.len() + 1);
        let mut total = 0u64;
        for &(s, e) in &self.spans {
            if e <= rem_start || s >= rem_end {
                out.push((s, e));
                total += e - s;
            } else {
                if s < rem_start {
                    out.push((s, rem_start));
                    total += rem_start - s;
                }
                if e > rem_end && out.len() < MAX_SPANS_PER_TRACK {
                    out.push((rem_end, e));
                    total += e - rem_end;
                }
            }
        }
        self.spans = out;
        self.total_bytes = total;
    }

    /// Returns the end byte offset of the contiguous cached region starting at (or covering) `from_byte`.
    /// If `from_byte` lies just slightly ahead of the end of a span (within 256 KiB alignment),
    /// or inside a span, returns the span's end; otherwise returns `from_byte`.
    fn contiguous_end_from(&self, from_byte: u64) -> u64 {
        if self.spans.is_empty() {
            return from_byte;
        }
        // Binary search for the first span with `end > from_byte`.
        let idx = self.spans.partition_point(|&(_, e)| e <= from_byte);
        if idx < self.spans.len() {
            let (s, e) = self.spans[idx];
            // Tolerance: ExoPlayer's read head may sit a few KB before the first prefetched chunk
            // boundary (e.g., init/index or next segment alignment). Treat gaps <= 128 KiB as contiguous
            // only if a span begins right at or immediately after `from_byte`.
            if s <= from_byte {
                return e;
            }
            if s.saturating_sub(from_byte) <= 131_072 {
                return e;
            }
        }
        from_byte
    }

    /// Counts cached bytes strictly within `[from_byte .. window_end)`.
    fn cached_bytes_in_window(&self, from_byte: u64, window_end: u64) -> u64 {
        if window_end <= from_byte || self.spans.is_empty() {
            return 0;
        }
        let mut sum = 0u64;
        let idx = self.spans.partition_point(|&(_, e)| e <= from_byte);
        for &(s, e) in &self.spans[idx..] {
            if s >= window_end {
                break;
            }
            let lo = s.max(from_byte);
            let hi = e.min(window_end);
            if hi > lo {
                sum += hi - lo;
            }
        }
        sum
    }

    /// Finds the first uncached byte gap `[gap_start, gap_end)` inside `[from_byte .. window_end)`.
    fn first_gap(&self, from_byte: u64, window_end: u64) -> Option<(u64, u64)> {
        if window_end <= from_byte {
            return None;
        }
        let mut cursor = from_byte;
        let idx = self.spans.partition_point(|&(_, e)| e <= cursor);
        for &(s, e) in &self.spans[idx..] {
            if s >= window_end {
                break;
            }
            if s > cursor {
                return Some((cursor, s.min(window_end)));
            }
            if e > cursor {
                cursor = e;
                if cursor >= window_end {
                    return None;
                }
            }
        }
        if cursor < window_end {
            Some((cursor, window_end))
        } else {
            None
        }
    }

    fn lookup_sidx_time_ms(&self, byte_end: u64) -> Option<u64> {
        if self.sidx.is_empty() {
            return None;
        }
        // Find the last segment whose `byte_end <= byte_end` (guaranteed fully cached!).
        let idx = self.sidx.partition_point(|entry| entry.byte_end <= byte_end);
        if idx == 0 {
            return Some(0);
        }
        Some(self.sidx[idx - 1].time_end_ms)
    }
}

pub struct StreamSpanTracker {
    generation: i64,
    video_id: String,
    video: TrackState,
    audio: TrackState,
}

impl StreamSpanTracker {
    pub fn new() -> Self {
        Self {
            generation: 0,
            video_id: String::new(),
            video: TrackState::default(),
            audio: TrackState::default(),
        }
    }

    pub fn begin_video(&mut self, video_id: &str) -> i64 {
        self.generation = self.generation.wrapping_add(1).max(1);
        self.video_id.clear();
        self.video_id.push_str(video_id);
        self.video.reset(0);
        self.audio.reset(0);
        self.generation
    }

    pub fn clear(&mut self) -> i64 {
        self.generation = self.generation.wrapping_add(1).max(1);
        self.video_id.clear();
        self.video.reset(0);
        self.audio.reset(0);
        self.generation
    }

    pub fn record_span(
        &mut self,
        generation: i64,
        is_audio: bool,
        itag: i32,
        start: u64,
        end: u64,
        clen: u64,
        dur_ms: u64,
    ) -> i64 {
        if generation != self.generation || itag <= 0 {
            return -1;
        }
        let track = if is_audio { &mut self.audio } else { &mut self.video };
        if track.itag != itag {
            track.reset(itag);
        }
        if clen > 0 {
            track.clen = clen;
        }
        if dur_ms > 0 {
            track.dur_ms = dur_ms;
        }
        track.record_span(start, end);
        (self.video.total_bytes + self.audio.total_bytes) as i64
    }

    pub fn remove_span(
        &mut self,
        generation: i64,
        is_audio: bool,
        itag: i32,
        start: u64,
        end: u64,
    ) -> i64 {
        if generation != self.generation || itag <= 0 || end <= start {
            return -1;
        }
        let track = if is_audio { &mut self.audio } else { &mut self.video };
        if track.itag != itag {
            return (self.video.total_bytes + self.audio.total_bytes) as i64;
        }
        if start == 0 && end == i64::MAX as u64 {
            track.spans.clear();
            track.total_bytes = 0;
            track.sidx.clear();
            track.clen = 0;
            track.dur_ms = 0;
        } else {
            track.remove_span(start, end);
        }
        (self.video.total_bytes + self.audio.total_bytes) as i64
    }

    pub fn ingest_sidx_entries(
        &mut self,
        generation: i64,
        is_audio: bool,
        itag: i32,
        entries: Vec<SidxEntry>,
    ) -> i32 {
        if generation != self.generation || itag <= 0 || entries.is_empty() {
            return 0;
        }
        let track = if is_audio { &mut self.audio } else { &mut self.video };
        if track.itag != itag {
            track.reset(itag);
        }
        let count = entries.len() as i32;
        track.sidx = entries;
        count
    }

    pub fn ingest_sidx(
        &mut self,
        generation: i64,
        is_audio: bool,
        itag: i32,
        base_offset: u64,
        bytes: &[u8],
    ) -> i32 {
        if generation != self.generation || itag <= 0 || bytes.len() < 32 {
            return 0;
        }
        let entries = parse_sidx_bytes(bytes, base_offset);
        self.ingest_sidx_entries(generation, is_audio, itag, entries)
    }

    pub fn plan_next_prefetch(
        &self,
        generation: i64,
        is_audio: bool,
        itag: i32,
        cursor_byte: u64,
        max_ahead_bytes: u64,
        chunk_bytes: u64,
        total_budget_bytes: u64,
    ) -> [i64; 2] {
        if generation != self.generation
            || itag <= 0
            || max_ahead_bytes == 0
            || chunk_bytes == 0
            || total_budget_bytes == 0
        {
            return [-1, 0];
        }
        let track = if is_audio { &self.audio } else { &self.video };
        if track.itag != itag || track.clen == 0 || cursor_byte >= track.clen {
            return [-1, 0];
        }
        let window_end = cursor_byte.saturating_add(max_ahead_bytes).min(track.clen);
        // Sliding forward window budget: only count bytes cached AHEAD of `cursor_byte` so
        // long 1h+ 1440p videos keep sliding the Flash ring buffer forward as playback advances
        // while SimpleCache's LRU evictor automatically drops old behind-the-playhead fragments.
        let cached_ahead = track.cached_bytes_in_window(cursor_byte, window_end);
        if cached_ahead >= total_budget_bytes {
            return [-1, 0];
        }
        let remaining_budget = total_budget_bytes - cached_ahead;
        let (gap_start, gap_end) = match track.first_gap(cursor_byte, window_end) {
            Some(g) => g,
            None => return [-1, 0],
        };
        let len = (gap_end - gap_start).min(chunk_bytes).min(remaining_budget);
        if len == 0 {
            return [-1, 0];
        }
        [gap_start as i64, len as i64]
    }

    pub fn compute_disk_buffered_ms(
        &self,
        generation: i64,
        exo_pos_ms: i64,
        exo_buffered_ms: i64,
        duration_ms: i64,
        exo_video_byte_end: i64,
    ) -> i64 {
        let base_buf = exo_buffered_ms.max(exo_pos_ms).max(0);
        if generation != self.generation || self.video.spans.is_empty() || exo_video_byte_end < 0 {
            return base_buf;
        }
        let effective_dur = if duration_ms > 0 {
            duration_ms as u64
        } else {
            self.video.dur_ms
        };
        if effective_dur == 0 {
            return base_buf;
        }
        let exo_byte = exo_video_byte_end as u64;
        let contig_end = self.video.contiguous_end_from(exo_byte);
        if contig_end <= exo_byte {
            return base_buf.min(effective_dur as i64);
        }

        // Exact MP4 `sidx` lookup when available.
        let projected_ms: u64 = if let Some(sidx_ms) = self.video.lookup_sidx_time_ms(contig_end) {
            if self.video.clen > 0 && contig_end >= self.video.clen {
                effective_dur
            } else {
                sidx_ms
            }
        } else if self.video.clen > 0 {
            // Smooth monotonic anchor + residual linear projection for WebM (VP9/Opus) or no-sidx streams.
            if contig_end >= self.video.clen {
                effective_dur
            } else {
                let anchor_ms = (base_buf as u64).min(effective_dur);
                let rem_bytes = self.video.clen.saturating_sub(exo_byte);
                let extra_bytes = contig_end.saturating_sub(exo_byte);
                if rem_bytes == 0 {
                    effective_dur
                } else {
                    let rem_ms = effective_dur.saturating_sub(anchor_ms);
                    let extra_ms = ((extra_bytes as u128) * (rem_ms as u128) / (rem_bytes as u128)) as u64;
                    anchor_ms.saturating_add(extra_ms)
                }
            }
        } else {
            base_buf as u64
        };

        let clamped = projected_ms.min(effective_dur) as i64;
        clamped.max(base_buf).min(effective_dur as i64)
    }

    pub fn stats(&self, generation: i64, exo_video_byte_end: i64) -> [i64; 6] {
        if generation != self.generation {
            return [self.generation, 0, 0, 0, 0, 0];
        }
        let contig = if exo_video_byte_end >= 0 {
            self.video.contiguous_end_from(exo_video_byte_end as u64)
        } else {
            0
        };
        [
            self.generation,
            (self.video.total_bytes + self.audio.total_bytes) as i64,
            self.video.total_bytes as i64,
            self.audio.total_bytes as i64,
            contig as i64,
            self.video.sidx.len() as i64,
        ]
    }
}

fn global_tracker() -> &'static Mutex<StreamSpanTracker> {
    static TRACKER: OnceLock<Mutex<StreamSpanTracker>> = OnceLock::new();
    TRACKER.get_or_init(|| Mutex::new(StreamSpanTracker::new()))
}

pub fn begin_video(video_id: &str) -> i64 {
    match global_tracker().lock() {
        Ok(mut t) => t.begin_video(video_id),
        Err(e) => e.into_inner().begin_video(video_id),
    }
}

pub fn clear_tracker() -> i64 {
    match global_tracker().lock() {
        Ok(mut t) => t.clear(),
        Err(e) => e.into_inner().clear(),
    }
}

pub fn record_span(
    generation: i64,
    is_audio: bool,
    itag: i32,
    start: u64,
    end: u64,
    clen: u64,
    dur_ms: u64,
) -> i64 {
    match global_tracker().lock() {
        Ok(mut t) => t.record_span(generation, is_audio, itag, start, end, clen, dur_ms),
        Err(e) => e.into_inner().record_span(generation, is_audio, itag, start, end, clen, dur_ms),
    }
}

pub fn remove_span(
    generation: i64,
    is_audio: bool,
    itag: i32,
    start: u64,
    end: u64,
) -> i64 {
    match global_tracker().lock() {
        Ok(mut t) => t.remove_span(generation, is_audio, itag, start, end),
        Err(e) => e.into_inner().remove_span(generation, is_audio, itag, start, end),
    }
}

pub fn ingest_sidx(
    generation: i64,
    is_audio: bool,
    itag: i32,
    base_offset: u64,
    bytes: &[u8],
) -> i32 {
    if itag <= 0 || bytes.len() < 32 {
        return 0;
    }
    // Parse untrusted ISO BMFF bytes BEFORE acquiring global_tracker() lock so UI SeekBar
    // ticks can never block behind sidx parsing.
    let entries = parse_sidx_bytes(bytes, base_offset);
    if entries.is_empty() {
        return 0;
    }
    match global_tracker().lock() {
        Ok(mut t) => t.ingest_sidx_entries(generation, is_audio, itag, entries),
        Err(e) => e.into_inner().ingest_sidx_entries(generation, is_audio, itag, entries),
    }
}

pub fn plan_next_prefetch(
    generation: i64,
    is_audio: bool,
    itag: i32,
    cursor_byte: u64,
    max_ahead_bytes: u64,
    chunk_bytes: u64,
    total_budget_bytes: u64,
) -> [i64; 2] {
    match global_tracker().lock() {
        Ok(t) => t.plan_next_prefetch(
            generation,
            is_audio,
            itag,
            cursor_byte,
            max_ahead_bytes,
            chunk_bytes,
            total_budget_bytes,
        ),
        Err(e) => e.into_inner().plan_next_prefetch(
            generation,
            is_audio,
            itag,
            cursor_byte,
            max_ahead_bytes,
            chunk_bytes,
            total_budget_bytes,
        ),
    }
}

pub fn compute_disk_buffered_ms(
    generation: i64,
    exo_pos_ms: i64,
    exo_buffered_ms: i64,
    duration_ms: i64,
    exo_video_byte_end: i64,
) -> i64 {
    match global_tracker().lock() {
        Ok(t) => t.compute_disk_buffered_ms(
            generation,
            exo_pos_ms,
            exo_buffered_ms,
            duration_ms,
            exo_video_byte_end,
        ),
        Err(e) => e.into_inner().compute_disk_buffered_ms(
            generation,
            exo_pos_ms,
            exo_buffered_ms,
            duration_ms,
            exo_video_byte_end,
        ),
    }
}

pub fn tracker_stats(generation: i64, exo_video_byte_end: i64) -> [i64; 6] {
    match global_tracker().lock() {
        Ok(t) => t.stats(generation, exo_video_byte_end),
        Err(e) => e.into_inner().stats(generation, exo_video_byte_end),
    }
}

// ============================================================================
// Zero-Regex YouTube `/videoplayback` URL Parser & Canonical Cache Key Builder
// ============================================================================

#[inline]
fn is_known_audio_itag(itag: i32) -> bool {
    matches!(
        itag,
        139 | 140 | 141 | 171 | 172 | 249 | 250 | 251 | 256 | 258 | 327 | 328 | 338 | 599 | 600
    )
}

#[inline]
fn parse_u64_ascii(s: &[u8]) -> Option<u64> {
    if s.is_empty() {
        return None;
    }
    let mut val = 0u64;
    let mut digits = 0usize;
    for &b in s {
        if !b.is_ascii_digit() {
            break;
        }
        val = val.checked_mul(10)?.checked_add((b - b'0') as u64)?;
        digits += 1;
    }
    if digits == 0 {
        None
    } else {
        Some(val)
    }
}

/// Parses decimal seconds like `"612.401"` or `"300"` directly into milliseconds without float rounding drift.
fn parse_seconds_to_ms(s: &[u8]) -> Option<i64> {
    if s.is_empty() {
        return None;
    }
    let mut whole = 0u64;
    let mut frac = 0u64;
    let mut frac_scale = 1u64;
    let mut seen_dot = false;
    let mut digits = 0usize;
    for &b in s {
        if b == b'.' && !seen_dot {
            seen_dot = true;
            continue;
        }
        if !b.is_ascii_digit() {
            break;
        }
        digits += 1;
        let d = (b - b'0') as u64;
        if !seen_dot {
            whole = whole.checked_mul(10)?.checked_add(d)?;
        } else if frac_scale < 1000 {
            frac = frac * 10 + d;
            frac_scale *= 10;
        }
    }
    if digits == 0 {
        return None;
    }
    let frac_ms = frac * (1000 / frac_scale);
    let total = whole.checked_mul(1000)?.checked_add(frac_ms)?;
    Some(total.min(i64::MAX as u64) as i64)
}

/// Extracts a parameter value from either `?key=val&...` or YouTube path form `/key/val/`.
fn find_url_param<'a>(bytes: &'a [u8], key: &[u8]) -> Option<&'a [u8]> {
    let klen = key.len();
    if bytes.len() <= klen + 1 {
        return None;
    }
    // 1. Query string pass (`?key=val` or `&key=val`)
    if let Some(qpos) = bytes.iter().position(|&b| b == b'?') {
        let mut i = qpos + 1;
        while i < bytes.len() {
            let start = i;
            let mut end = bytes.len();
            let mut eq = None;
            while i < bytes.len() {
                if bytes[i] == b'&' || bytes[i] == b'#' {
                    end = i;
                    i += 1;
                    break;
                }
                if bytes[i] == b'=' && eq.is_none() {
                    eq = Some(i);
                }
                i += 1;
            }
            if let Some(eq_pos) = eq {
                if eq_pos - start == klen && &bytes[start..eq_pos] == key {
                    return Some(&bytes[eq_pos + 1..end]);
                }
            }
        }
    }
    // 2. Path-segment fallback (`/key/val/`)
    let path_end = bytes.iter().position(|&b| b == b'?').unwrap_or(bytes.len());
    let path = &bytes[..path_end];
    let mut i = 0usize;
    while i < path.len() {
        if path[i] == b'/' {
            let seg_start = i + 1;
            let seg_end = path[seg_start..]
                .iter()
                .position(|&b| b == b'/')
                .map(|p| seg_start + p)
                .unwrap_or(path.len());
            if seg_end - seg_start == klen && &path[seg_start..seg_end] == key && seg_end < path.len() {
                let val_start = seg_end + 1;
                let val_end = path[val_start..]
                    .iter()
                    .position(|&b| b == b'/')
                    .map(|p| val_start + p)
                    .unwrap_or(path.len());
                if val_end > val_start {
                    return Some(&path[val_start..val_end]);
                }
            }
            i = seg_end;
        } else {
            i += 1;
        }
    }
    None
}

fn contains_subslice(haystack: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() || needle.len() > haystack.len() {
        return false;
    }
    haystack.windows(needle.len()).any(|w| w == needle)
}

pub fn parse_videoplayback_url(uri: &str) -> ParsedStreamUrl {
    let bytes = uri.as_bytes();
    if bytes.is_empty() || !contains_subslice(bytes, b"/videoplayback") {
        return ParsedStreamUrl::default();
    }
    // Never disk-cache subtitles, playlists, manifests, or live sequence streams.
    if contains_subslice(bytes, b"/api/timedtext")
        || contains_subslice(bytes, b".m3u8")
        || contains_subslice(bytes, b".mpd")
    {
        return ParsedStreamUrl::default();
    }
    let is_live_seq = find_url_param(bytes, b"sq").is_some()
        || matches!(find_url_param(bytes, b"live"), Some(b"1"))
        || matches!(find_url_param(bytes, b"source"), Some(b"yt_live_broadcast"));
    if is_live_seq {
        return ParsedStreamUrl::default();
    }

    let itag = find_url_param(bytes, b"itag")
        .and_then(parse_u64_ascii)
        .map(|v| v.min(i32::MAX as u64) as i32)
        .unwrap_or(0);
    let clen = find_url_param(bytes, b"clen")
        .and_then(parse_u64_ascii)
        .map(|v| v.min(i64::MAX as u64) as i64)
        .unwrap_or(0);
    let dur_ms = find_url_param(bytes, b"dur")
        .and_then(parse_seconds_to_ms)
        .unwrap_or(0);
    let mime_is_audio = find_url_param(bytes, b"mime")
        .map(|m| m.starts_with(b"audio%2F") || m.starts_with(b"audio%2f") || m.starts_with(b"audio/"))
        .unwrap_or(false);
    let is_audio = mime_is_audio || is_known_audio_itag(itag);
    let has_explicit_range = find_url_param(bytes, b"range").is_some();

    ParsedStreamUrl {
        is_cacheable_vod: itag > 0,
        itag,
        clen,
        dur_ms,
        is_audio,
        has_explicit_range,
    }
}

/// Builds a stable single-video canonical `SimpleCache` key that ignores ephemeral CDN tokens
/// (`rn`, `rbuf`, `cpn`, `expire`, `ip`) and avoids `exoplayer-amzn-2.10.6`'s
/// `absoluteStreamPosition` cache-key bug.
pub fn canonical_cache_key(video_id: &str, uri: &str) -> String {
    let parsed = parse_videoplayback_url(uri);
    if parsed.is_cacheable_vod && !video_id.is_empty() && parsed.itag > 0 {
        let xtags_suffix = match find_url_param(uri.as_bytes(), b"xtags") {
            Some(xt) if !xt.is_empty() => format!("_x_{:016x}", fnv1a_64(xt)),
            _ => String::new(),
        };
        if parsed.has_explicit_range {
            if let Some(range) = find_url_param(uri.as_bytes(), b"range") {
                if let Ok(rstr) = std::str::from_utf8(range) {
                    return format!("v_{}_i_{}{}_r_{}", video_id, parsed.itag, xtags_suffix, rstr);
                }
            }
        }
        return format!("v_{}_i_{}{}", video_id, parsed.itag, xtags_suffix);
    }
    let h = fnv1a_64(uri.as_bytes());
    if video_id.is_empty() {
        format!("u_{:016x}", h)
    } else {
        format!("v_{}_u_{:016x}", video_id, h)
    }
}

// ============================================================================
// Zero-Alloc ISO BMFF `sidx` Box Parser (MP4 / AV1 / H.264 / AAC)
// ============================================================================

#[inline]
fn read_be_u16(b: &[u8], off: usize) -> Option<u16> {
    let s = b.get(off..off + 2)?;
    Some(u16::from_be_bytes([s[0], s[1]]))
}

#[inline]
fn read_be_u32(b: &[u8], off: usize) -> Option<u32> {
    let s = b.get(off..off + 4)?;
    Some(u32::from_be_bytes([s[0], s[1], s[2], s[3]]))
}

#[inline]
fn read_be_u64(b: &[u8], off: usize) -> Option<u64> {
    let s = b.get(off..off + 8)?;
    Some(u64::from_be_bytes([
        s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7],
    ]))
}

/// Scans an MP4 initialization/index buffer (read starting at `base_offset` in the file) for a
/// top-level ISO BMFF `sidx` box and extracts exact `(byte_end, time_end_ms)` segment entries.
pub fn parse_sidx_bytes(data: &[u8], base_offset: u64) -> Vec<SidxEntry> {
    let len = data.len();
    if len < 32 {
        return Vec::new();
    }

    // Walk top-level ISO BMFF boxes cleanly first; fall back to scanning for `sidx` tag.
    let mut pos = 0usize;
    let mut sidx_start = None;
    let mut sidx_box_end_local = 0usize;
    let mut sidx_header_size = 8usize;

    while pos.checked_add(8).map_or(false, |end| end <= len) {
        let size32 = match read_be_u32(data, pos) {
            Some(v) => v as usize,
            None => break,
        };
        let box_type = &data[pos + 4..pos + 8];
        let (box_size, hdr_size) = if size32 == 1 {
            let size64 = match read_be_u64(data, pos + 8).and_then(|v| usize::try_from(v).ok()) {
                Some(v) => v,
                None => break,
            };
            (size64, 16usize)
        } else if size32 == 0 {
            (len - pos, 8usize)
        } else {
            (size32, 8usize)
        };
        let box_end = match pos.checked_add(box_size) {
            Some(end) => end,
            None => break,
        };
        if box_size < hdr_size || box_end > len {
            break;
        }
        if box_type == b"sidx" {
            sidx_start = Some(pos);
            sidx_box_end_local = box_end;
            sidx_header_size = hdr_size;
            break;
        }
        pos = box_end;
    }

    let box_pos = match sidx_start {
        Some(p) => p,
        None => return Vec::new(),
    };

    let mut cur = box_pos + sidx_header_size;
    if cur + 12 > sidx_box_end_local {
        return Vec::new();
    }
    let version = data[cur];
    cur += 4; // version(1) + flags(3)
    cur += 4; // reference_ID(4)
    let timescale = match read_be_u32(data, cur) {
        Some(t) if t > 0 => t as u64,
        _ => return Vec::new(),
    };
    cur += 4;

    let (earliest_pts, first_offset) = if version == 0 {
        let ept = match read_be_u32(data, cur) {
            Some(v) => v as u64,
            None => return Vec::new(),
        };
        let fo = match read_be_u32(data, cur + 4) {
            Some(v) => v as u64,
            None => return Vec::new(),
        };
        cur += 8;
        (ept, fo)
    } else if version == 1 {
        let ept = match read_be_u64(data, cur) {
            Some(v) => v,
            None => return Vec::new(),
        };
        let fo = match read_be_u64(data, cur + 8) {
            Some(v) => v,
            None => return Vec::new(),
        };
        cur += 16;
        (ept, fo)
    } else {
        return Vec::new();
    };

    if cur + 4 > sidx_box_end_local {
        return Vec::new();
    }
    cur += 2; // reserved(2)
    let ref_count = match read_be_u16(data, cur) {
        Some(c) => (c as usize).min(MAX_SIDX_ENTRIES),
        None => return Vec::new(),
    };
    cur += 2;

    if ref_count == 0 || cur + ref_count * 12 > sidx_box_end_local {
        return Vec::new();
    }

    let mut out = Vec::with_capacity(ref_count);
    let mut byte_cursor = base_offset
        .saturating_add(sidx_box_end_local as u64)
        .saturating_add(first_offset);
    let mut time_ticks = earliest_pts;

    for _ in 0..ref_count {
        let ref_word = match read_be_u32(data, cur) {
            Some(v) => v,
            None => break,
        };
        let subseg_dur = match read_be_u32(data, cur + 4) {
            Some(v) => v as u64,
            None => break,
        };
        cur += 12; // ref_type+size(4), subseg_dur(4), sap_flags(4)
        let ref_type = (ref_word >> 31) & 1;
        let ref_size = (ref_word & 0x7FFF_FFFF) as u64;
        byte_cursor = byte_cursor.saturating_add(ref_size);
        if ref_type == 0 {
            time_ticks = time_ticks.saturating_add(subseg_dur);
            let time_end_ms = ((time_ticks as u128) * 1000u128 / (timescale as u128)) as u64;
            out.push(SidxEntry {
                byte_end: byte_cursor,
                time_end_ms,
            });
        }
    }
    out
}

// ============================================================================
// Zero-Alloc Streaming SABR UMP File Scanner (seeks past MEDIA payloads!)
// ============================================================================

const UMP_MEDIA_HEADER: u32 = 20;
const UMP_MEDIA: u32 = 21;
const UMP_MEDIA_END: u32 = 22;
const UMP_NEXT_REQUEST_POLICY: u32 = 35;
const UMP_SABR_REDIRECT: u32 = 43;
const UMP_SABR_ERROR: u32 = 44;
const UMP_RELOAD_PLAYER_RESPONSE: u32 = 46;
const UMP_SABR_CONTEXT_UPDATE: u32 = 57;
const UMP_STREAM_PROTECTION_STATUS: u32 = 58;
const UMP_SABR_CONTEXT_SENDING_POLICY: u32 = 59;
const UMP_END_OF_TRACK: u32 = 62;

pub const UMP_FLAG_REDIRECT: i64 = 1;
pub const UMP_FLAG_ERROR: i64 = 2;
pub const UMP_FLAG_RELOAD: i64 = 4;
pub const UMP_FLAG_END_OF_TRACK: i64 = 8;
pub const UMP_FLAG_ATT_PENDING: i64 = 16;

/// Reads a YouTube UMP variable-length integer (1..5 bytes, matching `UMPDecoder.java`)
/// and returns `(value, bytes_consumed)`.
fn read_ump_varint_counted<R: Read>(r: &mut R) -> Option<(u32, u64)> {
    let mut first = [0u8; 1];
    if r.read_exact(&mut first).is_err() {
        return None;
    }
    let b0 = first[0] as u32;
    let size: usize = if b0 < 128 {
        1
    } else if b0 < 192 {
        2
    } else if b0 < 224 {
        3
    } else if b0 < 240 {
        4
    } else {
        5
    };
    let (mut result, mut shift) = if size != 5 {
        let sh = 8 - size;
        let mask = (1u32 << sh) - 1;
        (b0 & mask, sh)
    } else {
        (0u32, 0usize)
    };
    let mut tail = [0u8; 4];
    let rem = size - 1;
    if rem > 0 {
        if r.read_exact(&mut tail[..rem]).is_err() {
            return None;
        }
        for &b in &tail[..rem] {
            result |= (b as u32) << shift;
            shift += 8;
        }
    }
    Some((result, size as u64))
}

/// Reads a standard protobuf base-128 varint from `buf[*pos..]`.
fn read_proto_varint(buf: &[u8], pos: &mut usize) -> Option<u64> {
    let mut result = 0u64;
    let mut shift = 0u32;
    while *pos < buf.len() && shift < 64 {
        let b = buf[*pos];
        *pos += 1;
        result |= ((b & 0x7F) as u64) << shift;
        if (b & 0x80) == 0 {
            return Some(result);
        }
        shift += 7;
    }
    None
}

fn skip_proto_field(buf: &[u8], pos: &mut usize, wire_type: u32) -> bool {
    match wire_type {
        0 => read_proto_varint(buf, pos).is_some(),
        1 => {
            if *pos + 8 <= buf.len() {
                *pos += 8;
                true
            } else {
                false
            }
        }
        2 => {
            if let Some(len) = read_proto_varint(buf, pos) {
                if let Ok(l) = usize::try_from(len) {
                    if l <= buf.len().saturating_sub(*pos) {
                        *pos += l;
                        return true;
                    }
                }
            }
            false
        }
        5 => {
            if *pos + 4 <= buf.len() {
                *pos += 4;
                true
            } else {
                false
            }
        }
        _ => false,
    }
}

#[derive(Default)]
struct ParsedMediaHeader {
    header_id: u32,
    itag: i32,
    is_init_seg: bool,
    seq: i64,
    start_ms: i64,
    has_start_ms: bool,
    duration_ms: i64,
    has_duration_ms: bool,
    tr_start_ticks: i64,
    tr_dur_ticks: i64,
    tr_timescale: i64,
}

fn parse_time_range(buf: &[u8]) -> Option<(i64, i64, i64)> {
    let mut pos = 0usize;
    let mut start_ticks = 0i64;
    let mut dur_ticks = 0i64;
    let mut timescale = 0i64;
    while pos < buf.len() {
        let tag = read_proto_varint(buf, &mut pos)?;
        let field = (tag >> 3) as u32;
        let wire = (tag & 7) as u32;
        match (field, wire) {
            (1, 0) => start_ticks = read_proto_varint(buf, &mut pos)? as i64,
            (2, 0) => dur_ticks = read_proto_varint(buf, &mut pos)? as i64,
            (3, 0) => timescale = read_proto_varint(buf, &mut pos)? as i64,
            _ => {
                if !skip_proto_field(buf, &mut pos, wire) {
                    return None;
                }
            }
        }
    }
    Some((start_ticks, dur_ticks, timescale))
}

fn parse_media_header_proto(buf: &[u8]) -> Option<ParsedMediaHeader> {
    let mut h = ParsedMediaHeader::default();
    let mut pos = 0usize;
    while pos < buf.len() {
        let tag = read_proto_varint(buf, &mut pos)?;
        let field = (tag >> 3) as u32;
        let wire = (tag & 7) as u32;
        match (field, wire) {
            (1, 0) => {
                h.header_id = read_proto_varint(buf, &mut pos)? as u32;
            }
            (3, 0) => h.itag = read_proto_varint(buf, &mut pos)? as i32,
            (8, 0) => h.is_init_seg = read_proto_varint(buf, &mut pos)? != 0,
            (9, 0) => h.seq = read_proto_varint(buf, &mut pos)? as i64,
            (11, 0) => {
                h.start_ms = read_proto_varint(buf, &mut pos)? as i64;
                h.has_start_ms = true;
            }
            (12, 0) => {
                h.duration_ms = read_proto_varint(buf, &mut pos)? as i64;
                h.has_duration_ms = true;
            }
            (15, 2) => {
                let len = read_proto_varint(buf, &mut pos)?;
                let l = usize::try_from(len).ok()?;
                if l > buf.len().saturating_sub(pos) {
                    return None;
                }
                let (st, dt, ts) = parse_time_range(&buf[pos..pos + l])?;
                h.tr_start_ticks = st;
                h.tr_dur_ticks = dt;
                h.tr_timescale = ts;
                pos += l;
            }
            _ => {
                if !skip_proto_field(buf, &mut pos, wire) {
                    return None;
                }
            }
        }
    }
    Some(h)
}

fn parse_next_request_policy_backoff_ms(buf: &[u8]) -> i64 {
    let mut pos = 0usize;
    while pos < buf.len() {
        let tag = match read_proto_varint(buf, &mut pos) {
            Some(t) => t,
            None => break,
        };
        let field = (tag >> 3) as u32;
        let wire = (tag & 7) as u32;
        if field == 4 && wire == 0 {
            return read_proto_varint(buf, &mut pos).unwrap_or(0) as i64;
        }
        if !skip_proto_field(buf, &mut pos, wire) {
            break;
        }
    }
    0
}

fn parse_stream_protection_status(buf: &[u8]) -> i64 {
    let mut pos = 0usize;
    while pos < buf.len() {
        let tag = match read_proto_varint(buf, &mut pos) {
            Some(t) => t,
            None => break,
        };
        let field = (tag >> 3) as u32;
        let wire = (tag & 7) as u32;
        if field == 1 && wire == 0 {
            return read_proto_varint(buf, &mut pos).unwrap_or(0) as i64;
        }
        if !skip_proto_field(buf, &mut pos, wire) {
            break;
        }
    }
    0
}

/// Scans a SABR UMP response file directly on Flash, seeking straight over multi-megabyte `MEDIA`
/// payloads (`partId == 21`) so scanning a 15 MB response takes < 0.1 ms and ~4 KB RAM.
///
/// Returns `[seg_count, first_seq, last_seq, min_start_ms, max_end_ms, last_seg_start_ms,
///          last_seg_dur_ms, backoff_ms, control_flags]`.
pub fn scan_ump_file(path: &str, expected_itag: i32) -> [i64; 9] {
    let file = match File::open(path) {
        Ok(f) => f,
        Err(_) => return [0; 9],
    };
    let file_len = file.metadata().map(|m| m.len()).unwrap_or(0);
    if file_len == 0 {
        return [0; 9];
    }
    let mut reader = BufReader::with_capacity(4096, file);
    let mut seg_count = 0i64;
    let mut first_seq = i64::MAX;
    let mut last_seq = -1i64;
    let mut min_start_ms = i64::MAX;
    let mut max_end_ms = -1i64;
    let mut last_seg_start_ms = -1i64;
    let mut last_seg_dur_ms = 0i64;
    let mut backoff_ms = 0i64;
    let mut control_flags = 0i64;
    let mut scratch = Vec::with_capacity(256);
    let mut pos = 0u64;

    loop {
        if pos >= file_len {
            break;
        }
        let (part_id, id_bytes) = match read_ump_varint_counted(&mut reader) {
            Some(v) => v,
            None => {
                control_flags |= UMP_FLAG_ERROR;
                break;
            }
        };
        pos = pos.saturating_add(id_bytes);
        let (part_size_u32, size_bytes) = match read_ump_varint_counted(&mut reader) {
            Some(v) => v,
            None => {
                control_flags |= UMP_FLAG_ERROR;
                break;
            }
        };
        pos = pos.saturating_add(size_bytes);
        let part_size = part_size_u32 as u64;
        // Strict EOF check: POSIX lseek(SEEK_CUR) silently succeeds past EOF, which would
        // otherwise validate truncated SABR .ump files and crash ExoPlayer with EOFException.
        let part_end = match pos.checked_add(part_size) {
            Some(end) if end <= file_len => end,
            _ => {
                control_flags |= UMP_FLAG_ERROR;
                break;
            }
        };
        match part_id {
            UMP_MEDIA_HEADER => {
                if part_size > 4096 {
                    control_flags |= UMP_FLAG_ERROR;
                    break;
                }
                scratch.resize(part_size as usize, 0);
                if reader.read_exact(&mut scratch).is_err() {
                    control_flags |= UMP_FLAG_ERROR;
                    break;
                }
                pos = part_end;
                let mh = match parse_media_header_proto(&scratch) {
                    Some(m) => m,
                    None => {
                        control_flags |= UMP_FLAG_ERROR;
                        break;
                    }
                };
                if !mh.is_init_seg && (expected_itag <= 0 || mh.itag == expected_itag) {
                    let start_ms = if mh.has_start_ms {
                        mh.start_ms
                    } else if mh.tr_timescale > 0 {
                        ((mh.tr_start_ticks as i128) * 1000 / (mh.tr_timescale as i128)) as i64
                    } else {
                        0
                    };
                    let dur_ms = if mh.has_duration_ms && mh.duration_ms > 0 {
                        mh.duration_ms
                    } else if mh.tr_timescale > 0 && mh.tr_dur_ticks > 0 {
                        ((mh.tr_dur_ticks as i128) * 1000 / (mh.tr_timescale as i128)) as i64
                    } else {
                        0
                    };
                    if dur_ms > 0 && mh.seq > 0 {
                        seg_count += 1;
                        if mh.seq < first_seq {
                            first_seq = mh.seq;
                        }
                        if mh.seq >= last_seq {
                            last_seq = mh.seq;
                            last_seg_start_ms = start_ms;
                            last_seg_dur_ms = dur_ms;
                        }
                        if start_ms < min_start_ms {
                            min_start_ms = start_ms;
                        }
                        let end_ms = start_ms.saturating_add(dur_ms);
                        if end_ms > max_end_ms {
                            max_end_ms = end_ms;
                        }
                    }
                }
            }
            UMP_NEXT_REQUEST_POLICY if part_size <= 4096 => {
                scratch.resize(part_size as usize, 0);
                if reader.read_exact(&mut scratch).is_err() {
                    control_flags |= UMP_FLAG_ERROR;
                    break;
                }
                pos = part_end;
                let b = parse_next_request_policy_backoff_ms(&scratch);
                if b > backoff_ms {
                    backoff_ms = b;
                }
            }
            UMP_SABR_REDIRECT => {
                control_flags |= UMP_FLAG_REDIRECT;
                if reader.seek(SeekFrom::Current(part_size as i64)).is_err() {
                    control_flags |= UMP_FLAG_ERROR;
                    break;
                }
                pos = part_end;
            }
            UMP_SABR_ERROR => {
                control_flags |= UMP_FLAG_ERROR;
                if reader.seek(SeekFrom::Current(part_size as i64)).is_err() {
                    break;
                }
                pos = part_end;
            }
            UMP_RELOAD_PLAYER_RESPONSE => {
                control_flags |= UMP_FLAG_RELOAD;
                if reader.seek(SeekFrom::Current(part_size as i64)).is_err() {
                    control_flags |= UMP_FLAG_ERROR;
                    break;
                }
                pos = part_end;
            }
            UMP_STREAM_PROTECTION_STATUS if part_size <= 4096 => {
                scratch.resize(part_size as usize, 0);
                if reader.read_exact(&mut scratch).is_err() {
                    control_flags |= UMP_FLAG_ERROR;
                    break;
                }
                pos = part_end;
                match parse_stream_protection_status(&scratch) {
                    // Status 2 == ATTESTATION_PENDING: pause background prefetch until live stream gets OK.
                    2 => control_flags |= UMP_FLAG_ATT_PENDING,
                    // Status 3 == ATTESTATION_REQUIRED: server rejects media delivery for this session.
                    3 => control_flags |= UMP_FLAG_ERROR,
                    _ => {}
                }
            }
            UMP_END_OF_TRACK => {
                control_flags |= UMP_FLAG_END_OF_TRACK;
                if reader.seek(SeekFrom::Current(part_size as i64)).is_err() {
                    control_flags |= UMP_FLAG_ERROR;
                    break;
                }
                pos = part_end;
            }
            _ => {
                // Fast seek straight past multi-MB MEDIA payloads (partId == 21) & unknown parts!
                if reader.seek(SeekFrom::Current(part_size as i64)).is_err() {
                    control_flags |= UMP_FLAG_ERROR;
                    break;
                }
                pos = part_end;
            }
        }
    }

    if seg_count == 0 {
        first_seq = -1;
        min_start_ms = -1;
    }
    [
        seg_count,
        first_seq,
        last_seq,
        min_start_ms,
        max_end_ms,
        last_seg_start_ms,
        last_seg_dur_ms,
        backoff_ms,
        control_flags,
    ]
}

/// Plans zero-copy contiguous `[offset, length]` file byte ranges for seeking directly to
/// `target_time_ms` inside a multi-segment cached SABR `.ump` file without extracting or decoding
/// earlier segments. Preserves all init segments, non-media metadata parts, and every segment
/// whose end time exceeds `target_time_ms - 250ms`.
///
/// Returns an empty vector if no segments can be skipped, if no matching segments would remain,
/// or if the file is malformed (signaling the caller to safely read the entire file sequentially).
pub fn plan_ump_seek_ranges(path: &str, expected_itag: i32, target_time_ms: i64) -> Vec<i64> {
    plan_ump_slice_ranges(path, expected_itag, target_time_ms, 0)
}

/// Plans zero-copy contiguous `[offset, length]` file byte ranges skipping a contiguous prefix
/// of obsolete segments inside a multi-segment cached SABR `.ump` file:
/// - When `min_seq > 0` (sequential Flash cache hit overlapping already-queued segments): skips
///   leading segments with `seq < min_seq` so `SampleQueue` never receives duplicate/regressed
///   segments.
/// - When `min_seq <= 0` (user seek): skips leading segments whose `end_ms <= target_time_ms - 250`.
///
/// Strictly enforces prefix-only skipping (never creates mid-stream gaps), treats proto3-omitted
/// `header_id` as `0` (matching `SabrProcessor.processMediaHeader()`), clears `skipped_header_ids`
/// on every kept header (including init / other-itag headers) and on skipped `UMP_MEDIA_END`,
/// and returns empty on any malformed/oversized header or empty `MEDIA`/`MEDIA_END` part.
pub fn plan_ump_slice_ranges(
    path: &str,
    expected_itag: i32,
    target_time_ms: i64,
    min_seq: i64,
) -> Vec<i64> {
    plan_ump_window_ranges(path, expected_itag, target_time_ms, min_seq, 0)
}

/// Plans zero-copy contiguous `[offset, length]` file byte ranges selecting a bounded window of
/// segments from a multi-segment cached SABR `.ump` file:
/// - Skips leading segments before `min_seq` (when `min_seq > 0`) or with
///   `end_ms <= target_time_ms - 250` (when `min_seq <= 0 && target_time_ms > 0`).
/// - When `max_window_ms > 0`, stops keeping further matching-itag segments once the kept window
///   reaches `max_window_ms` (always keeping at least 1 segment), so ExoPlayer's `SampleQueue`
///   never gulps 20+ MB from a single cached `.ump` file and starves the companion track.
/// - Drops `UMP_END_OF_TRACK` whenever trailing segments were omitted so slicing an early window
///   out of a tail file never triggers premature EOS.
/// - Strips stale session control parts (`NEXT_REQUEST_POLICY`, `SABR_REDIRECT`,
///   `STREAM_PROTECTION_STATUS`, `SABR_ERROR`, `SABR_CONTEXT_UPDATE`,
///   `SABR_CONTEXT_SENDING_POLICY`, `RELOAD_PLAYER_RESPONSE`) right at range-planning time.
pub fn plan_ump_window_ranges(
    path: &str,
    expected_itag: i32,
    target_time_ms: i64,
    min_seq: i64,
    max_window_ms: i64,
) -> Vec<i64> {
    if min_seq <= 0 && target_time_ms <= 0 && max_window_ms <= 0 {
        return Vec::new();
    }
    let file = match File::open(path) {
        Ok(f) => f,
        Err(_) => return Vec::new(),
    };
    let file_len = file.metadata().map(|m| m.len()).unwrap_or(0);
    if file_len == 0 {
        return Vec::new();
    }
    let cutoff_ms = target_time_ms.saturating_sub(250);
    let mut reader = BufReader::with_capacity(4096, file);
    let mut scratch = Vec::with_capacity(256);
    let mut skipped_header_ids: Vec<u32> = Vec::with_capacity(16);
    let mut ranges: Vec<(u64, u64)> = Vec::with_capacity(16);
    let mut skipped_segments = 0usize;
    let mut skipped_trailing = 0usize;
    let mut kept_segments = 0usize;
    let mut kept_duration_ms = 0i64;
    let mut pos = 0u64;

    loop {
        if pos >= file_len {
            break;
        }
        let part_start = pos;
        let (part_id, id_bytes) = match read_ump_varint_counted(&mut reader) {
            Some(v) => v,
            None => return Vec::new(),
        };
        pos = pos.saturating_add(id_bytes);
        let (part_size_u32, size_bytes) = match read_ump_varint_counted(&mut reader) {
            Some(v) => v,
            None => return Vec::new(),
        };
        pos = pos.saturating_add(size_bytes);
        let part_size = part_size_u32 as u64;
        let part_end = match pos.checked_add(part_size) {
            Some(end) if end <= file_len => end,
            _ => return Vec::new(),
        };

        let keep_part = match part_id {
            UMP_MEDIA_HEADER => {
                if part_size > 4096 {
                    return Vec::new();
                }
                scratch.resize(part_size as usize, 0);
                if reader.read_exact(&mut scratch).is_err() {
                    return Vec::new();
                }
                pos = part_end;
                let mh = match parse_media_header_proto(&scratch) {
                    Some(m) => m,
                    None => return Vec::new(),
                };
                if !mh.is_init_seg && (expected_itag <= 0 || mh.itag == expected_itag) {
                    let dur_ms = if mh.has_duration_ms && mh.duration_ms > 0 {
                        mh.duration_ms
                    } else if mh.tr_timescale > 0 && mh.tr_dur_ticks > 0 {
                        ((mh.tr_dur_ticks as i128) * 1000 / (mh.tr_timescale as i128)) as i64
                    } else {
                        0
                    };
                    let mut is_trailing_skip = false;
                    let should_skip = if kept_segments > 0 {
                        if max_window_ms > 0 && kept_duration_ms >= max_window_ms {
                            is_trailing_skip = true;
                            true
                        } else {
                            false
                        }
                    } else if min_seq > 0 {
                        if mh.seq <= 0 {
                            return Vec::new();
                        }
                        mh.seq < min_seq
                    } else if target_time_ms > 0 {
                        let start_ms = if mh.has_start_ms {
                            mh.start_ms
                        } else if mh.tr_timescale > 0 {
                            ((mh.tr_start_ticks as i128) * 1000 / (mh.tr_timescale as i128)) as i64
                        } else {
                            0
                        };
                        if dur_ms <= 0 {
                            // Cannot verify prefix continuity without segment duration.
                            return Vec::new();
                        }
                        let end_ms = start_ms.saturating_add(dur_ms);
                        end_ms <= cutoff_ms
                    } else {
                        false
                    };
                    if should_skip {
                        if !skipped_header_ids.contains(&mh.header_id) {
                            skipped_header_ids.push(mh.header_id);
                        }
                        skipped_segments += 1;
                        if is_trailing_skip {
                            skipped_trailing += 1;
                        }
                        false
                    } else {
                        // Unconditionally clear reused header_id (including proto3 default 0).
                        skipped_header_ids.retain(|&id| id != mh.header_id);
                        kept_segments += 1;
                        kept_duration_ms = kept_duration_ms.saturating_add(dur_ms.max(1));
                        true
                    }
                } else {
                    // Init segments and non-matching companion tracks are always kept; clear
                    // any previously skipped header_id that this kept header reuses so its
                    // MEDIA/MEDIA_END parts are not silently dropped.
                    skipped_header_ids.retain(|&id| id != mh.header_id);
                    true
                }
            }
            UMP_MEDIA | UMP_MEDIA_END => {
                if part_size == 0 {
                    return Vec::new();
                }
                let (hdr_id, hdr_bytes) = match read_ump_varint_counted(&mut reader) {
                    Some(v) => v,
                    None => return Vec::new(),
                };
                if hdr_bytes > part_size {
                    return Vec::new();
                }
                let rem = part_size - hdr_bytes;
                if rem > 0 && reader.seek(SeekFrom::Current(rem as i64)).is_err() {
                    return Vec::new();
                }
                pos = part_end;
                let was_skipped = skipped_header_ids.contains(&hdr_id);
                if was_skipped && part_id == UMP_MEDIA_END {
                    skipped_header_ids.retain(|&id| id != hdr_id);
                }
                !was_skipped
            }
            UMP_NEXT_REQUEST_POLICY
            | UMP_SABR_REDIRECT
            | UMP_STREAM_PROTECTION_STATUS
            | UMP_SABR_ERROR
            | UMP_SABR_CONTEXT_UPDATE
            | UMP_SABR_CONTEXT_SENDING_POLICY
            | UMP_RELOAD_PLAYER_RESPONSE => {
                if part_size > 0 && reader.seek(SeekFrom::Current(part_size as i64)).is_err() {
                    return Vec::new();
                }
                pos = part_end;
                false
            }
            UMP_END_OF_TRACK => {
                if part_size > 0 && reader.seek(SeekFrom::Current(part_size as i64)).is_err() {
                    return Vec::new();
                }
                pos = part_end;
                // Only preserve END_OF_TRACK when this slice includes the tail of the file!
                skipped_trailing == 0
            }
            _ => {
                if part_size > 0 && reader.seek(SeekFrom::Current(part_size as i64)).is_err() {
                    return Vec::new();
                }
                pos = part_end;
                true
            }
        };

        if keep_part {
            let part_len = part_end - part_start;
            if let Some(last) = ranges.last_mut() {
                if last.0 + last.1 == part_start {
                    last.1 += part_len;
                } else {
                    ranges.push((part_start, part_len));
                }
            } else {
                ranges.push((part_start, part_len));
            }
        }
    }

    if skipped_segments == 0 || kept_segments == 0 || ranges.is_empty() {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(ranges.len() * 2);
    for (off, len) in ranges {
        out.push(off as i64);
        out.push(len as i64);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_youtube_videoplayback_query_and_path_urls() {
        let vp9_1440p = "https://rr3---sn-8pxuuxa.googlevideo.com/videoplayback?expire=1796999999&ei=abc&itag=308&source=youtube&clen=482910440&dur=612.401&mime=video%2Fwebm&rn=4&rbuf=12000";
        let p = parse_videoplayback_url(vp9_1440p);
        assert!(p.is_cacheable_vod);
        assert_eq!(p.itag, 308);
        assert_eq!(p.clen, 482_910_440);
        assert_eq!(p.dur_ms, 612_401);
        assert!(!p.is_audio);
        assert!(!p.has_explicit_range);
        assert_eq!(canonical_cache_key("dQw4w9WgXcQ", vp9_1440p), "v_dQw4w9WgXcQ_i_308");

        let opus = "https://rr3---sn-8pxuuxa.googlevideo.com/videoplayback?itag=251&clen=9821120&dur=612.4&mime=audio%2Fwebm";
        let pa = parse_videoplayback_url(opus);
        assert!(pa.is_cacheable_vod);
        assert!(pa.is_audio);
        assert_eq!(pa.itag, 251);
        assert_eq!(pa.dur_ms, 612_400);

        // Live & subtitles must NOT be cached
        let live = "https://rr3.googlevideo.com/videoplayback?itag=303&source=yt_live_broadcast&sq=1234";
        assert!(!parse_videoplayback_url(live).is_cacheable_vod);
        let sub = "https://www.youtube.com/api/timedtext?v=abc&lang=vi";
        assert!(!parse_videoplayback_url(sub).is_cacheable_vod);
    }

    #[test]
    fn coalesces_spans_plans_gaps_and_enforces_budget() {
        let mut tracker = StreamSpanTracker::new();
        let gen = tracker.begin_video("vidA");
        // Initial read [0..2MB]
        tracker.record_span(gen, false, 303, 0, 2_000_000, 100_000_000, 200_000);
        // Simulate an already-cached block further ahead [4MB..6MB]
        tracker.record_span(gen, false, 303, 4_000_000, 6_000_000, 100_000_000, 200_000);

        // First gap starting at 1MB must be [2MB..3MB] (clamped to 1MB chunk)
        let plan1 = tracker.plan_next_prefetch(gen, false, 303, 1_000_000, 20_000_000, 1_000_000, 50_000_000);
        assert_eq!(plan1, [2_000_000, 1_000_000]);

        // Fill [2MB..4MB] -> merges into single contiguous [0..6MB] span!
        tracker.record_span(gen, false, 303, 2_000_000, 4_000_000, 100_000_000, 200_000);
        assert_eq!(tracker.video.spans.len(), 1);
        assert_eq!(tracker.video.spans[0], (0, 6_000_000));

        // Next gap skips cleanly past 6MB
        let plan2 = tracker.plan_next_prefetch(gen, false, 303, 1_000_000, 20_000_000, 1_000_000, 50_000_000);
        assert_eq!(plan2, [6_000_000, 1_000_000]);

        // Budget enforcement (sliding ahead of cursor=1MB: 5MB already cached ahead [1MB..6MB]):
        // Remaining budget ahead is only 250_000 bytes when total_budget_bytes = 5_250_000.
        let plan3 = tracker.plan_next_prefetch(gen, false, 303, 1_000_000, 20_000_000, 1_000_000, 5_250_000);
        assert_eq!(plan3, [6_000_000, 250_000]);

        // Ahead budget exhausted (5MB ahead >= 5MB budget)
        let plan4 = tracker.plan_next_prefetch(gen, false, 303, 1_000_000, 20_000_000, 1_000_000, 5_000_000);
        assert_eq!(plan4, [-1, 0]);

        // Sliding window: as playhead advances to 4MB, only 2MB [4MB..6MB] remain ahead -> resumes prefetching!
        let plan5 = tracker.plan_next_prefetch(gen, false, 303, 4_000_000, 20_000_000, 1_000_000, 5_000_000);
        assert_eq!(plan5, [6_000_000, 1_000_000]);
    }

    #[test]
    fn switching_itag_or_video_resets_stale_spans() {
        let mut tracker = StreamSpanTracker::new();
        let gen1 = tracker.begin_video("vid1");
        tracker.record_span(gen1, false, 136, 0, 10_000_000, 50_000_000, 100_000);
        assert_eq!(tracker.video.total_bytes, 10_000_000);

        // Quality upgrade 720p (136) -> 1440p60 (308) resets old video track spans cleanly
        tracker.record_span(gen1, false, 308, 2_000_000, 3_000_000, 200_000_000, 100_000);
        assert_eq!(tracker.video.itag, 308);
        assert_eq!(tracker.video.total_bytes, 1_000_000);

        // Video switch invalidates old generation
        let gen2 = tracker.begin_video("vid2");
        assert!(gen2 > gen1);
        assert_eq!(tracker.record_span(gen1, false, 308, 0, 1000, 10_000, 10_000), -1);
        assert_eq!(tracker.plan_next_prefetch(gen1, false, 308, 0, 10_000, 1000, 10_000), [-1, 0]);
    }

    #[test]
    fn computes_anchor_residual_and_sidx_disk_buffered_ms() {
        let mut tracker = StreamSpanTracker::new();
        let gen = tracker.begin_video("vid_proj");
        // 10-minute (600_000ms) 1440p60 video, 600 MB total (1 MB/s)
        // ExoPlayer RAM buffer reached byte 20MB (20_000ms); disk prefetcher cached up to 320MB!
        tracker.record_span(gen, false, 308, 0, 320_000_000, 600_000_000, 600_000);
        let ms = tracker.compute_disk_buffered_ms(gen, 5_000, 20_000, 600_000, 20_000_000);
        // 20_000 + (300/580) * 580_000 = 320_000 ms (5m20s!)
        assert_eq!(ms, 320_000);

        // Build a synthetic v0 ISO BMFF `sidx` box with 3 x 5s segments of 1_000_000 bytes each
        let mut box_bytes = Vec::new();
        // 8 header + 4 ver/flags + 4 refId + 4 timescale + 8 ept/firstOff + 4 res/count + 3*12 = 68 bytes
        let box_size: u32 = 68;
        box_bytes.extend_from_slice(&box_size.to_be_bytes());
        box_bytes.extend_from_slice(b"sidx");
        box_bytes.extend_from_slice(&0u32.to_be_bytes()); // v0
        box_bytes.extend_from_slice(&1u32.to_be_bytes()); // refId
        box_bytes.extend_from_slice(&1000u32.to_be_bytes()); // timescale = 1000 Hz
        box_bytes.extend_from_slice(&0u32.to_be_bytes()); // earliest_pts = 0
        box_bytes.extend_from_slice(&0u32.to_be_bytes()); // first_offset = 0
        box_bytes.extend_from_slice(&0u16.to_be_bytes()); // reserved
        box_bytes.extend_from_slice(&3u16.to_be_bytes()); // 3 refs
        for _ in 0..3 {
            box_bytes.extend_from_slice(&1_000_000u32.to_be_bytes()); // size = 1 MB
            box_bytes.extend_from_slice(&5_000u32.to_be_bytes()); // dur = 5000 ms
            box_bytes.extend_from_slice(&0u32.to_be_bytes()); // sap
        }
        let gen_mp4 = tracker.begin_video("vid_mp4");
        tracker.record_span(gen_mp4, false, 137, 0, 2_500_068, 3_000_068, 15_000);
        let parsed = tracker.ingest_sidx(gen_mp4, false, 137, 0, &box_bytes);
        assert_eq!(parsed, 3);
        // Contiguous byte 2_500_068 covers 2 full segments (ends at 2_000_068 -> 10_000 ms)
        let exact_ms = tracker.compute_disk_buffered_ms(gen_mp4, 1_000, 5_000, 15_000, 1_000_068);
        assert_eq!(exact_ms, 10_000);
    }

    fn write_ump_varint(out: &mut Vec<u8>, v: u32) {
        if v < 128 {
            out.push(v as u8);
        } else if v < 16_384 {
            out.push(((v & 0x3F) as u8) | 0x80);
            out.push((v >> 6) as u8);
        } else {
            out.push(((v & 0x1F) as u8) | 0xC0);
            out.push(((v >> 5) & 0xFF) as u8);
            out.push((v >> 13) as u8);
        }
    }

    fn write_proto_varint(out: &mut Vec<u8>, mut v: u64) {
        while v >= 0x80 {
            out.push(((v as u8) & 0x7F) | 0x80);
            v >>= 7;
        }
        out.push(v as u8);
    }

    #[test]
    fn scans_sabr_ump_file_skipping_media_payloads_and_extracts_timing_and_backoff() {
        let mut ump = Vec::new();
        // Segment 4 (15000..20000ms) + Segment 5 (20000..25000ms) for itag=303 (1080p60)
        for (seq, start_ms, dur_ms) in [(4u64, 15_000u64, 5_000u64), (5u64, 20_000u64, 5_000u64)] {
            let mut mh = Vec::new();
            // field 3 = itag(303)
            mh.push((3 << 3) | 0);
            write_proto_varint(&mut mh, 303);
            // field 9 = seq
            mh.push((9 << 3) | 0);
            write_proto_varint(&mut mh, seq);
            // field 11 = start_ms
            mh.push((11 << 3) | 0);
            write_proto_varint(&mut mh, start_ms);
            // field 12 = duration_ms
            mh.push((12 << 3) | 0);
            write_proto_varint(&mut mh, dur_ms);

            write_ump_varint(&mut ump, UMP_MEDIA_HEADER);
            write_ump_varint(&mut ump, mh.len() as u32);
            ump.extend_from_slice(&mh);

            // Large MEDIA payload (part 21, 100 KB) — skipped via seek without heap reading!
            write_ump_varint(&mut ump, 21);
            write_ump_varint(&mut ump, 100_000);
            ump.extend(std::iter::repeat(0xAA).take(100_000));
        }

        // NEXT_REQUEST_POLICY (part 35) with field 4 backoff_time_ms = 750
        let mut nrp = Vec::new();
        nrp.push((4 << 3) | 0);
        write_proto_varint(&mut nrp, 750);
        write_ump_varint(&mut ump, UMP_NEXT_REQUEST_POLICY);
        write_ump_varint(&mut ump, nrp.len() as u32);
        ump.extend_from_slice(&nrp);

        // END_OF_TRACK (part 62)
        write_ump_varint(&mut ump, UMP_END_OF_TRACK);
        write_ump_varint(&mut ump, 0);

        let dir = std::env::temp_dir().join("tubetube_sabr_ump_test");
        let _ = std::fs::create_dir_all(&dir);
        let fpath = dir.join("chunk_303.ump");
        std::fs::write(&fpath, &ump).unwrap();

        let meta = scan_ump_file(&fpath.to_string_lossy(), 303);
        assert_eq!(meta[0], 2); // 2 segments
        assert_eq!(meta[1], 4); // first_seq
        assert_eq!(meta[2], 5); // last_seq
        assert_eq!(meta[3], 15_000); // min_start_ms
        assert_eq!(meta[4], 25_000); // max_end_ms
        assert_eq!(meta[5], 20_000); // last_seg_start_ms
        assert_eq!(meta[6], 5_000); // last_seg_dur_ms
        assert_eq!(meta[7], 750); // backoff_ms
        assert_eq!(meta[8], UMP_FLAG_END_OF_TRACK);

        // Mismatched itag filter returns 0 segments
        let wrong = scan_ump_file(&fpath.to_string_lossy(), 251);
        assert_eq!(wrong[0], 0);

        // Regression test [P0-3/P1-3]: truncated MEDIA payload must set UMP_FLAG_ERROR
        let trunc_path = dir.join("trunc_303.ump");
        std::fs::write(&trunc_path, &ump[..ump.len() - 500]).unwrap();
        let trunc_meta = scan_ump_file(&trunc_path.to_string_lossy(), 303);
        assert_ne!(trunc_meta[8] & UMP_FLAG_ERROR, 0);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn parse_sidx_rejects_overflowing_size64_without_infinite_loop() {
        let mut malicious = Vec::new();
        // ftyp box of size 16
        malicious.extend_from_slice(&16u32.to_be_bytes());
        malicious.extend_from_slice(b"ftyp");
        malicious.extend_from_slice(&[0u8; 8]);
        // free box with size32=1, size64=u64::MAX - 15 (would wrap pos+size to 0 in release builds!)
        malicious.extend_from_slice(&1u32.to_be_bytes());
        malicious.extend_from_slice(b"free");
        malicious.extend_from_slice(&(u64::MAX - 15).to_be_bytes());
        let entries = parse_sidx_bytes(&malicious, 0);
        assert!(entries.is_empty());
    }

    #[test]
    fn canonical_key_separates_audio_xtags_and_remove_span_subtracts_evicted_bytes() {
        let en = "https://rr1.googlevideo.com/videoplayback?itag=251&clen=4000000&mime=audio%2Fwebm&xtags=acont%3Doriginal%3Alang%3Den";
        let vi = "https://rr1.googlevideo.com/videoplayback?itag=251&clen=4100000&mime=audio%2Fwebm&xtags=acont%3Ddubbed%3Alang%3Dvi";
        assert_ne!(
            canonical_cache_key("abc123", en),
            canonical_cache_key("abc123", vi)
        );

        let mut tracker = StreamSpanTracker::new();
        let gen = tracker.begin_video("abc123");
        tracker.record_span(gen, false, 303, 0, 10_000_000, 20_000_000, 60_000);
        tracker.remove_span(gen, false, 303, 0, 4_000_000);
        let plan = tracker.plan_next_prefetch(gen, false, 303, 0, 8_000_000, 1_000_000, 8_000_000);
        assert_eq!(plan[0], 0);
        assert_eq!(plan[1], 1_000_000);
    }

    #[test]
    fn plans_zero_copy_ump_seek_ranges_skipping_earlier_segments() {
        let mut ump = Vec::new();
        // Leading FORMAT_INITIALIZATION_METADATA (part 42) — always preserved!
        write_ump_varint(&mut ump, 42);
        write_ump_varint(&mut ump, 4);
        ump.extend_from_slice(&[1, 2, 3, 4]);
        let after_meta_pos = ump.len();

        let mut seg_starts = Vec::new();
        // 4 segments: [10..15s], [15..20s], [20..25s], [25..30s] with header_ids 1..4
        for (idx, (hdr_id, seq, start_ms, dur_ms)) in [
            (1u64, 3u64, 10_000u64, 5_000u64),
            (2u64, 4u64, 15_000u64, 5_000u64),
            (3u64, 5u64, 20_000u64, 5_000u64),
            (4u64, 6u64, 25_000u64, 5_000u64),
        ]
        .iter()
        .enumerate()
        {
            seg_starts.push(ump.len());
            let mut mh = Vec::new();
            mh.push((1 << 3) | 0); // header_id
            write_proto_varint(&mut mh, *hdr_id);
            mh.push((3 << 3) | 0); // itag
            write_proto_varint(&mut mh, 303);
            mh.push((9 << 3) | 0); // seq
            write_proto_varint(&mut mh, *seq);
            mh.push((11 << 3) | 0); // start_ms
            write_proto_varint(&mut mh, *start_ms);
            mh.push((12 << 3) | 0); // duration_ms
            write_proto_varint(&mut mh, *dur_ms);

            write_ump_varint(&mut ump, UMP_MEDIA_HEADER);
            write_ump_varint(&mut ump, mh.len() as u32);
            ump.extend_from_slice(&mh);

            let mut media = Vec::new();
            write_ump_varint(&mut media, *hdr_id as u32);
            media.extend(std::iter::repeat((0x10 + idx) as u8).take(8_192));
            write_ump_varint(&mut ump, UMP_MEDIA);
            write_ump_varint(&mut ump, media.len() as u32);
            ump.extend_from_slice(&media);

            let mut mend = Vec::new();
            write_ump_varint(&mut mend, *hdr_id as u32);
            write_ump_varint(&mut ump, UMP_MEDIA_END);
            write_ump_varint(&mut ump, mend.len() as u32);
            ump.extend_from_slice(&mend);
        }

        let dir = std::env::temp_dir().join("tubetube_sabr_seek_slice_test");
        let _ = std::fs::create_dir_all(&dir);
        let fpath = dir.join("multi_303.ump");
        std::fs::write(&fpath, &ump).unwrap();

        // Seeking to 22_000ms must skip segments 1 (10..15s) and 2 (15..20s), keeping meta + seg 3 & 4!
        let ranges = plan_ump_seek_ranges(&fpath.to_string_lossy(), 303, 22_000);
        assert_eq!(ranges.len(), 4); // 2 contiguous ranges: [0..after_meta_pos] and [seg_starts[2]..end]
        assert_eq!(ranges[0], 0);
        assert_eq!(ranges[1], after_meta_pos as i64);
        assert_eq!(ranges[2], seg_starts[2] as i64);
        assert_eq!(ranges[3], (ump.len() - seg_starts[2]) as i64);

        // Seeking into the first segment (11_000ms) skips nothing -> returns empty (read whole file).
        assert!(plan_ump_seek_ranges(&fpath.to_string_lossy(), 303, 11_000).is_empty());

        // Seeking past all segments (35_000ms) leaves 0 kept segments -> returns empty safe fallback.
        assert!(plan_ump_seek_ranges(&fpath.to_string_lossy(), 303, 35_000).is_empty());

        // Sequential Flash cache hit overlapping seq 3..4 (wantedSeq = 5) slices to meta + seq 5..6!
        let seq_ranges = plan_ump_slice_ranges(&fpath.to_string_lossy(), 303, 20_000, 5);
        assert_eq!(seq_ranges.len(), 4);
        assert_eq!(seq_ranges[0], 0);
        assert_eq!(seq_ranges[1], after_meta_pos as i64);
        assert_eq!(seq_ranges[2], seg_starts[2] as i64);
        assert_eq!(seq_ranges[3], (ump.len() - seg_starts[2]) as i64);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn plan_ump_slice_handles_omitted_header_id_zero_and_reused_init_header_id() {
        let mut ump = Vec::new();
        let mut seg_starts = Vec::new();

        // Seg 0 [10..15s]: proto3 default header_id = 0 OMITTED on wire!
        seg_starts.push(ump.len());
        {
            let mut mh = Vec::new();
            mh.push((3 << 3) | 0);
            write_proto_varint(&mut mh, 303);
            mh.push((9 << 3) | 0);
            write_proto_varint(&mut mh, 1);
            mh.push((11 << 3) | 0);
            write_proto_varint(&mut mh, 10_000);
            mh.push((12 << 3) | 0);
            write_proto_varint(&mut mh, 5_000);
            write_ump_varint(&mut ump, UMP_MEDIA_HEADER);
            write_ump_varint(&mut ump, mh.len() as u32);
            ump.extend_from_slice(&mh);

            let mut media = Vec::new();
            write_ump_varint(&mut media, 0);
            media.extend_from_slice(&[0xAA; 128]);
            write_ump_varint(&mut ump, UMP_MEDIA);
            write_ump_varint(&mut ump, media.len() as u32);
            ump.extend_from_slice(&media);

            let mut mend = Vec::new();
            write_ump_varint(&mut mend, 0);
            write_ump_varint(&mut ump, UMP_MEDIA_END);
            write_ump_varint(&mut ump, mend.len() as u32);
            ump.extend_from_slice(&mend);
        }

        // Later mid-stream init segment reusing header_id = 0 (omitted) MUST keep its MEDIA & MEDIA_END!
        let init_start = ump.len();
        {
            let mut mh = Vec::new();
            mh.push((3 << 3) | 0);
            write_proto_varint(&mut mh, 303);
            mh.push((8 << 3) | 0);
            write_proto_varint(&mut mh, 1); // is_init_seg = true
            write_ump_varint(&mut ump, UMP_MEDIA_HEADER);
            write_ump_varint(&mut ump, mh.len() as u32);
            ump.extend_from_slice(&mh);

            let mut media = Vec::new();
            write_ump_varint(&mut media, 0);
            media.extend_from_slice(&[0xBB; 64]);
            write_ump_varint(&mut ump, UMP_MEDIA);
            write_ump_varint(&mut ump, media.len() as u32);
            ump.extend_from_slice(&media);

            let mut mend = Vec::new();
            write_ump_varint(&mut mend, 0);
            write_ump_varint(&mut ump, UMP_MEDIA_END);
            write_ump_varint(&mut ump, mend.len() as u32);
            ump.extend_from_slice(&mend);
        }

        // Kept media segment [15..20s] reusing header_id = 0 (omitted)
        {
            let mut mh = Vec::new();
            mh.push((3 << 3) | 0);
            write_proto_varint(&mut mh, 303);
            mh.push((9 << 3) | 0);
            write_proto_varint(&mut mh, 2);
            mh.push((11 << 3) | 0);
            write_proto_varint(&mut mh, 15_000);
            mh.push((12 << 3) | 0);
            write_proto_varint(&mut mh, 5_000);
            write_ump_varint(&mut ump, UMP_MEDIA_HEADER);
            write_ump_varint(&mut ump, mh.len() as u32);
            ump.extend_from_slice(&mh);

            let mut media = Vec::new();
            write_ump_varint(&mut media, 0);
            media.extend_from_slice(&[0xCC; 128]);
            write_ump_varint(&mut ump, UMP_MEDIA);
            write_ump_varint(&mut ump, media.len() as u32);
            ump.extend_from_slice(&media);

            let mut mend = Vec::new();
            write_ump_varint(&mut mend, 0);
            write_ump_varint(&mut ump, UMP_MEDIA_END);
            write_ump_varint(&mut ump, mend.len() as u32);
            ump.extend_from_slice(&mend);
        }

        let dir = std::env::temp_dir().join("tubetube_sabr_hdr0_test");
        let _ = std::fs::create_dir_all(&dir);
        let fpath = dir.join("hdr0.ump");
        std::fs::write(&fpath, &ump).unwrap();

        // Seeking to 17_000ms skips Seg 0 cleanly and keeps ONE contiguous range [init_start..end]
        // including ALL parts of the reused header_id=0 init & kept media segments!
        let ranges = plan_ump_seek_ranges(&fpath.to_string_lossy(), 303, 17_000);
        assert_eq!(ranges, vec![init_start as i64, (ump.len() - init_start) as i64]);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn rejects_truncated_proto_varints_oversized_header_and_empty_media_parts() {
        // Truncated varint inside start_ms field (tag 11, wire 0, incomplete continuation byte 0x80)
        assert!(parse_media_header_proto(&[(11 << 3) | 0, 0x80]).is_none());

        let dir = std::env::temp_dir().join("tubetube_sabr_malformed_test");
        let _ = std::fs::create_dir_all(&dir);

        // Oversized MEDIA_HEADER (> 4096 B) must set UMP_FLAG_ERROR in scan_ump_file
        let mut oversized = Vec::new();
        write_ump_varint(&mut oversized, UMP_MEDIA_HEADER);
        write_ump_varint(&mut oversized, 4097);
        oversized.extend(std::iter::repeat(0u8).take(4097));
        let p_over = dir.join("oversized.ump");
        std::fs::write(&p_over, &oversized).unwrap();
        let meta = scan_ump_file(&p_over.to_string_lossy(), 303);
        assert_ne!(meta[8] & UMP_FLAG_ERROR, 0);
        assert!(plan_ump_seek_ranges(&p_over.to_string_lossy(), 303, 10_000).is_empty());

        // 0-byte UMP_MEDIA part must safely bail out in plan_ump_slice_ranges
        let mut empty_media = Vec::new();
        write_ump_varint(&mut empty_media, UMP_MEDIA);
        write_ump_varint(&mut empty_media, 0);
        let p_empty = dir.join("empty_media.ump");
        std::fs::write(&p_empty, &empty_media).unwrap();
        assert!(plan_ump_seek_ranges(&p_empty.to_string_lossy(), 303, 10_000).is_empty());

        // Full-track wipe via remove_span(0, i64::MAX) clears spans & sidx for same-itag xtags switch
        let mut tracker = StreamSpanTracker::new();
        let gen = tracker.begin_video("vidXtags");
        tracker.record_span(gen, true, 251, 0, 8_000_000, 12_000_000, 60_000);
        tracker.ingest_sidx_entries(
            gen,
            true,
            251,
            vec![SidxEntry { byte_end: 1000, time_end_ms: 5000 }],
        );
        assert_eq!(tracker.remove_span(gen, true, 251, 0, i64::MAX as u64), 0);
        assert!(tracker.audio.spans.is_empty());
        assert!(tracker.audio.sidx.is_empty());
        assert_eq!(tracker.audio.clen, 0);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn window_slicing_caps_multi_segment_chunks_strips_controls_and_guards_eot() {
        let mut ump = Vec::new();
        // Leading NEXT_REQUEST_POLICY (35) and STREAM_PROTECTION_STATUS (58, pending=2) -> must be stripped
        write_ump_varint(&mut ump, UMP_NEXT_REQUEST_POLICY);
        write_ump_varint(&mut ump, 4);
        ump.extend_from_slice(&[0x08, 0x01, 0x20, 0x64]);
        write_ump_varint(&mut ump, UMP_STREAM_PROTECTION_STATUS);
        write_ump_varint(&mut ump, 2);
        ump.extend_from_slice(&[0x08, 0x02]); // status = ATTESTATION_PENDING (2)

        // FORMAT_INITIALIZATION_METADATA (42) -> must be preserved
        let meta_start = ump.len();
        write_ump_varint(&mut ump, 42);
        write_ump_varint(&mut ump, 4);
        ump.extend_from_slice(&[1, 2, 3, 4]);
        let meta_end = ump.len();

        // 6 segments (5s each = 30s total)
        let mut seg_bounds = Vec::new();
        for seq in 1u64..=6u64 {
            let s_start = ump.len();
            let mut mh = Vec::new();
            mh.push((1 << 3) | 0);
            write_proto_varint(&mut mh, seq);
            mh.push((3 << 3) | 0);
            write_proto_varint(&mut mh, 251);
            mh.push((9 << 3) | 0);
            write_proto_varint(&mut mh, seq);
            mh.push((11 << 3) | 0);
            write_proto_varint(&mut mh, (seq - 1) * 5_000);
            mh.push((12 << 3) | 0);
            write_proto_varint(&mut mh, 5_000);
            write_ump_varint(&mut ump, UMP_MEDIA_HEADER);
            write_ump_varint(&mut ump, mh.len() as u32);
            ump.extend_from_slice(&mh);

            let mut media = Vec::new();
            write_ump_varint(&mut media, seq as u32);
            media.extend_from_slice(&[0x55; 256]);
            write_ump_varint(&mut ump, UMP_MEDIA);
            write_ump_varint(&mut ump, media.len() as u32);
            ump.extend_from_slice(&media);

            let mut mend = Vec::new();
            write_ump_varint(&mut mend, seq as u32);
            write_ump_varint(&mut ump, UMP_MEDIA_END);
            write_ump_varint(&mut ump, mend.len() as u32);
            ump.extend_from_slice(&mend);
            seg_bounds.push((s_start, ump.len()));
        }

        // Trailing END_OF_TRACK (62)
        let eot_start = ump.len();
        write_ump_varint(&mut ump, UMP_END_OF_TRACK);
        write_ump_varint(&mut ump, 0);
        let eot_end = ump.len();

        let dir = std::env::temp_dir().join("tubetube_sabr_window_test");
        let _ = std::fs::create_dir_all(&dir);
        let fpath = dir.join("song_251.ump");
        std::fs::write(&fpath, &ump).unwrap();

        // scan_ump_file flags ATTESTATION_PENDING (2) via UMP_FLAG_ATT_PENDING (without UMP_FLAG_ERROR)
        // and detects END_OF_TRACK
        let meta = scan_ump_file(&fpath.to_string_lossy(), 251);
        assert_eq!(meta[0], 6);
        assert_eq!(meta[8] & UMP_FLAG_ERROR, 0);
        assert_ne!(meta[8] & UMP_FLAG_ATT_PENDING, 0);
        assert_ne!(meta[8] & UMP_FLAG_END_OF_TRACK, 0);

        // STREAM_PROTECTION_STATUS == OK (1) sets NEITHER UMP_FLAG_ATT_PENDING NOR UMP_FLAG_ERROR
        let mut ok_sps = Vec::new();
        write_ump_varint(&mut ok_sps, UMP_STREAM_PROTECTION_STATUS);
        write_ump_varint(&mut ok_sps, 2);
        ok_sps.extend_from_slice(&[0x08, 0x01]);
        let p_ok = dir.join("att_ok.ump");
        std::fs::write(&p_ok, &ok_sps).unwrap();
        let ok_meta = scan_ump_file(&p_ok.to_string_lossy(), 251);
        assert_eq!(ok_meta[8] & (UMP_FLAG_ATT_PENDING | UMP_FLAG_ERROR), 0);

        // First 10s window (seq 1..2): keeps meta + seg 1..2, strips controls + seg 3..6 + END_OF_TRACK!
        let w1 = plan_ump_window_ranges(&fpath.to_string_lossy(), 251, 0, 1, 10_000);
        assert_eq!(w1, vec![meta_start as i64, (seg_bounds[1].1 - meta_start) as i64]);

        // Tail 10s window (seq 5..6): keeps meta + seg 5..6 + END_OF_TRACK!
        let w3 = plan_ump_window_ranges(&fpath.to_string_lossy(), 251, 20_000, 5, 10_000);
        assert_eq!(
            w3,
            vec![
                meta_start as i64,
                (meta_end - meta_start) as i64,
                seg_bounds[4].0 as i64,
                (eot_end - seg_bounds[4].0) as i64,
            ]
        );
        assert!(eot_start < eot_end);

        // STREAM_PROTECTION_STATUS == ATTESTATION_REQUIRED (3) MUST flag UMP_FLAG_ERROR in scan_ump_file
        let mut blocked = Vec::new();
        write_ump_varint(&mut blocked, UMP_STREAM_PROTECTION_STATUS);
        write_ump_varint(&mut blocked, 2);
        blocked.extend_from_slice(&[0x08, 0x03]);
        let p_blk = dir.join("att_req.ump");
        std::fs::write(&p_blk, &blocked).unwrap();
        let blk_meta = scan_ump_file(&p_blk.to_string_lossy(), 251);
        assert_ne!(blk_meta[8] & UMP_FLAG_ERROR, 0);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
