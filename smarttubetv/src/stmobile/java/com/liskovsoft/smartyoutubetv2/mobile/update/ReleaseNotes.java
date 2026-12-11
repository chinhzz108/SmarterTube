package com.liskovsoft.smartyoutubetv2.mobile.update;

import androidx.annotation.Nullable;

import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Turns a GitHub release body (markdown) into the short "What's new" text shown in the app.
 *
 * <p>Uses TubeTube's zero-regex Rust formatter on Android (eliminating all 8 eager static ICU
 * {@code Pattern} compilations previously triggered whenever Settings opened) with a matching
 * zero-regex pure-Java scanner fallback for host JVM tests.
 */
public final class ReleaseNotes {
    private ReleaseNotes() {
    }

    /**
     * @return the lines of the {@code What's new} section (heading excluded, blank edges trimmed),
     *         or {@code null} if the body has no such section or it is empty.
     */
    @Nullable
    public static List<String> extractWhatsNew(@Nullable String body) {
        if (body == null) {
            return null;
        }
        List<String> out = new ArrayList<>();
        boolean inSection = false;
        int len = body.length();
        int start = 0;
        while (start <= len) {
            int nl = body.indexOf('\n', start);
            int end = nl >= 0 ? nl : len;
            int lineEnd = (end > start && body.charAt(end - 1) == '\r') ? end - 1 : end;
            while (lineEnd > start && Character.isWhitespace(body.charAt(lineEnd - 1))) {
                lineEnd--;
            }
            String line = body.substring(start, lineEnd);
            String trimmed = line.trim();
            if (!inSection) {
                inSection = isWhatsNewHeading(trimmed);
            } else if (isMarkdownHeading(trimmed)) {
                break;
            } else {
                out.add(line);
            }
            if (nl < 0) {
                break;
            }
            start = nl + 1;
        }
        while (!out.isEmpty() && out.get(0).trim().isEmpty()) {
            out.remove(0);
        }
        while (!out.isEmpty() && out.get(out.size() - 1).trim().isEmpty()) {
            out.remove(out.size() - 1);
        }
        return out.isEmpty() ? null : out;
    }

    /**
     * Renders {@link #extractWhatsNew} output as the small HTML subset {@code HtmlCompat.fromHtml}
     * understands ({@code <b>}, {@code <br>}, entities). Returns {@code null} when there is nothing
     * to show.
     */
    @Nullable
    public static String whatsNewHtml(@Nullable String body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        if (TubeTubeRustBridge.isNativeLoaded()) {
            return TubeTubeRustBridge.formatReleaseNotesHtml(body);
        }
        List<String> lines = extractWhatsNew(body);
        if (lines == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        boolean lastBlank = false;
        for (String line : lines) {
            if (line.trim().isEmpty()) {
                if (!lastBlank && sb.length() > 0) {
                    sb.append("<br>");
                }
                lastBlank = true;
                continue;
            }
            lastBlank = false;
            if (sb.length() > 0) {
                sb.append("<br>");
            }
            int[] bulletInfo = parseBullet(line);
            if (bulletInfo != null) {
                boolean nested = bulletInfo[0] >= 2;
                sb.append(nested ? "&nbsp;&nbsp;&nbsp;&nbsp;\u25E6&nbsp;" : "\u2022&nbsp;");
                sb.append(inline(line.substring(bulletInfo[1])));
            } else if (Character.isWhitespace(line.charAt(0))) {
                sb.append("&nbsp;&nbsp;&nbsp;").append(inline(line.trim())); // bullet continuation
            } else {
                sb.append(inline(line.trim()));
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /** Release tag for display: drops the {@code +st<base>} metadata, e.g. {@code v0.7.0-beta.1}. */
    public static String displayTag(String tag) {
        if (tag == null) {
            return "";
        }
        int plus = tag.indexOf('+');
        return plus > 0 ? tag.substring(0, plus) : tag;
    }

    private static boolean isMarkdownHeading(String trimmed) {
        int len = trimmed.length();
        int hashes = 0;
        while (hashes < len && hashes < 6 && trimmed.charAt(hashes) == '#') {
            hashes++;
        }
        if (hashes == 0 || hashes >= len || trimmed.charAt(hashes) == '#') {
            return false;
        }
        return Character.isWhitespace(trimmed.charAt(hashes));
    }

    private static boolean isWhatsNewHeading(String trimmed) {
        if (!isMarkdownHeading(trimmed)) {
            return false;
        }
        int i = 0;
        while (i < trimmed.length() && trimmed.charAt(i) == '#') i++;
        while (i < trimmed.length() && Character.isWhitespace(trimmed.charAt(i))) i++;
        String lower = trimmed.substring(i).toLowerCase(Locale.ROOT);
        String rest;
        if (lower.startsWith("what's")) {
            rest = lower.substring(6);
        } else if (lower.startsWith("what\u2019s")) {
            rest = lower.substring(6);
        } else if (lower.startsWith("whats")) {
            rest = lower.substring(5);
        } else {
            return false;
        }
        if (rest.isEmpty() || !Character.isWhitespace(rest.charAt(0))) {
            return false;
        }
        String afterWs = rest.trim();
        if (!afterWs.startsWith("new")) {
            return false;
        }
        if (afterWs.length() == 3) {
            return true;
        }
        char next = afterWs.charAt(3);
        return !Character.isLetterOrDigit(next) && next != '_';
    }

    @Nullable
    private static int[] parseBullet(String line) {
        int len = line.length();
        int i = 0;
        int indentCols = 0;
        while (i < len) {
            char c = line.charAt(i);
            if (c == ' ') {
                indentCols++;
                i++;
            } else if (c == '\t') {
                indentCols += 2;
                i++;
            } else {
                break;
            }
        }
        if (i >= len) return null;
        char marker = line.charAt(i);
        if (marker != '-' && marker != '*' && marker != '+') return null;
        i++;
        int wsStart = i;
        while (i < len && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++;
        if (i == wsStart) return null;
        return new int[]{indentCols, i};
    }

    private static String inline(String text) {
        String t = stripIssueRefs(text);
        t = unwrapLinksAndCode(t);
        StringBuilder esc = new StringBuilder(t.length() + 16);
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '&') esc.append("&amp;");
            else if (c == '<') esc.append("&lt;");
            else if (c == '>') esc.append("&gt;");
            else esc.append(c);
        }
        String s = esc.toString();
        StringBuilder out = new StringBuilder(s.length() + 16);
        int len = s.length();
        for (int i = 0; i < len; ) {
            if (i + 1 < len && s.charAt(i) == '*' && s.charAt(i + 1) == '*') {
                int end = s.indexOf("**", i + 2);
                if (end > i + 2) {
                    out.append("<b>").append(s, i + 2, end).append("</b>");
                    i = end + 2;
                    continue;
                }
            }
            out.append(s.charAt(i++));
        }
        return out.toString();
    }

    private static String stripIssueRefs(String text) {
        StringBuilder p1 = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; ) {
            int j = i;
            while (j < len && (text.charAt(j) == ' ' || text.charAt(j) == '\t')) j++;
            if (j < len && text.charAt(j) == '(') {
                int end = matchIssueParenBody(text, j + 1);
                if (end > 0) {
                    i = end;
                    continue;
                }
            }
            p1.append(text.charAt(i++));
        }
        String s = p1.toString();
        StringBuilder p2 = new StringBuilder(s.length());
        int len2 = s.length();
        for (int i = 0; i < len2; ) {
            if (s.charAt(i) == ',') {
                int end = matchTrailingIssueInParen(s, i);
                if (end > 0) {
                    p2.append(')');
                    i = end;
                    continue;
                }
            }
            p2.append(s.charAt(i++));
        }
        return p2.toString();
    }

    private static int matchIssueParenBody(String s, int p) {
        int len = s.length();
        if (p >= len || s.charAt(p) != '#') return -1;
        p++;
        int d0 = p;
        while (p < len && s.charAt(p) >= '0' && s.charAt(p) <= '9') p++;
        if (p == d0) return -1;
        while (p < len) {
            if (s.charAt(p) == ')') return p + 1;
            if (s.charAt(p) == ',') {
                p++;
                while (p < len && (s.charAt(p) == ' ' || s.charAt(p) == '\t')) p++;
                if (p >= len || s.charAt(p) != '#') return -1;
                p++;
                int d = p;
                while (p < len && s.charAt(p) >= '0' && s.charAt(p) <= '9') p++;
                if (p == d) return -1;
            } else {
                return -1;
            }
        }
        return -1;
    }

    private static int matchTrailingIssueInParen(String s, int p) {
        int len = s.length();
        int groups = 0;
        while (p < len && s.charAt(p) == ',') {
            p++;
            while (p < len && (s.charAt(p) == ' ' || s.charAt(p) == '\t')) p++;
            if (p >= len || s.charAt(p) != '#') return -1;
            p++;
            int d = p;
            while (p < len && s.charAt(p) >= '0' && s.charAt(p) <= '9') p++;
            if (p == d) return -1;
            groups++;
        }
        return (groups > 0 && p < len && s.charAt(p) == ')') ? p + 1 : -1;
    }

    private static String unwrapLinksAndCode(String text) {
        StringBuilder a = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; ) {
            if (text.charAt(i) == '[') {
                int closeBr = text.indexOf(']', i + 1);
                if (closeBr > i && closeBr + 1 < len && text.charAt(closeBr + 1) == '(') {
                    int closeP = text.indexOf(')', closeBr + 2);
                    if (closeP > closeBr + 1) {
                        a.append(text, i + 1, closeBr);
                        i = closeP + 1;
                        continue;
                    }
                }
            }
            a.append(text.charAt(i++));
        }
        String s = a.toString();
        StringBuilder out = new StringBuilder(s.length());
        int len2 = s.length();
        for (int i = 0; i < len2; ) {
            if (s.charAt(i) == '`') {
                int closeBt = s.indexOf('`', i + 1);
                if (closeBt > i) {
                    out.append(s, i + 1, closeBt);
                    i = closeBt + 1;
                    continue;
                }
            }
            out.append(s.charAt(i++));
        }
        return out.toString();
    }
}
