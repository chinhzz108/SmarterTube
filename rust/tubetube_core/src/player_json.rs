//! Zero-DOM single-pass streaming JSON extractor for YouTube InnerTube `/player` responses.
//!
//! Replaces `org.json.JSONObject` (which allocates thousands of `HashMap` and `String` DOM nodes
//! totaling 2-5 MiB of Java heap garbage per 200-400 KiB `/player` payload) with a tight UTF-8
//! byte scanner that skips every irrelevant subtree in O(N) with zero allocations and emits one
//! compact ~250-byte flat binary record.

use crate::json_scan::Scanner;

const PLAYER_MAGIC: u8 = b'P';
const FLAG_LIVE: u8 = 1;

#[derive(Default, Debug, PartialEq, Eq)]
pub struct ParsedOfflinePlayer {
    pub status: String,
    pub reason: String,
    pub video_id: String,
    pub title: String,
    pub author: String,
    pub duration_sec: i64,
    pub live: bool,
    pub thumbnail_url: String,
    pub url: String,
    pub itag: i32,
    pub mime_type: String,
    pub quality_label: String,
    pub height: i32,
    pub content_length: i64,
}

impl ParsedOfflinePlayer {
    pub fn to_flat_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(256 + self.url.len());
        out.push(PLAYER_MAGIC);
        out.push(if self.live { FLAG_LIVE } else { 0 });
        out.extend_from_slice(&self.duration_sec.to_le_bytes());
        out.extend_from_slice(&self.itag.to_le_bytes());
        out.extend_from_slice(&self.height.to_le_bytes());
        out.extend_from_slice(&self.content_length.to_le_bytes());
        write_str(&mut out, &self.status);
        write_str(&mut out, &self.reason);
        write_str(&mut out, &self.video_id);
        write_str(&mut out, &self.title);
        write_str(&mut out, &self.author);
        write_str(&mut out, &self.thumbnail_url);
        write_str(&mut out, &self.url);
        write_str(&mut out, &self.mime_type);
        write_str(&mut out, &self.quality_label);
        out
    }
}

fn write_str(out: &mut Vec<u8>, s: &str) {
    let bytes = s.as_bytes();
    let mut len = bytes.len().min(u16::MAX as usize);
    while len > 0 && len < bytes.len() && (bytes[len] & 0xC0) == 0x80 {
        len -= 1;
    }
    out.extend_from_slice(&(len as u16).to_le_bytes());
    out.extend_from_slice(&bytes[..len]);
}

/// Parses an InnerTube `/player` JSON UTF-8 byte slice into a compact flat binary record.
/// Returns `None` if the input is not a valid top-level JSON object.
pub fn parse_offline_player_json(input: &[u8]) -> Option<Vec<u8>> {
    let parsed = parse_offline_player_struct(input)?;
    Some(parsed.to_flat_bytes())
}

pub fn parse_offline_player_struct(input: &[u8]) -> Option<ParsedOfflinePlayer> {
    let mut sc = Scanner::new(input);
    sc.skip_ws();
    if !sc.consume(b'{') {
        return None;
    }
    let mut r = ParsedOfflinePlayer {
        content_length: -1,
        ..Default::default()
    };

    sc.skip_ws();
    if sc.consume(b'}') {
        return Some(r);
    }

    loop {
        sc.skip_ws();
        let key_span = sc.scan_string_raw()?;
        sc.skip_ws();
        if !sc.consume(b':') {
            return None;
        }
        sc.skip_ws();
        match key_span {
            b"playabilityStatus" => parse_playability_status(&mut sc, &mut r)?,
            b"videoDetails" => parse_video_details(&mut sc, &mut r)?,
            b"streamingData" => parse_streaming_data(&mut sc, &mut r)?,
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
    Some(r)
}

fn parse_playability_status(sc: &mut Scanner<'_>, r: &mut ParsedOfflinePlayer) -> Option<()> {
    if !sc.consume(b'{') {
        return sc.skip_value();
    }
    sc.skip_ws();
    if sc.consume(b'}') {
        return Some(());
    }
    loop {
        sc.skip_ws();
        let key = sc.scan_string_raw()?;
        sc.skip_ws();
        if !sc.consume(b':') {
            return None;
        }
        sc.skip_ws();
        match key {
            b"status" => r.status = sc.read_string_opt()?.unwrap_or_default(),
            b"reason" => r.reason = sc.read_string_opt()?.unwrap_or_default(),
            _ => sc.skip_value()?,
        }
        sc.skip_ws();
        if sc.consume(b',') {
            continue;
        }
        if sc.consume(b'}') {
            return Some(());
        }
        return None;
    }
}

fn parse_video_details(sc: &mut Scanner<'_>, r: &mut ParsedOfflinePlayer) -> Option<()> {
    if !sc.consume(b'{') {
        return sc.skip_value();
    }
    sc.skip_ws();
    if sc.consume(b'}') {
        return Some(());
    }
    let mut is_live = false;
    let mut is_upcoming = false;
    let mut is_live_content = false;
    loop {
        sc.skip_ws();
        let key = sc.scan_string_raw()?;
        sc.skip_ws();
        if !sc.consume(b':') {
            return None;
        }
        sc.skip_ws();
        match key {
            b"videoId" => r.video_id = sc.read_string_opt()?.unwrap_or_default(),
            b"title" => r.title = sc.read_string_opt()?.unwrap_or_default(),
            b"author" => r.author = sc.read_string_opt()?.unwrap_or_default(),
            b"lengthSeconds" => r.duration_sec = sc.read_i64_lenient()?.unwrap_or(0),
            b"isLive" => is_live = sc.read_bool_opt()?.unwrap_or(false),
            b"isUpcoming" => is_upcoming = sc.read_bool_opt()?.unwrap_or(false),
            b"isLiveContent" => is_live_content = sc.read_bool_opt()?.unwrap_or(false),
            b"thumbnail" => parse_thumbnail_obj(sc, r)?,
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
    r.live = is_live || is_upcoming || (is_live_content && r.duration_sec == 0);
    Some(())
}

fn parse_thumbnail_obj(sc: &mut Scanner<'_>, r: &mut ParsedOfflinePlayer) -> Option<()> {
    if !sc.consume(b'{') {
        return sc.skip_value();
    }
    sc.skip_ws();
    if sc.consume(b'}') {
        return Some(());
    }
    loop {
        sc.skip_ws();
        let key = sc.scan_string_raw()?;
        sc.skip_ws();
        if !sc.consume(b':') {
            return None;
        }
        sc.skip_ws();
        if key == b"thumbnails" && sc.consume(b'[') {
            sc.skip_ws();
            if !sc.consume(b']') {
                loop {
                    sc.skip_ws();
                    if sc.consume(b'{') {
                        sc.skip_ws();
                        if !sc.consume(b'}') {
                            loop {
                                sc.skip_ws();
                                let tk = sc.scan_string_raw()?;
                                sc.skip_ws();
                                if !sc.consume(b':') {
                                    return None;
                                }
                                sc.skip_ws();
                                if tk == b"url" {
                                    if let Some(u) = sc.read_string_opt()? {
                                        r.thumbnail_url = u;
                                    }
                                } else {
                                    sc.skip_value()?;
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
                        }
                    } else {
                        sc.skip_value()?;
                    }
                    sc.skip_ws();
                    if sc.consume(b',') {
                        continue;
                    }
                    if sc.consume(b']') {
                        break;
                    }
                    return None;
                }
            }
        } else {
            sc.skip_value()?;
        }
        sc.skip_ws();
        if sc.consume(b',') {
            continue;
        }
        if sc.consume(b'}') {
            return Some(());
        }
        return None;
    }
}

fn parse_streaming_data(sc: &mut Scanner<'_>, r: &mut ParsedOfflinePlayer) -> Option<()> {
    if !sc.consume(b'{') {
        return sc.skip_value();
    }
    sc.skip_ws();
    if sc.consume(b'}') {
        return Some(());
    }
    loop {
        sc.skip_ws();
        let key = sc.scan_string_raw()?;
        sc.skip_ws();
        if !sc.consume(b':') {
            return None;
        }
        sc.skip_ws();
        if key == b"formats" && sc.consume(b'[') {
            parse_formats_array(sc, r)?;
        } else {
            sc.skip_value()?;
        }
        sc.skip_ws();
        if sc.consume(b',') {
            continue;
        }
        if sc.consume(b'}') {
            return Some(());
        }
        return None;
    }
}

fn parse_formats_array(sc: &mut Scanner<'_>, r: &mut ParsedOfflinePlayer) -> Option<()> {
    sc.skip_ws();
    if sc.consume(b']') {
        return Some(());
    }
    loop {
        sc.skip_ws();
        if sc.consume(b'{') {
            let mut url = String::new();
            let mut mime = String::new();
            let mut height = 0i32;
            let mut itag = 0i32;
            let mut quality_label = String::new();
            let mut content_length = -1i64;

            sc.skip_ws();
            if !sc.consume(b'}') {
                loop {
                    sc.skip_ws();
                    let fk = sc.scan_string_raw()?;
                    sc.skip_ws();
                    if !sc.consume(b':') {
                        return None;
                    }
                    sc.skip_ws();
                    match fk {
                        b"url" => url = sc.read_string_opt()?.unwrap_or_default(),
                        b"mimeType" => mime = sc.read_string_opt()?.unwrap_or_default(),
                        b"height" => height = sc.read_i64_lenient()?.unwrap_or(0) as i32,
                        b"itag" => itag = sc.read_i64_lenient()?.unwrap_or(0) as i32,
                        b"qualityLabel" => quality_label = sc.read_string_opt()?.unwrap_or_default(),
                        b"contentLength" => content_length = sc.read_i64_lenient()?.unwrap_or(-1),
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
            }
            if !url.is_empty() && mime.starts_with("video/mp4") && mime.contains("mp4a") {
                if r.url.is_empty() || height > r.height {
                    r.url = url;
                    r.mime_type = mime;
                    r.height = height;
                    r.itag = itag;
                    r.quality_label = if !quality_label.is_empty() {
                        quality_label
                    } else if height > 0 {
                        format!("{}p", height)
                    } else {
                        String::new()
                    };
                    r.content_length = content_length;
                }
            }
        } else {
            sc.skip_value()?;
        }
        sc.skip_ws();
        if sc.consume(b',') {
            continue;
        }
        if sc.consume(b']') {
            return Some(());
        }
        return None;
    }
}
