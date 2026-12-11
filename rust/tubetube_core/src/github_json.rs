//! Zero-DOM GitHub `/releases` JSON streaming parser + zero-regex ReleaseNotes HTML formatter.
//!
//! Replaces `org.json.JSONArray` in `MobileUpdateChecker.java` (which previously allocated
//! 1.5-3.5 MB of DOM garbage on cold launch) and eliminates all 8 static ICU `Pattern` objects
//! from `ReleaseNotes.java`.

use crate::json_scan::Scanner;

const TTGH_MAGIC: &[u8; 4] = b"TTGH";
const TTGH_VERSION: u8 = 1;
const MAX_RELEASES: usize = 200;

struct ReleaseRec {
    tag: String,
    prerelease: bool,
    html_url: Option<String>,
    body: Option<String>,
    assets: Vec<(String, String)>,
}

/// Parses a GitHub `/releases` UTF-8 JSON array in a single zero-DOM streaming pass, skipping
/// all unused subtrees (`author`, `uploader`, `reactions`, etc.) and packing the extracted
/// releases into a compact little-endian `TTGH` v1 binary buffer.
pub fn parse_github_releases_json(json: &[u8]) -> Vec<u8> {
    let mut sc = Scanner::new(json);
    sc.skip_ws();
    if !sc.consume(b'[') {
        return Vec::new();
    }
    let mut releases: Vec<ReleaseRec> = Vec::with_capacity(16);
    loop {
        sc.skip_ws();
        if sc.consume(b']') {
            break;
        }
        if sc.peek() == Some(b'{') {
            if let Some(rec) = parse_release_obj(&mut sc) {
                if !rec.tag.is_empty() && releases.len() < MAX_RELEASES {
                    releases.push(rec);
                }
            } else {
                return Vec::new();
            }
        } else if sc.skip_value().is_none() {
            return Vec::new();
        }
        sc.skip_ws();
        if sc.consume(b',') {
            continue;
        }
        if sc.consume(b']') {
            break;
        }
        return Vec::new();
    }

    let mut out = Vec::with_capacity(16 + releases.len() * 192);
    out.extend_from_slice(TTGH_MAGIC);
    out.push(TTGH_VERSION);
    out.extend_from_slice(&(releases.len() as u32).to_le_bytes());
    for r in &releases {
        out.push(if r.prerelease { 1 } else { 0 });
        write_str16(&mut out, &r.tag);
        write_opt_str16(&mut out, r.html_url.as_deref());
        write_opt_str32(&mut out, r.body.as_deref());
        let ac = r.assets.len().min(u16::MAX as usize);
        out.extend_from_slice(&(ac as u16).to_le_bytes());
        for (name, url) in r.assets.iter().take(ac) {
            write_str16(&mut out, name);
            write_str16(&mut out, url);
        }
    }
    out
}

fn parse_release_obj(sc: &mut Scanner<'_>) -> Option<ReleaseRec> {
    if !sc.consume(b'{') {
        return None;
    }
    let mut rec = ReleaseRec {
        tag: String::new(),
        prerelease: false,
        html_url: None,
        body: None,
        assets: Vec::new(),
    };
    loop {
        sc.skip_ws();
        if sc.consume(b'}') {
            return Some(rec);
        }
        let key = sc.scan_string_raw()?;
        sc.skip_ws();
        if !sc.consume(b':') {
            return None;
        }
        sc.skip_ws();
        match key {
            b"tag_name" => {
                if let Some(s) = sc.read_string_opt()? {
                    rec.tag = s;
                }
            }
            b"prerelease" => {
                if let Some(b) = sc.read_bool_opt()? {
                    rec.prerelease = b;
                }
            }
            b"html_url" => {
                rec.html_url = sc.read_string_opt()?;
            }
            b"body" => {
                rec.body = sc.read_string_opt()?;
            }
            b"assets" => {
                if sc.peek() == Some(b'[') {
                    parse_assets_arr(sc, &mut rec.assets)?;
                } else {
                    sc.skip_value()?;
                }
            }
            _ => {
                sc.skip_value()?;
            }
        }
        sc.skip_ws();
        if sc.consume(b',') {
            continue;
        }
        if sc.consume(b'}') {
            return Some(rec);
        }
        return None;
    }
}

fn parse_assets_arr(sc: &mut Scanner<'_>, out: &mut Vec<(String, String)>) -> Option<()> {
    if !sc.consume(b'[') {
        return None;
    }
    loop {
        sc.skip_ws();
        if sc.consume(b']') {
            return Some(());
        }
        if sc.peek() == Some(b'{') {
            parse_asset_obj(sc, out)?;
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

fn parse_asset_obj(sc: &mut Scanner<'_>, out: &mut Vec<(String, String)>) -> Option<()> {
    if !sc.consume(b'{') {
        return None;
    }
    let mut name: Option<String> = None;
    let mut url: Option<String> = None;
    loop {
        sc.skip_ws();
        if sc.consume(b'}') {
            if let (Some(n), Some(u)) = (name, url) {
                out.push((n, u));
            }
            return Some(());
        }
        let key = sc.scan_string_raw()?;
        sc.skip_ws();
        if !sc.consume(b':') {
            return None;
        }
        sc.skip_ws();
        match key {
            b"name" => name = sc.read_string_opt()?,
            b"browser_download_url" => url = sc.read_string_opt()?,
            _ => sc.skip_value()?,
        }
        sc.skip_ws();
        if sc.consume(b',') {
            continue;
        }
        if sc.consume(b'}') {
            if let (Some(n), Some(u)) = (name, url) {
                out.push((n, u));
            }
            return Some(());
        }
        return None;
    }
}

fn clamp_utf8_len(s: &str, max_bytes: usize) -> usize {
    let mut len = s.len().min(max_bytes);
    while len > 0 && !s.is_char_boundary(len) {
        len -= 1;
    }
    len
}

fn write_str16(out: &mut Vec<u8>, s: &str) {
    let len = clamp_utf8_len(s, u16::MAX as usize);
    out.extend_from_slice(&(len as u16).to_le_bytes());
    out.extend_from_slice(&s.as_bytes()[..len]);
}

fn write_opt_str16(out: &mut Vec<u8>, s: Option<&str>) {
    match s {
        Some(v) => {
            out.push(1);
            write_str16(out, v);
        }
        None => out.push(0),
    }
}

fn write_opt_str32(out: &mut Vec<u8>, s: Option<&str>) {
    match s {
        Some(v) => {
            out.push(1);
            let len = clamp_utf8_len(v, 4 * 1024 * 1024);
            out.extend_from_slice(&(len as u32).to_le_bytes());
            out.extend_from_slice(&v.as_bytes()[..len]);
        }
        None => out.push(0),
    }
}

// ============================================================================
// Zero-regex ReleaseNotes Markdown -> HtmlCompat formatter
// ============================================================================

/// Extracts the trimmed lines inside the `## What's new` markdown section.
pub fn extract_whats_new_lines(body: &str) -> Option<Vec<String>> {
    let mut out: Vec<String> = Vec::new();
    let mut in_section = false;
    for raw in body.split('\n') {
        let raw = raw.strip_suffix('\r').unwrap_or(raw);
        let line = raw.trim_end();
        let trimmed = line.trim();
        if !in_section {
            in_section = is_whats_new_heading(trimmed);
            continue;
        }
        if is_markdown_heading(trimmed) {
            break;
        }
        out.push(line.to_string());
    }
    while out.first().map(|s| s.trim().is_empty()).unwrap_or(false) {
        out.remove(0);
    }
    while out.last().map(|s| s.trim().is_empty()).unwrap_or(false) {
        out.pop();
    }
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}

/// Renders the `## What's new` section as the compact HTML subset understood by Android's
/// `HtmlCompat.fromHtml` (`<b>`, `<br>`, `&nbsp;`, HTML entities).
pub fn format_release_notes_html(body: &str) -> Option<String> {
    let lines = extract_whats_new_lines(body)?;
    let mut sb = String::with_capacity(body.len().min(2048));
    let mut last_blank = false;
    for line in &lines {
        if line.trim().is_empty() {
            if !last_blank && !sb.is_empty() {
                sb.push_str("<br>");
            }
            last_blank = true;
            continue;
        }
        last_blank = false;
        if !sb.is_empty() {
            sb.push_str("<br>");
        }
        if let Some((indent_cols, rest)) = parse_bullet(line) {
            if indent_cols >= 2 {
                sb.push_str("&nbsp;&nbsp;&nbsp;&nbsp;\u{25E6}&nbsp;");
            } else {
                sb.push_str("\u{2022}&nbsp;");
            }
            format_inline(rest, &mut sb);
        } else if line.chars().next().map(|c| c.is_whitespace()).unwrap_or(false) {
            sb.push_str("&nbsp;&nbsp;&nbsp;");
            format_inline(line.trim(), &mut sb);
        } else {
            format_inline(line.trim(), &mut sb);
        }
    }
    if sb.is_empty() {
        None
    } else {
        Some(sb)
    }
}

fn is_markdown_heading(trimmed: &str) -> bool {
    let bytes = trimmed.as_bytes();
    let mut hashes = 0usize;
    while hashes < bytes.len() && hashes < 6 && bytes[hashes] == b'#' {
        hashes += 1;
    }
    if hashes == 0 || hashes >= bytes.len() {
        return false;
    }
    if bytes[hashes] == b'#' {
        return false; // 7+ hashes
    }
    trimmed[hashes..].chars().next().map(|c| c.is_whitespace()).unwrap_or(false)
}

fn is_whats_new_heading(trimmed: &str) -> bool {
    if !is_markdown_heading(trimmed) {
        return false;
    }
    let after_hashes = trimmed.trim_start_matches('#').trim_start();
    let lower = after_hashes.to_ascii_lowercase();
    let rest = if let Some(r) = lower.strip_prefix("what's") {
        r
    } else if let Some(r) = lower.strip_prefix("what\u{2019}s") {
        r
    } else if let Some(r) = lower.strip_prefix("whats") {
        r
    } else {
        return false;
    };
    if !rest.chars().next().map(|c| c.is_whitespace()).unwrap_or(false) {
        return false;
    }
    let after_ws = rest.trim_start();
    if let Some(tail) = after_ws.strip_prefix("new") {
        tail.is_empty() || !tail.as_bytes()[0].is_ascii_alphanumeric() && tail.as_bytes()[0] != b'_'
    } else {
        false
    }
}

fn parse_bullet(line: &str) -> Option<(usize, &str)> {
    let bytes = line.as_bytes();
    let mut i = 0usize;
    let mut indent_cols = 0usize;
    while i < bytes.len() {
        match bytes[i] {
            b' ' => {
                indent_cols += 1;
                i += 1;
            }
            b'\t' => {
                indent_cols += 2;
                i += 1;
            }
            _ => break,
        }
    }
    if i >= bytes.len() || !matches!(bytes[i], b'-' | b'*' | b'+') {
        return None;
    }
    i += 1;
    let ws_start = i;
    while i < bytes.len() && matches!(bytes[i], b' ' | b'\t') {
        i += 1;
    }
    if i == ws_start {
        return None;
    }
    Some((indent_cols, &line[i..]))
}

fn format_inline(text: &str, out: &mut String) {
    // Pass 1: strip ` (#46, #47)` and `, #46)` issue refs, unwrap `[label](url)` and `` `code` ``.
    let cleaned = strip_issue_refs(text);
    let unwrapped = unwrap_links_and_code(&cleaned);
    // Pass 2: HTML escape + convert `**bold**` -> `<b>bold</b>`.
    let mut escaped = String::with_capacity(unwrapped.len() + 16);
    for ch in unwrapped.chars() {
        match ch {
            '&' => escaped.push_str("&amp;"),
            '<' => escaped.push_str("&lt;"),
            '>' => escaped.push_str("&gt;"),
            _ => escaped.push(ch),
        }
    }
    let bytes = escaped.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        if i + 1 < bytes.len() && bytes[i] == b'*' && bytes[i + 1] == b'*' {
            if let Some(rel_end) = escaped[i + 2..].find("**") {
                if rel_end > 0 {
                    out.push_str("<b>");
                    out.push_str(&escaped[i + 2..i + 2 + rel_end]);
                    out.push_str("</b>");
                    i += 4 + rel_end;
                    continue;
                }
            }
        }
        let ch = escaped[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
}

fn strip_issue_refs(text: &str) -> String {
    // First remove `\s*\(#\d+(?:,\s*#\d+)*\)`
    let b = text.as_bytes();
    let mut pass1 = String::with_capacity(text.len());
    let mut i = 0usize;
    while i < b.len() {
        // Check optional whitespace followed by `(#<digits>(?:,\s*#<digits>)*)`
        let ws_start = i;
        let mut j = i;
        while j < b.len() && matches!(b[j], b' ' | b'\t') {
            j += 1;
        }
        if j < b.len() && b[j] == b'(' {
            if let Some(end) = match_issue_paren_body(b, j + 1) {
                i = end;
                continue;
            }
        }
        // Not a match: emit one char from ws_start
        let ch = text[ws_start..].chars().next().unwrap();
        pass1.push(ch);
        i = ws_start + ch.len_utf8();
    }

    // Second remove `(?:,\s*#\d+)+\)` -> `)`
    let b2 = pass1.as_bytes();
    let mut pass2 = String::with_capacity(pass1.len());
    let mut k = 0usize;
    while k < b2.len() {
        if b2[k] == b',' {
            if let Some(end) = match_trailing_issue_in_paren(b2, k) {
                pass2.push(')');
                k = end;
                continue;
            }
        }
        let ch = pass1[k..].chars().next().unwrap();
        pass2.push(ch);
        k += ch.len_utf8();
    }
    pass2
}

fn match_issue_paren_body(b: &[u8], mut p: usize) -> Option<usize> {
    if p >= b.len() || b[p] != b'#' {
        return None;
    }
    p += 1;
    let d0 = p;
    while p < b.len() && b[p].is_ascii_digit() {
        p += 1;
    }
    if p == d0 {
        return None;
    }
    loop {
        if p < b.len() && b[p] == b')' {
            return Some(p + 1);
        }
        if p < b.len() && b[p] == b',' {
            p += 1;
            while p < b.len() && matches!(b[p], b' ' | b'\t') {
                p += 1;
            }
            if p >= b.len() || b[p] != b'#' {
                return None;
            }
            p += 1;
            let d = p;
            while p < b.len() && b[p].is_ascii_digit() {
                p += 1;
            }
            if p == d {
                return None;
            }
        } else {
            return None;
        }
    }
}

fn match_trailing_issue_in_paren(b: &[u8], mut p: usize) -> Option<usize> {
    let mut groups = 0usize;
    while p < b.len() && b[p] == b',' {
        p += 1;
        while p < b.len() && matches!(b[p], b' ' | b'\t') {
            p += 1;
        }
        if p >= b.len() || b[p] != b'#' {
            return None;
        }
        p += 1;
        let d = p;
        while p < b.len() && b[p].is_ascii_digit() {
            p += 1;
        }
        if p == d {
            return None;
        }
        groups += 1;
    }
    if groups > 0 && p < b.len() && b[p] == b')' {
        Some(p + 1)
    } else {
        None
    }
}

fn unwrap_links_and_code(text: &str) -> String {
    // Pass A: `[label](url)` -> `label`
    let mut after_links = String::with_capacity(text.len());
    let b = text.as_bytes();
    let mut i = 0usize;
    while i < b.len() {
        if b[i] == b'[' {
            if let Some(close_br) = text[i + 1..].find(']') {
                let after_br = i + 1 + close_br + 1;
                if after_br < b.len() && b[after_br] == b'(' {
                    if let Some(close_p) = text[after_br + 1..].find(')') {
                        after_links.push_str(&text[i + 1..i + 1 + close_br]);
                        i = after_br + 1 + close_p + 1;
                        continue;
                    }
                }
            }
        }
        let ch = text[i..].chars().next().unwrap();
        after_links.push(ch);
        i += ch.len_utf8();
    }

    // Pass B: `` `code` `` -> `code`
    let mut out = String::with_capacity(after_links.len());
    let b2 = after_links.as_bytes();
    let mut k = 0usize;
    while k < b2.len() {
        if b2[k] == b'`' {
            if let Some(close_bt) = after_links[k + 1..].find('`') {
                out.push_str(&after_links[k + 1..k + 1 + close_bt]);
                k = k + 1 + close_bt + 1;
                continue;
            }
        }
        let ch = after_links[k..].chars().next().unwrap();
        out.push(ch);
        k += ch.len_utf8();
    }
    out
}
