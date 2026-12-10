package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import android.util.Log;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * JNI bridge to TubeTube's native Rust core ({@code libtubetube_rust.so}).
 *
 * Accelerates CPU/allocation-heavy text and collection paths on Android:
 * - Full Vietnamese + Latin Unicode diacritic folding & fuzzy Levenshtein-1 search scoring
 * - Zero-GC FNV-1a 64-bit video feed deduplication & Shorts filtering
 * - Tactile rubber-band physics for DesignBookmark-inspired drag/dock interactions
 *
 * Seamlessly falls back to identical pure-Java implementations when running on host JVM unit tests
 * where Android native libraries are not loaded.
 */
public final class TubeTubeRustBridge {
    private static final String TAG = "TubeTubeRust";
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

    /** Exposed for direct unit testing of index filtering/dedup logic. */
    static int[] filterDedupIndices(String[] ids, boolean[] shorts, boolean hideShorts) {
        if (ids == null || shorts == null) {
            return new int[0];
        }
        int n = Math.min(ids.length, shorts.length);
        if (sNativeLoaded) {
            int[] res = nativeFilterDedupVideos(ids, shorts, hideShorts);
            if (res != null) {
                return res;
            }
        }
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

    // ---- Pure-Java fallback (mirrors rust/tubetube_core/src/lib.rs identically) ----

    private static int[] scoreSettingsBatchJava(String[] titles,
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
}
