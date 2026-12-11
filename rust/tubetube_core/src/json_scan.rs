//! Zero-DOM single-pass UTF-8 streaming JSON scanner.
//!
//! Shared across InnerTube `/player` (`player_json.rs`), GitHub `/releases` (`github_json.rs`),
//! offline `meta.json` (`offline_store.rs`), and InnerTube comment/error responses.
//! Allocates zero intermediate DOM nodes and skips arbitrary nested objects/arrays iteratively
//! in O(N) time with zero recursion-depth stack risk.

pub struct Scanner<'a> {
    pub b: &'a [u8],
    pub i: usize,
}

impl<'a> Scanner<'a> {
    #[inline]
    pub fn new(b: &'a [u8]) -> Self {
        Self { b, i: 0 }
    }

    #[inline]
    pub fn skip_ws(&mut self) {
        while self.i < self.b.len() && matches!(self.b[self.i], b' ' | b'\n' | b'\r' | b'\t') {
            self.i += 1;
        }
    }

    #[inline]
    pub fn peek(&self) -> Option<u8> {
        self.b.get(self.i).copied()
    }

    #[inline]
    pub fn consume(&mut self, expected: u8) -> bool {
        if self.i < self.b.len() && self.b[self.i] == expected {
            self.i += 1;
            true
        } else {
            false
        }
    }

    /// Scans a JSON string and returns its raw unquoted byte slice (fast path for ASCII keys).
    pub fn scan_string_raw(&mut self) -> Option<&'a [u8]> {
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
    /// Returns `Some(None)` if the JSON value was `null` or non-string (skipped safely).
    pub fn read_string_opt(&mut self) -> Option<Option<String>> {
        self.skip_ws();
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
                            let saved = self.i;
                            self.i += 2;
                            if let Some(low) = self.read_hex4() {
                                if (0xDC00..=0xDFFF).contains(&low) {
                                    let cp = 0x10000
                                        + (((code as u32 - 0xD800) << 10) | (low as u32 - 0xDC00));
                                    if let Some(ch) = char::from_u32(cp) {
                                        out.push(ch);
                                    }
                                } else {
                                    // Not a low surrogate: rewind so the next \uXXXX is parsed intact.
                                    self.i = saved;
                                    out.push('\u{FFFD}');
                                }
                            } else {
                                self.i = saved;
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
                // O(1) single-codepoint UTF-8 decode (avoids O(N^2) EOF validation on Vietnamese/emoji).
                let width = if (c & 0xE0) == 0xC0 {
                    2
                } else if (c & 0xF0) == 0xE0 {
                    3
                } else if (c & 0xF8) == 0xF0 {
                    4
                } else {
                    0
                };
                if width > 0 && self.i + width <= self.b.len() {
                    if let Ok(s) = std::str::from_utf8(&self.b[self.i..self.i + width]) {
                        if let Some(ch) = s.chars().next() {
                            out.push(ch);
                            self.i += width;
                            continue;
                        }
                    }
                }
                out.push('\u{FFFD}');
                self.i += 1;
            }
        }
        None
    }

    pub fn read_hex4(&mut self) -> Option<u16> {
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

    pub fn read_i64_lenient(&mut self) -> Option<Option<i64>> {
        self.skip_ws();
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

    pub fn read_bool_opt(&mut self) -> Option<Option<bool>> {
        self.skip_ws();
        if self.b.get(self.i..)?.starts_with(b"true") {
            self.i += 4;
            return Some(Some(true));
        }
        if self.b.get(self.i..)?.starts_with(b"false") {
            self.i += 5;
            return Some(Some(false));
        }
        self.skip_value()?;
        Some(None)
    }

    /// Tight O(N) iterative skipper for arbitrary JSON values (objects, arrays, strings, literals).
    /// Zero recursion depth risk (safe against deeply nested payloads) and zero allocations!
    pub fn skip_value(&mut self) -> Option<()> {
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

/// Zero-DOM streaming extractor for the first string-valued JSON property matching `key` anywhere
/// in a UTF-8 JSON document (e.g., `"createCommentParams"`, `"commentId"`, `"message"`).
/// Respects JSON string tokens so `"key"` appearing inside another string literal never matches.
pub fn extract_json_string_field(json: &[u8], key: &str) -> Option<String> {
    if json.is_empty() || key.is_empty() {
        return None;
    }
    let key_bytes = key.as_bytes();
    let mut sc = Scanner::new(json);
    while sc.i < sc.b.len() {
        match sc.b[sc.i] {
            b'"' => {
                let raw = sc.scan_string_raw()?;
                sc.skip_ws();
                if sc.consume(b':') {
                    sc.skip_ws();
                    if raw == key_bytes && sc.peek() == Some(b'"') {
                        if let Some(Some(val)) = sc.read_string_opt() {
                            return Some(val);
                        }
                    }
                }
            }
            _ => sc.i += 1,
        }
    }
    None
}

/// Zero-DOM extractor for InnerTube / Google API error responses (`{"error":{"message":"..."}}`),
/// falling back to any `"message"` string field if no top-level `"error"` object exists.
pub fn extract_json_error_message(json: &[u8]) -> Option<String> {
    if json.is_empty() {
        return None;
    }
    let mut sc = Scanner::new(json);
    sc.skip_ws();
    if sc.consume(b'{') {
        loop {
            sc.skip_ws();
            if sc.consume(b'}') || sc.i >= sc.b.len() {
                break;
            }
            let key = match sc.scan_string_raw() {
                Some(k) => k,
                None => break,
            };
            sc.skip_ws();
            if !sc.consume(b':') {
                break;
            }
            sc.skip_ws();
            if key == b"error" && sc.peek() == Some(b'{') {
                let err_start = sc.i;
                if sc.skip_value().is_some() {
                    if let Some(msg) = extract_json_string_field(&json[err_start..sc.i], "message") {
                        if !msg.is_empty() {
                            return Some(msg);
                        }
                    }
                }
                break;
            } else if sc.skip_value().is_none() {
                break;
            }
            sc.skip_ws();
            let _ = sc.consume(b',');
        }
    }
    extract_json_string_field(json, "message")
}

/// Appends a JSON-escaped quoted string to `out`.
pub fn push_json_string(out: &mut Vec<u8>, s: &str) {
    out.push(b'"');
    for &b in s.as_bytes() {
        match b {
            b'"' => out.extend_from_slice(b"\\\""),
            b'\\' => out.extend_from_slice(b"\\\\"),
            b'\n' => out.extend_from_slice(b"\\n"),
            b'\r' => out.extend_from_slice(b"\\r"),
            b'\t' => out.extend_from_slice(b"\\t"),
            0x08 => out.extend_from_slice(b"\\b"),
            0x0C => out.extend_from_slice(b"\\f"),
            0x00..=0x1F => {
                const HEX: &[u8; 16] = b"0123456789abcdef";
                out.extend_from_slice(&[
                    b'\\',
                    b'u',
                    b'0',
                    b'0',
                    HEX[(b >> 4) as usize],
                    HEX[(b & 0x0F) as usize],
                ]);
            }
            _ => out.push(b),
        }
    }
    out.push(b'"');
}
