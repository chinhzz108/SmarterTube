package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import android.util.Log;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * JNI bridge to TubeTube's native Rust core ({@code libtubetube_rust.so} v0.2.0).
 *
 * Accelerates CPU/text/serialization/allocation-heavy paths on Android:
 * 1. Vietnamese + Latin Unicode diacritic folding & fuzzy Levenshtein-1 search scoring.
 * 2. Zero-GC FNV-1a 64-bit video feed deduplication & Shorts filtering.
 * 3. Single-pass zero-regex rich-text scanner (URLs, #hashtags, timestamps) with UTF-16 offsets.
 * 4. LZ-compressed CRC32 binary feed/notifications cache codec (`TTFC`).
 * 5. Compact YouTube InnerTube comment/reply Protobuf Base64 token encoder.
 * 6. Tactile rubber-band physics for DesignBookmark-inspired drag/dock interactions.
 *
 * Seamlessly falls back to identical pure-Java implementations on host JVM unit tests.
 */
public final class TubeTubeRustBridge {
    private static final String TAG = "TubeTubeRust";

    public static final int LINK_TYPE_URL = 1;
    public static final int LINK_TYPE_HASHTAG = 2;
    public static final int LINK_TYPE_TIMESTAMP = 3;

    private static final byte[] TTFC_MAGIC = new byte[]{'T', 'T', 'F', 'C'};
    private static final byte TTFC_VERSION = 1;
    private static final int TTFC_HEADER_LEN = 22;

    private static final Pattern FALLBACK_URL = Pattern.compile("https?://[^\\s<>\"]+");
    private static final Pattern FALLBACK_HASHTAG = Pattern.compile("(?<![\\p{L}\\p{N}_&/#])#[\\p{L}\\p{N}_]+");
    private static final Pattern FALLBACK_TIMESTAMP = Pattern.compile("(?<![\\d:])(?:\\d{1,2}:)?[0-5]?\\d:[0-5]\\d(?![\\d:])");

    private static final boolean sNativeLoaded;
    private static final String sNativeVersion;

    static {
        boolean loaded = false;
        String version = "java-fallback";
        try {
            System.loadLibrary("tubetube_rust");
            String v = nativeVersion();
            if (v != null && !v.isEmpty()) {
                loaded = true;
                version = v;
            }
        } catch (Throwable ignored) {
            // Host JVM unit test or ABI without native lib: pure-Java fallback stays active.
        }
        sNativeLoaded = loaded;
        sNativeVersion = version;
    }

    private TubeTubeRustBridge() {}

    /** Logs native status once on app boot so live diagnostics can verify Rust core activation. */
    public static void logStartupStatus() {
        Log.i(TAG, "TubeTube Rust core active=" + sNativeLoaded + " version=" + sNativeVersion);
    }

    public static boolean isNativeLoaded() {
        return sNativeLoaded;
    }

    public static String getVersion() {
        return sNativeVersion;
    }

    /** Folds Vietnamese/Latin diacritics and upper-case into lowercase ASCII. */
    public static String foldText(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        if (sNativeLoaded) {
            String res = nativeFoldText(input);
            if (res != null) {
                return res;
            }
        }
        return foldVietnameseAsciiJava(input);
    }

    /** Logarithmic rubber-band resistance for overscroll / interactive drag physics. */
    public static float rubberBand(float offset, float maxRange) {
        if (maxRange <= 0f || offset == 0f) {
            return 0f;
        }
        if (sNativeLoaded) {
            return nativeRubberBand(offset, maxRange);
        }
        float sign = offset < 0f ? -1f : 1f;
        float abs = Math.abs(offset);
        float damped = (1f - (1f / ((abs * 0.55f / maxRange) + 1f))) * maxRange;
        return sign * damped;
    }

    /**
     * Batch-scores settings search entries (Vietnamese diacritic-insensitive + 1-edit typo fuzzy).
     * Returns an array parallel to {@code titles} where lower >= 0 ranks higher and -1 = no match.
     */
    public static int[] scoreSettingsBatch(String[] titles,
                                           String[] contexts,
                                           String[] summaries,
                                           String[] extras,
                                           String query) {
        if (titles == null || titles.length == 0) {
            return new int[0];
        }
        if (sNativeLoaded) {
            int[] nativeScores = nativeScoreSettingsBatch(titles, contexts, summaries, extras, query);
            if (nativeScores != null && nativeScores.length == titles.length) {
                return nativeScores;
            }
        }
        return scoreSettingsBatchJava(titles, contexts, summaries, extras, query);
    }

    /**
     * Filters Shorts (when {@code hideShorts} is true) and removes duplicate non-empty video IDs
     * while preserving feed order, using native Rust FNV-1a hashing on Android.
     */
    public static List<Video> filterAndDedupVideos(List<Video> videos, boolean hideShorts) {
        if (videos == null || videos.isEmpty()) {
            return videos;
        }
        int n = videos.size();
        String[] ids = new String[n];
        boolean[] shorts = new boolean[n];
        for (int i = 0; i < n; i++) {
            Video v = videos.get(i);
            ids[i] = (v != null && v.videoId != null) ? v.videoId : "";
            shorts[i] = v == null || v.isShorts;
        }
        int[] kept = filterDedupIndices(ids, shorts, hideShorts);
        List<Video> out = new ArrayList<>(kept.length);
        for (int idx : kept) {
            if (idx >= 0 && idx < n) {
                Video v = videos.get(idx);
                if (v != null) {
                    out.add(v);
                }
            }
        }
        return out;
    }

    /** Exposed for unit testing and benchmarking of index filtering/dedup logic. */
    static int[] filterDedupIndices(String[] ids, boolean[] shorts, boolean hideShorts) {
        if (ids == null || shorts == null) {
            return new int[0];
        }
        if (sNativeLoaded) {
            int[] res = nativeFilterDedupVideos(ids, shorts, hideShorts);
            if (res != null) {
                return res;
            }
        }
        return filterDedupIndicesJava(ids, shorts, hideShorts);
    }

    /**
     * Single-pass rich-link scanner returning flat quads `[type, startUtf16, endUtf16, seconds]`.
     * Replaces 3 separate Java Regex engines on comment and description rows.
     */
    public static int[] scanRichLinks(String text, boolean includeTimestamps) {
        if (text == null || text.isEmpty()) {
            return new int[0];
        }
        if (sNativeLoaded) {
            int[] res = nativeScanRichLinks(text, includeTimestamps);
            if (res != null) {
                return res;
            }
        }
        return scanRichLinksJava(text, includeTimestamps);
    }

    /** Packs a feed/notifications UTF-8 payload into a CRC32-verified LZ-compressed TTFC blob. */
    public static byte[] packFeedBlob(long savedAtMs, byte[] payload) {
        if (payload == null) {
            return new byte[0];
        }
        if (sNativeLoaded) {
            byte[] packed = nativePackFeedBlob(savedAtMs, payload);
            if (packed != null && packed.length >= TTFC_HEADER_LEN) {
                return packed;
            }
        }
        return packFeedBlobJava(savedAtMs, payload);
    }

    /** Unpacks and CRC32-verifies a TTFC binary blob. Writes timestamp to {@code outSavedAtMs[0]}. */
    public static byte[] unpackFeedBlob(byte[] blob, long[] outSavedAtMs) {
        if (blob == null || blob.length < TTFC_HEADER_LEN) {
            return null;
        }
        if (sNativeLoaded) {
            byte[] unpacked = nativeUnpackFeedBlob(blob, outSavedAtMs);
            if (unpacked != null) {
                return unpacked;
            }
            // Do not silently accept corrupted CRC32 blobs on fallback
            if (blob[0] == 'T' && blob[1] == 'T' && blob[2] == 'F' && blob[3] == 'C' && blob[5] == 1) {
                return null;
            }
        }
        return unpackFeedBlobJava(blob, outSavedAtMs);
    }

    /** Fallback InnerTube createCommentParams Base64 Protobuf token for posting a comment. */
    public static String encodeCreateCommentParams(String videoId) {
        if (videoId == null || videoId.isEmpty()) {
            return "";
        }
        if (sNativeLoaded) {
            String res = nativeEncodeCreateCommentParams(videoId);
            if (res != null && !res.isEmpty()) {
                return res;
            }
        }
        return encodeCreateCommentParamsJava(videoId);
    }

    /** Fallback InnerTube createReplyParams Base64 Protobuf token for replying to a comment. */
    public static String encodeCreateReplyParams(String videoId, String parentCommentId) {
        if (videoId == null || videoId.isEmpty() || parentCommentId == null || parentCommentId.isEmpty()) {
            return "";
        }
        if (sNativeLoaded) {
            String res = nativeEncodeCreateReplyParams(videoId, parentCommentId);
            if (res != null && !res.isEmpty()) {
                return res;
            }
        }
        return encodeCreateReplyParamsJava(videoId, parentCommentId);
    }

    // ---- Pure-Java baselines (host JVM fallback + head-to-head benchmark reference) ----

    static int[] filterDedupIndicesJava(String[] ids, boolean[] shorts, boolean hideShorts) {
        int n = Math.min(ids.length, shorts.length);
        Set<String> seen = new HashSet<>(n);
        int[] tmp = new int[n];
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (hideShorts && shorts[i]) {
                continue;
            }
            String id = ids[i];
            if (id != null && !id.isEmpty() && !seen.add(id)) {
                continue;
            }
            tmp[count++] = i;
        }
        int[] out = new int[count];
        System.arraycopy(tmp, 0, out, 0, count);
        return out;
    }

    static int[] scanRichLinksJava(String s, boolean includeTimestamps) {
        int len = s.length();
        boolean[] taken = new boolean[len];
        List<Integer> list = new ArrayList<>();

        Matcher m = FALLBACK_URL.matcher(s);
        while (m.find()) {
            int end = m.end();
            while (end > m.start() + 1 && ".,;:!?)]}'".indexOf(s.charAt(end - 1)) >= 0) {
                end--;
            }
            list.add(LINK_TYPE_URL);
            list.add(m.start());
            list.add(end);
            list.add(0);
            for (int i = m.start(); i < end; i++) taken[i] = true;
        }

        m = FALLBACK_HASHTAG.matcher(s);
        while (m.find()) {
            if (taken[m.start()]) continue;
            list.add(LINK_TYPE_HASHTAG);
            list.add(m.start());
            list.add(m.end());
            list.add(0);
            for (int i = m.start(); i < m.end(); i++) taken[i] = true;
        }

        if (includeTimestamps) {
            m = FALLBACK_TIMESTAMP.matcher(s);
            while (m.find()) {
                if (taken[m.start()]) continue;
                int secs = 0;
                for (String part : m.group().split(":")) {
                    secs = secs * 60 + Integer.parseInt(part);
                }
                list.add(LINK_TYPE_TIMESTAMP);
                list.add(m.start());
                list.add(m.end());
                list.add(secs);
                for (int i = m.start(); i < m.end(); i++) taken[i] = true;
            }
        }

        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = list.get(i);
        }
        return out;
    }

    static byte[] packFeedBlobJava(long savedAtMs, byte[] payload) {
        CRC32 crc = new CRC32();
        crc.update(payload);
        int crcVal = (int) crc.getValue();
        byte[] out = new byte[TTFC_HEADER_LEN + payload.length];
        System.arraycopy(TTFC_MAGIC, 0, out, 0, 4);
        out[4] = TTFC_VERSION;
        out[5] = 0; // uncompressed in Java fallback
        putLongLE(out, 6, savedAtMs);
        putIntLE(out, 14, payload.length);
        putIntLE(out, 18, crcVal);
        System.arraycopy(payload, 0, out, TTFC_HEADER_LEN, payload.length);
        return out;
    }

    static byte[] unpackFeedBlobJava(byte[] blob, long[] outSavedAtMs) {
        if (blob.length < TTFC_HEADER_LEN
                || blob[0] != 'T' || blob[1] != 'T' || blob[2] != 'F' || blob[3] != 'C'
                || blob[4] != TTFC_VERSION || blob[5] != 0) {
            return null;
        }
        long savedAt = getLongLE(blob, 6);
        int rawLen = getIntLE(blob, 14);
        int expectedCrc = getIntLE(blob, 18);
        if (rawLen < 0 || blob.length != TTFC_HEADER_LEN + rawLen) {
            return null;
        }
        byte[] payload = new byte[rawLen];
        System.arraycopy(blob, TTFC_HEADER_LEN, payload, 0, rawLen);
        CRC32 crc = new CRC32();
        crc.update(payload);
        if ((int) crc.getValue() != expectedCrc) {
            return null;
        }
        if (outSavedAtMs != null && outSavedAtMs.length > 0) {
            outSavedAtMs[0] = savedAt;
        }
        return payload;
    }

    private static String encodeCreateCommentParamsJava(String videoId) {
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        writeProtoBytes(inner, 2, videoId.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream flags = new ByteArrayOutputStream();
        writeProtoVarint(flags, 7, 0);
        writeProtoBytes(inner, 5, flags.toByteArray());
        writeProtoVarint(inner, 8, 1);
        return base64UrlEncode(inner.toByteArray());
    }

    private static String encodeCreateReplyParamsJava(String videoId, String parentCommentId) {
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        writeProtoBytes(inner, 2, videoId.getBytes(StandardCharsets.UTF_8));
        writeProtoBytes(inner, 4, parentCommentId.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream flags = new ByteArrayOutputStream();
        writeProtoVarint(flags, 7, 0);
        writeProtoBytes(inner, 6, flags.toByteArray());
        return base64UrlEncode(inner.toByteArray());
    }

    private static void writeVarint(ByteArrayOutputStream out, long val) {
        while (true) {
            int b = (int) (val & 0x7F);
            val >>>= 7;
            if (val != 0) {
                out.write(b | 0x80);
            } else {
                out.write(b);
                break;
            }
        }
    }

    private static void writeProtoBytes(ByteArrayOutputStream out, int fieldNum, byte[] data) {
        writeVarint(out, ((long) fieldNum << 3) | 2);
        writeVarint(out, data.length);
        out.write(data, 0, data.length);
    }

    private static void writeProtoVarint(ByteArrayOutputStream out, int fieldNum, long val) {
        writeVarint(out, (long) fieldNum << 3);
        writeVarint(out, val);
    }

    private static String base64UrlEncode(byte[] data) {
        final char[] table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        int i = 0;
        while (i + 3 <= data.length) {
            int n = ((data[i] & 0xFF) << 16) | ((data[i + 1] & 0xFF) << 8) | (data[i + 2] & 0xFF);
            sb.append(table[(n >> 18) & 63]).append(table[(n >> 12) & 63])
                    .append(table[(n >> 6) & 63]).append(table[n & 63]);
            i += 3;
        }
        int rem = data.length - i;
        if (rem == 1) {
            int n = (data[i] & 0xFF) << 16;
            sb.append(table[(n >> 18) & 63]).append(table[(n >> 12) & 63]).append("==");
        } else if (rem == 2) {
            int n = ((data[i] & 0xFF) << 16) | ((data[i + 1] & 0xFF) << 8);
            sb.append(table[(n >> 18) & 63]).append(table[(n >> 12) & 63])
                    .append(table[(n >> 6) & 63]).append('=');
        }
        return sb.toString();
    }

    private static void putIntLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static int getIntLE(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static void putLongLE(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) {
            b[off + i] = (byte) ((v >>> (i * 8)) & 0xFF);
        }
    }

    private static long getLongLE(byte[] b, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v |= ((long) (b[off + i] & 0xFF)) << (i * 8);
        }
        return v;
    }

    static int[] scoreSettingsBatchJava(String[] titles,
                                        String[] contexts,
                                        String[] summaries,
                                        String[] extras,
                                        String query) {
        int n = titles.length;
        int[] out = new int[n];
        String q = foldVietnameseAsciiJava(query == null ? "" : query.trim());
        if (q.isEmpty()) {
            for (int i = 0; i < n; i++) {
                out[i] = -1;
            }
            return out;
        }
        String[] words = q.split("\\s+");
        for (int i = 0; i < n; i++) {
            out[i] = scoreEntryJava(titles[i], contexts[i], summaries[i], extras[i], words);
        }
        return out;
    }

    private static int scoreEntryJava(String title, String context, String summary, String extra, String[] words) {
        String ft = foldVietnameseAsciiJava(title);
        String fc = foldVietnameseAsciiJava(context);
        String fs = foldVietnameseAsciiJava(summary);
        String fe = foldVietnameseAsciiJava(extra);
        int worst = 0;
        for (String w : words) {
            if (w.isEmpty()) {
                continue;
            }
            int rank = matchRank(ft, w, 0);
            if (rank < 0) rank = matchRank(fc, w, 1);
            if (rank < 0) rank = matchRank(fs, w, 2);
            if (rank < 0) rank = matchRank(fe, w, 3);
            if (rank < 0) {
                return -1;
            }
            if (rank > worst) {
                worst = rank;
            }
        }
        return worst;
    }

    private static int matchRank(String haystack, String needle, int baseRank) {
        if (haystack.contains(needle)) {
            return baseRank;
        }
        if (needle.length() >= 4) {
            int start = 0;
            int len = haystack.length();
            for (int i = 0; i <= len; i++) {
                if (i == len || !Character.isLetterOrDigit(haystack.charAt(i))) {
                    if (i - start >= 4 && isFuzzyDistance1(haystack.substring(start, i), needle)) {
                        return baseRank + 4;
                    }
                    start = i + 1;
                }
            }
        }
        return -1;
    }

    private static boolean isFuzzyDistance1(String a, String b) {
        int la = a.length();
        int lb = b.length();
        if (la < 4 || lb < 4 || Math.abs(la - lb) > 1) {
            return false;
        }
        int i = 0;
        int j = 0;
        int edits = 0;
        while (i < la && j < lb) {
            if (a.charAt(i) == b.charAt(j)) {
                i++;
                j++;
            } else {
                if (++edits > 1) {
                    return false;
                }
                if (la > lb) {
                    i++;
                } else if (lb > la) {
                    j++;
                } else {
                    i++;
                    j++;
                }
            }
        }
        if (i < la || j < lb) {
            edits++;
        }
        return edits <= 1;
    }

    private static String foldVietnameseAsciiJava(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if (ch >= '\u0300' && ch <= '\u036F') {
                continue;
            }
            switch (ch) {
                case 'đ': case 'Đ': out.append('d'); break;
                case 'á': case 'à': case 'ả': case 'ã': case 'ạ':
                case 'ă': case 'ắ': case 'ằ': case 'ẳ': case 'ẵ': case 'ặ':
                case 'â': case 'ấ': case 'ầ': case 'ẩ': case 'ẫ': case 'ậ':
                case 'Á': case 'À': case 'Ả': case 'Ã': case 'Ạ':
                case 'Ă': case 'Ắ': case 'Ằ': case 'Ẳ': case 'Ẵ': case 'Ặ':
                case 'Â': case 'Ấ': case 'Ầ': case 'Ẩ': case 'Ẫ': case 'Ậ':
                case 'ä': case 'Ä': case 'å': case 'Å':
                    out.append('a'); break;
                case 'é': case 'è': case 'ẻ': case 'ẽ': case 'ẹ':
                case 'ê': case 'ế': case 'ề': case 'ể': case 'ễ': case 'ệ':
                case 'É': case 'È': case 'Ẻ': case 'Ẽ': case 'Ẹ':
                case 'Ê': case 'Ế': case 'Ề': case 'Ể': case 'Ễ': case 'Ệ':
                case 'ë': case 'Ë':
                    out.append('e'); break;
                case 'í': case 'ì': case 'ỉ': case 'ĩ': case 'ị':
                case 'Í': case 'Ì': case 'Ỉ': case 'Ĩ': case 'Ị':
                case 'î': case 'Î': case 'ï': case 'Ï':
                    out.append('i'); break;
                case 'ó': case 'ò': case 'ỏ': case 'õ': case 'ọ':
                case 'ô': case 'ố': case 'ồ': case 'ổ': case 'ỗ': case 'ộ':
                case 'ơ': case 'ớ': case 'ờ': case 'ở': case 'ỡ': case 'ợ':
                case 'Ó': case 'Ò': case 'Ỏ': case 'Õ': case 'Ọ':
                case 'Ô': case 'Ố': case 'Ồ': case 'Ổ': case 'Ỗ': case 'Ộ':
                case 'Ơ': case 'Ớ': case 'Ờ': case 'Ở': case 'Ỡ': case 'Ợ':
                case 'ö': case 'Ö': case 'ø': case 'Ø':
                    out.append('o'); break;
                case 'ú': case 'ù': case 'ủ': case 'ũ': case 'ụ':
                case 'ư': case 'ứ': case 'ừ': case 'ử': case 'ữ': case 'ự':
                case 'Ú': case 'Ù': case 'Ủ': case 'Ũ': case 'Ụ':
                case 'Ư': case 'Ứ': case 'Ừ': case 'Ử': case 'Ữ': case 'Ự':
                case 'û': case 'Û': case 'ü': case 'Ü':
                    out.append('u'); break;
                case 'ý': case 'ỳ': case 'ỷ': case 'ỹ': case 'ỵ':
                case 'Ý': case 'Ỳ': case 'Ỷ': case 'Ỹ': case 'Ỵ':
                case 'ÿ': case 'Ÿ':
                    out.append('y'); break;
                case 'ñ': case 'Ñ': out.append('n'); break;
                case 'ç': case 'Ç': out.append('c'); break;
                default:
                    if (ch >= 'A' && ch <= 'Z') {
                        out.append((char) (ch + 32));
                    } else {
                        out.append(String.valueOf(ch).toLowerCase(Locale.ROOT));
                    }
                    break;
            }
        }
        return out.toString();
    }

    private static native String nativeVersion();
    private static native String nativeFoldText(String input);
    private static native float nativeRubberBand(float offset, float maxRange);
    private static native int[] nativeScoreSettingsBatch(String[] titles,
                                                         String[] contexts,
                                                         String[] summaries,
                                                         String[] extras,
                                                         String query);
    private static native int[] nativeFilterDedupVideos(String[] videoIds,
                                                        boolean[] isShorts,
                                                        boolean hideShorts);
    private static native int[] nativeScanRichLinks(String input, boolean includeTimestamps);
    private static native byte[] nativePackFeedBlob(long savedAtMs, byte[] payload);
    private static native byte[] nativeUnpackFeedBlob(byte[] blob, long[] outSavedAtMs);
    private static native String nativeEncodeCreateCommentParams(String videoId);
    private static native String nativeEncodeCreateReplyParams(String videoId, String parentCommentId);
}
