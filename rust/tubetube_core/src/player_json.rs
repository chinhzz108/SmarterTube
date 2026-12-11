//! Zero-DOM single-pass streaming JSON extractor for YouTube InnerTube `/player` responses.
//!
//! Replaces `org.json.JSONObject` (which allocates thousands of `HashMap` and `String` DOM nodes
//! totaling 2-5 MiB of Java heap garbage per 200-400 KiB `/player` payload) with a tight UTF-8
//! byte scanner that skips every irrelevant subtree in O(N) with zero allocations and emits one
//! compact ~250-byte flat binary record.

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

struct Scanner<'a> {
    b: &'a [u8],
    i: usize,
}

impl<'a> Scanner<'a> {
    fn new(b: &'a [u8]) -> Self {
        Self { b, i: 0 }
    }

    #[inline]
    fn skip_ws(&mut self) {
        while self.i < self.b.len() && matches!(self.b[self.i], b' ' | b'\n' | b'\r' | b'\t') {
            self.i += 1;
        }
    }

    #[inline]
    fn consume(&mut self, expected: u8) -> bool {
        if self.i < self.b.len() && self.b[self.i] == expected {
            self.i += 1;
            true
        } else {
            false
        }
    }

    /// Scans a JSON string and returns its raw unquoted byte slice (fast path for ASCII keys).
    fn scan_string_raw(&mut self) -> Option<&'a [u8]> {
        if !self.consume(b'"') {
            return None;
        }
        let start = self.i;
        while self.i < self.b.len() {
            let c = self.b[self.i];
            if c == b'"' {
                let slice = &self.b[start..self.i];
                self.i += 1;
                return Some(slice);
            }
            if c == b'\\' {
                self.i = self.i.checked_add(2)?;
                continue;
            }
            self.i += 1;
        }
        None
    }

    /// Reads a JSON string value with full JSON unescaping (including UTF-16 surrogates).
    /// Returns `Ok(None)` if the JSON value was `null` or non-string (skipped safely).
    fn read_string_opt(&mut self) -> Option<Option<String>> {
        if self.i >= self.b.len() {
            return None;
        }
        if self.b[self.i] != b'"' {
            self.skip_value()?;
            return Some(None);
        }
        self.i += 1;
        let start = self.i;
        // Fast zero-alloc scan if no backslash escape exists
        while self.i < self.b.len() {
            let c = self.b[self.i];
            if c == b'"' {
                let s = String::from_utf8_lossy(&self.b[start..self.i]).into_owned();
                self.i += 1;
                return Some(Some(s));
            }
            if c == b'\\' {
                break;
            }
            self.i += 1;
        }
        // Slow path: unescape into String
        let mut out = String::from_utf8_lossy(&self.b[start..self.i]).into_owned();
        while self.i < self.b.len() {
            let c = self.b[self.i];
            if c == b'"' {
                self.i += 1;
                return Some(Some(out));
            }
            if c == b'\\' {
                self.i += 1;
                if self.i >= self.b.len() {
                    return None;
                }
                let esc = self.b[self.i];
                self.i += 1;
                match esc {
                    b'"' => out.push('"'),
                    b'\\' => out.push('\\'),
                    b'/' => out.push('/'),
                    b'b' => out.push('\u{0008}'),
                    b'f' => out.push('\u{000C}'),
                    b'n' => out.push('\n'),
                    b'r' => out.push('\r'),
                    b't' => out.push('\t'),
                    b'u' => {
                        let code = self.read_hex4()?;
                        if (0xD800..=0xDBFF).contains(&code)
                            && self.i + 6 <= self.b.len()
                            && self.b[self.i] == b'\\'
                            && self.b[self.i + 1] == b'u'
                        {
                            self.i += 2;
                            let low = self.read_hex4()?;
                            if (0xDC00..=0xDFFF).contains(&low) {
                                let cp = 0x10000
                                    + (((code as u32 - 0xD800) << 10) | (low as u32 - 0xDC00));
                                if let Some(ch) = char::from_u32(cp) {
                                    out.push(ch);
                                }
                            } else {
                                out.push('\u{FFFD}');
                            }
                        } else if let Some(ch) = char::from_u32(code as u32) {
                            out.push(ch);
                        } else {
                            out.push('\u{FFFD}');
                        }
                    }
                    other => out.push(other as char),
                }
            } else if c < 0x80 {
                out.push(c as char);
                self.i += 1;
            } else {
                let s = std::str::from_utf8(&self.b[self.i..]).ok()?;
                let ch = s.chars().next()?;
                out.push(ch);
                self.i += ch.len_utf8();
            }
        }
        None
    }

    fn read_hex4(&mut self) -> Option<u16> {
        if self.i + 4 > self.b.len() {
            return None;
        }
        let mut v = 0u16;
        for _ in 0..4 {
            let d = match self.b[self.i] {
                b'0'..=b'9' => (self.b[self.i] - b'0') as u16,
                b'a'..=b'f' => (self.b[self.i] - b'a' + 10) as u16,
                b'A'..=b'F' => (self.b[self.i] - b'A' + 10) as u16,
                _ => return None,
            };
            v = (v << 4) | d;
            self.i += 1;
        }
        Some(v)
    }

    fn read_i64_lenient(&mut self) -> Option<Option<i64>> {
        if self.i >= self.b.len() {
            return None;
        }
        if self.b[self.i] == b'"' {
            let s = self.read_string_opt()?;
            return Some(s.and_then(|v| v.trim().parse::<i64>().ok()));
        }
        let start = self.i;
        if self.b[self.i] == b'-' {
            self.i += 1;
        }
        while self.i < self.b.len()
            && (self.b[self.i].is_ascii_digit()
                || matches!(self.b[self.i], b'.' | b'e' | b'E' | b'+' | b'-'))
        {
            self.i += 1;
        }
        if self.i > start {
            let s = std::str::from_utf8(&self.b[start..self.i]).ok()?;
            return Some(s.parse::<i64>().ok());
        }
        self.skip_value()?;
        Some(None)
    }

    fn read_bool_opt(&mut self) -> Option<Option<bool>> {
        if self.b[self.i..].starts_with(b"true") {
            self.i += 4;
            return Some(Some(true));
        }
        if self.b[self.i..].starts_with(b"false") {
            self.i += 5;
            return Some(Some(false));
        }
        self.skip_value()?;
        Some(None)
    }

    /// Tight O(N) iterative skipper for arbitrary JSON values (objects, arrays, strings, literals).
    /// Zero recursion depth risk (safe against deeply nested payloads) and zero allocations!
    fn skip_value(&mut self) -> Option<()> {
        let mut depth = 0usize;
        loop {
            self.skip_ws();
            if self.i >= self.b.len() {
                return None;
            }
            match self.b[self.i] {
                b'{' | b'[' => {
                    depth += 1;
                    self.i += 1;
                }
                b'}' | b']' => {
                    if depth == 0 {
                        return None;
                    }
                    depth -= 1;
                    self.i += 1;
                    if depth == 0 {
                        return Some(());
                    }
                }
                b'"' => {
                    self.scan_string_raw()?;
                    if depth == 0 {
                        return Some(());
                    }
                }
                b',' | b':' => {
                    if depth == 0 {
                        return None;
                    }
                    self.i += 1;
                }
                _ => {
                    // Number, true, false, null
                    let start = self.i;
                    while self.i < self.b.len()
                        && !matches!(
                            self.b[self.i],
                            b',' | b'}' | b']' | b' ' | b'\n' | b'\r' | b'\t'
                        )
                    {
                        self.i += 1;
                    }
                    if self.i == start {
                        return None;
                    }
                    if depth == 0 {
                        return Some(());
                    }
                }
            }
        }
    }
}
