package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

/**
 * Pure (Android-free) optimistic Like/Dislike count adjuster.
 *
 * YouTube's InnerTube `like/like` API does not return an updated count string after a tap.
 * This helper adjusts exact integer counts (plain or grouped with ',', '.', or space) by +1 / -1
 * while preserving the user's thousands separator and avoiding fabricated jumps on abbreviated
 * counts like "1.8K" or "2.3M".
 */
public final class LikeCountFormatter {
    private LikeCountFormatter() {}

    /**
     * Applies {@code delta} (-1, 0, +1) to {@code rawCount}.
     * Returns the updated display string, or null when nothing should be shown beside the icon.
     */
    public static String applyDelta(String rawCount, int delta) {
        String trimmed = rawCount != null ? rawCount.trim() : "";
        if (delta == 0) {
            return trimmed.isEmpty() ? null : trimmed;
        }
        if (trimmed.isEmpty()) {
            return delta > 0 ? String.valueOf(delta) : null;
        }

        // Parse plain digits ("197") or grouped thousands ("1,234", "12.345", "1 234", "1\u00A0234").
        char sep = 0;
        StringBuilder digits = new StringBuilder(trimmed.length());
        int groupLen = 0;
        boolean sawSep = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
                groupLen++;
            } else if ((c == ',' || c == '.' || c == ' ' || c == '\u00A0')
                    && digits.length() > 0 && (!sawSep || groupLen == 3) && (sep == 0 || sep == c)) {
                sep = c;
                sawSep = true;
                groupLen = 0;
            } else {
                // Abbreviated ("1.8K", "45 N", "1,2 Tr") or non-numeric label -> keep original.
                return trimmed;
            }
        }
        if (digits.length() == 0 || (sawSep && groupLen != 3)) {
            return trimmed;
        }

        long value;
        try {
            value = Long.parseLong(digits.toString());
        } catch (NumberFormatException e) {
            return trimmed;
        }

        long next = Math.max(0L, value + delta);
        if (sep == 0 && next < 1000L) {
            return String.valueOf(next);
        }
        if (sep == 0) {
            return String.valueOf(next);
        }
        return formatWithSeparator(next, sep);
    }

    private static String formatWithSeparator(long value, char sep) {
        String raw = String.valueOf(value);
        int len = raw.length();
        if (len <= 3) {
            return raw;
        }
        StringBuilder sb = new StringBuilder(len + (len - 1) / 3);
        int firstGroup = len % 3;
        if (firstGroup == 0) {
            firstGroup = 3;
        }
        sb.append(raw, 0, firstGroup);
        for (int i = firstGroup; i < len; i += 3) {
            sb.append(sep).append(raw, i, i + 3);
        }
        return sb.toString();
    }
}
