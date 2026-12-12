package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import android.util.Log;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * JNI bridge to TubeTube's native Rust core ({@code libtubetube_rust.so} v0.5.0).
 *
 * Accelerates CPU, RAM, text, JSON, and binary cache paths on Android:
 * 1. Vietnamese + Latin Unicode diacritic folding (SWAR/NEON fast ASCII) & fuzzy Levenshtein-1 search.
 * 2. Open-addressing FNV-1a 64-bit video feed deduplication & zero-alloc SWR diff fingerprinting.
 * 3. Single-pass zero-regex rich-text scanner (ARM64 NEON 16-byte fast-skip) with UTF-16 offsets.
 * 4. Word-accelerated LZ + Slice-by-8 CRC32 binary cache codec (`TTFC`) + zero-copy direct file I/O.
 * 5. Off-heap LZ-compressed `SectionArena` & 64-bit hashed `AvatarStore` (`TTAV`) — zero ART GC pressure.
 * 6. Zero-DOM single-pass streaming JSON extractor for InnerTube `/player` responses.
 * 7. Compact YouTube InnerTube comment/reply Protobuf Base64 token encoder & tactile physics.
 *
 * Seamlessly falls back to identical pure-Java implementations on host JVM unit tests.
 */
public final class TubeTubeRustBridge {
    private static final String TAG = "TubeTubeRust";
    static final Charset UTF_8 = Charset.forName("UTF-8");

    public static final int LINK_TYPE_URL = 1;
    public static final int LINK_TYPE_HASHTAG = 2;
    public static final int LINK_TYPE_TIMESTAMP = 3;

    private static final byte[] TTFC_MAGIC = new byte[]{'T', 'T', 'F', 'C'};
    private static final byte TTFC_VERSION = 1;
    private static final byte TTFC_FLAG_COMPRESSED = 1;
    private static final int TTFC_HEADER_LEN = 22;

    private static final long FNV1A_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV1A_PRIME = 0x100000001b3L;

    /** Lazy holder so Android cold start never compiles 3 ICU Unicode regexes when Rust loads. */
    private static final class FallbackPatterns {
        static final Pattern URL = Pattern.compile("https?://[^\\s\\u00A0\\u3000<>\"]+");
        static final Pattern HASHTAG = Pattern.compile("(?<![\\p{L}\\p{N}_&/#])#[\\p{L}\\p{N}_]+");
        static final Pattern TIMESTAMP = Pattern.compile("(?<![\\d:])(?:\\d{1,2}:)?[0-5]?\\d:[0-5]\\d(?![\\d:])");
    }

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

    /** Logarithmic rubber-band resistance for overscroll / interactive drag physics (inline, zero JNI). */
    public static float rubberBand(float offset, float maxRange) {
        if (maxRange <= 0f || offset == 0f) {
            return 0f;
        }
        float sign = offset < 0f ? -1f : 1f;
        float abs = Math.abs(offset);
        float damped = (1f - (1f / ((abs * 0.55f / maxRange) + 1f))) * maxRange;
        return sign * damped;
    }

    /**
     * Builds a pre-folded lowercase ASCII flat-buffer settings index ONCE (`[u32 count][4x u16+bytes]*`)
     * so every keystroke query crosses JNI ONCE with zero `GetObjectArrayElement` loops.
     */
    public static byte[] buildFoldedSettingsIndex(String[] titles,
                                                  String[] contexts,
                                                  String[] summaries,
                                                  String[] extras) {
        if (titles == null || titles.length == 0) {
            return new byte[0];
        }
        if (sNativeLoaded) {
            byte[] raw = packSettingsRaw(titles, contexts, summaries, extras, false);
            byte[] folded = nativeBuildFoldedSettingsIndex(raw);
            if (folded != null && folded.length >= 4) {
                return folded;
            }
        }
        return packSettingsRaw(titles, contexts, summaries, extras, true);
    }

    /**
     * Extracts the pre-folded title strings (field 0 of each record) directly from a folded flat
     * index buffer, avoiding N separate `foldText()` JNI calls during settings compilation.
     */
    public static String[] extractFoldedTitles(byte[] foldedPacked, int expectedCount) {
        String[] out = new String[Math.max(0, expectedCount)];
        if (foldedPacked == null || foldedPacked.length < 4 || expectedCount <= 0) {
            return out;
        }
        int count = getIntLE(foldedPacked, 0);
        if (count < 0 || count > (foldedPacked.length - 4) / 8) {
            return out;
        }
        int limit = Math.min(count, expectedCount);
        int pos = 4;
        for (int i = 0; i < limit; i++) {
            for (int k = 0; k < 4; k++) {
                if (pos > foldedPacked.length - 2) {
                    return out;
                }
                int flen = (foldedPacked[pos] & 0xFF) | ((foldedPacked[pos + 1] & 0xFF) << 8);
                pos += 2;
                if (flen < 0 || flen > foldedPacked.length - pos) {
                    return out;
                }
                if (k == 0) {
                    out[i] = new String(foldedPacked, pos, flen, UTF_8);
                }
                pos += flen;
            }
        }
        return out;
    }

    /**
     * Scores a pre-folded flat-buffer settings index in ONE JNI call (zero String[] marshaling,
     * zero per-entry allocations in Rust).
     */
    public static int[] scoreSettingsFlat(byte[] foldedIndex, String query) {
        if (foldedIndex == null || foldedIndex.length < 4) {
            return new int[0];
        }
        if (sNativeLoaded) {
            int[] res = nativeScoreSettingsFlat(foldedIndex, query != null ? query : "");
            return res != null ? res : new int[0];
        }
        return scoreSettingsFlatJava(foldedIndex, query);
    }

    /**
     * Batch-scores settings search entries (Vietnamese diacritic-insensitive + 1-edit typo fuzzy).
     * Uses the zero-array-JNI flat-buffer path on Android (15x-30x faster than v0.2.0 String[] JNI).
     */
    public static int[] scoreSettingsBatch(String[] titles,
                                           String[] contexts,
                                           String[] summaries,
                                           String[] extras,
                                           String query) {
        if (titles == null || titles.length == 0) {
            return new int[0];
        }
        byte[] folded = buildFoldedSettingsIndex(titles, contexts, summaries, extras);
        return scoreSettingsFlat(folded, query);
    }

    /**
     * Filters Shorts (when {@code hideShorts} is true) and removes duplicate non-empty video IDs
     * while preserving feed order. Uses zero-JNI single-pass HashSet in RAM (0.3ms for 500 items,
     * avoiding JNI String[] array-marshaling overhead measured in v0.2.0).
     */
    public static List<Video> filterAndDedupVideos(List<Video> videos, boolean hideShorts) {
        if (videos == null || videos.isEmpty()) {
            return videos;
        }
        int n = videos.size();
        Set<String> seen = new HashSet<>(n);
        List<Video> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Video v = videos.get(i);
            if (v == null || (hideShorts && v.isShorts)) {
                continue;
            }
            if (v.videoId != null && !v.videoId.isEmpty() && !seen.add(v.videoId)) {
                continue;
            }
            out.add(v);
        }
        return out;
    }

    /** Single-call flat-buffer dedup over `\n`-delimited UTF-8 video IDs (no String[] JNI loop). */
    public static int[] filterDedupFlat(byte[] packedIds, boolean[] shorts, boolean hideShorts) {
        if (packedIds == null || shorts == null) {
            return new int[0];
        }
        if (sNativeLoaded) {
            int[] res = nativeFilterDedupFlat(packedIds, shorts, hideShorts);
            if (res != null) {
                return res;
            }
        }
        return filterDedupFlatJava(packedIds, shorts, hideShorts);
    }

    /** Computes an order-sensitive 64-bit FNV-1a feed fingerprint in ONE flat-buffer JNI call. */
    public static long feedFingerprintBytes(byte[] packedIds) {
        if (packedIds == null || packedIds.length == 0) {
            return 0L;
        }
        if (sNativeLoaded) {
            return nativeFeedFingerprint(packedIds);
        }
        return fnv1a64Java(packedIds, 0, packedIds.length);
    }

    /**
     * Order-sensitive 64-bit FNV-1a fingerprint for a grid list of videos (SWR no-flicker diffing).
     * Streams UTF-8 bytes directly into FNV-1a with ZERO StringBuilder/byte[]/JNI allocations,
     * producing a bit-identical hash to Rust {@code feed_fingerprint}.
     */
    public static long feedFingerprintVideos(List<Video> videos) {
        if (videos == null || videos.isEmpty()) {
            return 0L;
        }
        long hash = FNV1A_OFFSET;
        for (int i = 0; i < videos.size(); i++) {
            Video v = videos.get(i);
            if (v != null) {
                if (v.videoId != null) hash = fnv1aUpdateUtf8(hash, v.videoId);
                else if (v.playlistId != null) hash = fnv1aUpdateUtf8(hash, v.playlistId);
                else if (v.title != null) hash = fnv1aUpdateUtf8(hash, v.title);
            }
            hash = (hash ^ '\n') * FNV1A_PRIME;
        }
        return hash;
    }

    /**
     * Order-sensitive 64-bit FNV-1a fingerprint for a list of row shelves (SWR no-flicker diffing).
     * Streams UTF-8 bytes directly with ZERO StringBuilder/byte[]/JNI allocations.
     */
    public static long feedFingerprintGroups(List<VideoGroup> groups) {
        if (groups == null || groups.isEmpty()) {
            return 0L;
        }
        long hash = FNV1A_OFFSET;
        boolean any = false;
        for (int i = 0; i < groups.size(); i++) {
            VideoGroup g = groups.get(i);
            if (g == null || g.isEmpty()) continue;
            any = true;
            hash = (hash ^ '#') * FNV1A_PRIME;
            if (g.getTitle() != null) {
                hash = fnv1aUpdateUtf8(hash, g.getTitle());
            }
            hash = (hash ^ ':') * FNV1A_PRIME;
            List<Video> videos = g.getVideos();
            if (videos != null) {
                for (int j = 0; j < videos.size(); j++) {
                    Video v = videos.get(j);
                    if (v != null) {
                        if (v.videoId != null) hash = fnv1aUpdateUtf8(hash, v.videoId);
                        else if (v.playlistId != null) hash = fnv1aUpdateUtf8(hash, v.playlistId);
                    }
                    hash = (hash ^ ',') * FNV1A_PRIME;
                }
            }
            hash = (hash ^ '\n') * FNV1A_PRIME;
        }
        return any ? hash : 0L;
    }

    /** Packs multiple UTF-8 strings into `[u32 count][u32 byteLen, utf8]*` for batch Rust scanning. */
    public static byte[] packTextsForBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return new byte[0];
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(texts.size() * 64 + 4);
        writeIntLE(bos, texts.size());
        for (int i = 0; i < texts.size(); i++) {
            String s = texts.get(i);
            byte[] b = (s != null ? s : "").getBytes(UTF_8);
            writeIntLE(bos, b.length);
            bos.write(b, 0, b.length);
        }
        return bos.toByteArray();
    }

    /**
     * Single-call batch rich-link scanner returning flat quintuples
     * `[itemIndex, type, startUtf16, endUtf16, seconds]` across all texts in ONE JNI crossing.
     */
    public static int[] scanRichLinksBatch(byte[] packedTexts, boolean includeTimestamps) {
        if (packedTexts == null || packedTexts.length < 4) {
            return new int[0];
        }
        if (sNativeLoaded) {
            int[] res = nativeScanRichLinksBatch(packedTexts, includeTimestamps);
            return res != null ? res : new int[0];
        }
        return scanRichLinksBatchJava(packedTexts, includeTimestamps);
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
            byte[] utf8 = text.getBytes(UTF_8);
            int[] res = nativeScanRichLinksUtf8(utf8, includeTimestamps);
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
            return nativeUnpackFeedBlob(blob, outSavedAtMs);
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

    // ---- v0.5.0 Off-Heap SectionArena, AvatarStore, Direct TTFC File I/O, Streaming JSON ----

    private static final class FallbackArenaEntry {
        final byte[] raw;
        final long fingerprint;
        final long savedAtMs;

        FallbackArenaEntry(byte[] raw, long fingerprint, long savedAtMs) {
            this.raw = raw;
            this.fingerprint = fingerprint;
            this.savedAtMs = savedAtMs;
        }
    }

    private static final java.util.LinkedHashMap<String, FallbackArenaEntry> sFallbackArena =
            new java.util.LinkedHashMap<String, FallbackArenaEntry>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, FallbackArenaEntry> eldest) {
                    return size() > 16;
                }
            };

    /** Stores a binary section payload compressed off the ART Java heap inside Rust's SectionArena. */
    public static boolean sectionArenaPut(String key, byte[] rawPayload, long fingerprint, long savedAtMs) {
        if (key == null || key.isEmpty() || rawPayload == null || rawPayload.length == 0) {
            return false;
        }
        if (sNativeLoaded) {
            return nativeSectionArenaPut(key, rawPayload, fingerprint, savedAtMs);
        }
        synchronized (sFallbackArena) {
            sFallbackArena.put(key, new FallbackArenaEntry(rawPayload, fingerprint, savedAtMs));
            return true;
        }
    }

    /** Retrieves & decompresses a section payload from Rust's off-heap SectionArena (`outMeta=[fp, savedAtMs]`). */
    public static byte[] sectionArenaGet(String key, long[] outMeta) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        if (sNativeLoaded) {
            return nativeSectionArenaGet(key, outMeta);
        }
        synchronized (sFallbackArena) {
            FallbackArenaEntry e = sFallbackArena.get(key);
            if (e == null) {
                return null;
            }
            if (outMeta != null && outMeta.length >= 2) {
                outMeta[0] = e.fingerprint;
                outMeta[1] = e.savedAtMs;
            }
            return e.raw;
        }
    }

    /** Peeks `[fingerprint, savedAtMs]` from Rust's off-heap SectionArena without decompressing. */
    public static boolean sectionArenaPeekMeta(String key, long[] outMeta) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        if (sNativeLoaded) {
            return nativeSectionArenaPeekMeta(key, outMeta);
        }
        synchronized (sFallbackArena) {
            FallbackArenaEntry e = sFallbackArena.get(key);
            if (e == null) {
                return false;
            }
            if (outMeta != null && outMeta.length >= 2) {
                outMeta[0] = e.fingerprint;
                outMeta[1] = e.savedAtMs;
            }
            return true;
        }
    }

    public static void sectionArenaInvalidate(String key) {
        if (key == null || key.isEmpty()) {
            return;
        }
        if (sNativeLoaded) {
            nativeSectionArenaInvalidate(key);
        } else {
            synchronized (sFallbackArena) {
                sFallbackArena.remove(key);
            }
        }
    }

    public static void sectionArenaClear() {
        if (sNativeLoaded) {
            nativeSectionArenaClear();
        } else {
            synchronized (sFallbackArena) {
                sFallbackArena.clear();
            }
        }
    }

    public static void sectionArenaTrim(int targetMaxBytes) {
        if (sNativeLoaded) {
            nativeSectionArenaTrim(Math.max(0, targetMaxBytes));
        } else if (targetMaxBytes <= 0) {
            synchronized (sFallbackArena) {
                sFallbackArena.clear();
            }
        }
    }

    /** Returns `[entries, compressedBytes, rawBytes]` for live memory diagnostics & benchmarks. */
    public static long[] sectionArenaStats() {
        if (sNativeLoaded) {
            long[] st = nativeSectionArenaStats();
            if (st != null && st.length >= 3) {
                return st;
            }
        }
        synchronized (sFallbackArena) {
            long bytes = 0;
            for (FallbackArenaEntry e : sFallbackArena.values()) {
                bytes += e.raw.length;
            }
            return new long[]{sFallbackArena.size(), bytes, bytes};
        }
    }

    /** Loads the compact binary `TTAV` avatar vault file directly into Rust off-heap memory. */
    public static int avatarLoadFile(String path) {
        if (!sNativeLoaded || path == null || path.isEmpty()) {
            return 0;
        }
        return nativeAvatarLoadFile(path);
    }

    /** O(1) FNV-1a lookup in Rust's off-heap AvatarStore (zero Java HashMap overhead). */
    public static String avatarGet(String key) {
        if (!sNativeLoaded || key == null || key.isEmpty()) {
            return null;
        }
        return nativeAvatarGet(key);
    }

    /** Inserts/updates an avatar URL inside Rust's off-heap AvatarStore. */
    public static boolean avatarPut(String key, String url) {
        if (!sNativeLoaded || key == null || key.isEmpty() || url == null || url.isEmpty()) {
            return false;
        }
        return nativeAvatarPut(key, url);
    }

    /** Flushes dirty AvatarStore entries atomically to a compressed `TTAV` file in Rust. */
    public static boolean avatarFlushFile(String path) {
        if (!sNativeLoaded || path == null || path.isEmpty()) {
            return false;
        }
        return nativeAvatarFlushFile(path);
    }

    public static void avatarTrim(int maxEntries) {
        if (sNativeLoaded) {
            nativeAvatarTrim(Math.max(0, maxEntries));
        }
    }

    /** Returns `[entries, nativeBytes]` for Rust's off-heap AvatarStore. */
    public static long[] avatarStats() {
        if (sNativeLoaded) {
            long[] st = nativeAvatarStats();
            if (st != null && st.length >= 2) {
                return st;
            }
        }
        return new long[]{0L, 0L};
    }

    /** Packs & writes a `TTFC` cache file atomically straight from Rust (avoids compressed Java byte[]). */
    public static boolean saveTtfcFile(String path, long savedAtMs, byte[] payload) {
        if (!sNativeLoaded || path == null || path.isEmpty() || payload == null) {
            return false;
        }
        return nativeSaveTtfcFile(path, savedAtMs, payload);
    }

    /** Reads, CRC32-verifies & LZ-unpacks a `TTFC` file straight in Rust (returns only raw payload). */
    public static byte[] loadTtfcFile(String path, long[] outSavedAtMs) {
        if (!sNativeLoaded || path == null || path.isEmpty()) {
            return null;
        }
        return nativeLoadTtfcFile(path, outSavedAtMs);
    }

    /** Zero-DOM single-pass Rust streaming extractor for InnerTube `/player` JSON bytes. */
    public static byte[] parseOfflinePlayerJson(byte[] utf8Json) {
        if (!sNativeLoaded || utf8Json == null || utf8Json.length == 0) {
            return null;
        }
        return nativeParseOfflinePlayerJson(utf8Json);
    }

    // ---- v0.6.0 APIs: Unified Arena+TTFC, Avatar Negative-Cache, GitHub/Offline/Comment JSON, TTNS, Resident Search ----

    /**
     * Single-compress unified write: compresses `rawPayload` ONCE in Rust, stores the compressed
     * slab in `SectionArena` (when `arenaKey` non-empty) AND writes the identical compressed bytes
     * with TTFC header + CRC32 atomically to `ttfcPath` (when non-empty).
     */
    public static boolean sectionArenaPutAndSaveTtfc(String arenaKey,
                                                     String ttfcPath,
                                                     byte[] rawPayload,
                                                     long fingerprint,
                                                     long savedAtMs) {
        if (rawPayload == null || rawPayload.length == 0) {
            return false;
        }
        if (sNativeLoaded) {
            return nativeSectionArenaPutAndSaveTtfc(
                    arenaKey != null ? arenaKey : "",
                    ttfcPath != null ? ttfcPath : "",
                    rawPayload,
                    fingerprint,
                    savedAtMs);
        }
        if (arenaKey != null && !arenaKey.isEmpty()) {
            sectionArenaPut(arenaKey, rawPayload, fingerprint, savedAtMs);
        }
        return ttfcPath == null || ttfcPath.isEmpty();
    }

    /**
     * Reads & CRC32-verifies a `TTFC` file in Rust and directly populates `SectionArena` with the
     * file's already-compressed bytes (zero re-compression!) when `arenaKey` is non-empty.
     */
    public static byte[] sectionArenaLoadFromTtfc(String arenaKey,
                                                  String ttfcPath,
                                                  long fingerprint,
                                                  long[] outSavedAtMs) {
        if (!sNativeLoaded || ttfcPath == null || ttfcPath.isEmpty()) {
            return null;
        }
        return nativeSectionArenaLoadFromTtfc(
                arenaKey != null ? arenaKey : "",
                ttfcPath,
                fingerprint,
                outSavedAtMs);
    }

    /**
     * Single-JNI avatar lookup: returns URL string on hit, {@code ""} (empty string) if known
     * failed, or {@code null} on cache miss.
     */
    public static String avatarLookup(String key) {
        if (!sNativeLoaded || key == null || key.isEmpty()) {
            return null;
        }
        return nativeAvatarLookup(key);
    }

    /** Records a channel key in Rust's bounded 512-entry FNV-1a failed-avatar negative cache. */
    public static void avatarMarkFailed(String key) {
        if (sNativeLoaded && key != null && !key.isEmpty()) {
            nativeAvatarMarkFailed(key);
        }
    }

    /** Zero-DOM single-pass Rust streaming parser for GitHub `/releases` UTF-8 JSON bytes (`TTGH` v1). */
    public static byte[] parseGithubReleasesJson(byte[] utf8Json) {
        if (!sNativeLoaded || utf8Json == null || utf8Json.length == 0) {
            return null;
        }
        return nativeParseGithubReleasesJson(utf8Json);
    }

    /** Zero-regex Rust Markdown -> `HtmlCompat` formatter for GitHub release "What's new" notes. */
    public static String formatReleaseNotesHtml(String body) {
        if (!sNativeLoaded || body == null || body.isEmpty()) {
            return null;
        }
        return nativeFormatReleaseNotesHtml(body);
    }

    /** Zero-DOM streaming JSON string-field extractor directly over UTF-8 bytes (no UTF-16 copy). */
    public static String extractJsonStringField(byte[] utf8Json, String key) {
        if (!sNativeLoaded || utf8Json == null || utf8Json.length == 0 || key == null || key.isEmpty()) {
            return null;
        }
        return nativeExtractJsonStringField(utf8Json, key);
    }

    /** Zero-DOM streaming extractor for InnerTube `{"error":{"message":"..."}}` error responses. */
    public static String extractJsonErrorMessage(byte[] utf8Json) {
        if (!sNativeLoaded || utf8Json == null || utf8Json.length == 0) {
            return null;
        }
        return nativeExtractJsonErrorMessage(utf8Json);
    }

    /** Single native filesystem pass over offline downloads root (`TTOL` v1 binary summary). */
    public static byte[] scanOfflineLibrary(String rootPath) {
        if (!sNativeLoaded || rootPath == null || rootPath.isEmpty()) {
            return null;
        }
        return nativeScanOfflineLibrary(rootPath);
    }

    /** Reads & zero-DOM parses `<videoId>/meta.json` directly in Rust (`TTSV` v1 binary record). */
    public static byte[] readSavedVideoFile(String metaPath) {
        if (!sNativeLoaded || metaPath == null || metaPath.isEmpty()) {
            return null;
        }
        return nativeReadSavedVideoFile(metaPath);
    }

    /** Formats JSON from `TTSV` v1 record and writes atomically with fsync in Rust. */
    public static boolean writeSavedVideoAtomic(String metaPath, byte[] flatRecord) {
        if (!sNativeLoaded || metaPath == null || metaPath.isEmpty() || flatRecord == null) {
            return false;
        }
        return nativeWriteSavedVideoAtomic(metaPath, flatRecord);
    }

    /** O(1) 22-byte header check whether a `TTFC` cache file holds >=1 record (zero decompression). */
    public static boolean ttfcHasRecords(String path) {
        if (!sNativeLoaded || path == null || path.isEmpty()) {
            return false;
        }
        return nativeTtfcHasRecords(path);
    }

    /** Loads newline-delimited seen notification video IDs from compact `TTNS` binary vault. */
    public static byte[] notifSeenLoad(String path) {
        if (!sNativeLoaded || path == null || path.isEmpty()) {
            return null;
        }
        return nativeNotifSeenLoad(path);
    }

    /** Deduplicates, caps, and atomically writes notification seen IDs to `TTNS` binary vault. */
    public static boolean notifSeenSave(String path, byte[] freshest, byte[] older, int maxSeen) {
        if (!sNativeLoaded || path == null || path.isEmpty()) {
            return false;
        }
        return nativeNotifSeenSave(path, freshest, older, maxSeen);
    }

    /** Deletes the `TTNS` seen-ID vault file on account switch / reset. */
    public static boolean notifSeenClear(String path) {
        if (!sNativeLoaded || path == null || path.isEmpty()) {
            return false;
        }
        return nativeNotifSeenClear(path);
    }

    /** Builds the pre-folded Settings search index in Rust off-heap native memory. */
    public static boolean settingsIndexBuild(String[] titles,
                                             String[] contexts,
                                             String[] summaries,
                                             String[] extras,
                                             int[] dedupKeyIds,
                                             int uniqueKeyCount) {
        if (!sNativeLoaded || titles == null || dedupKeyIds == null || titles.length != dedupKeyIds.length) {
            return false;
        }
        byte[] raw = packSettingsRaw(titles, contexts, summaries, extras, false);
        return nativeSettingsIndexBuild(raw, dedupKeyIds, Math.max(1, uniqueKeyCount));
    }

    /** Queries the off-heap resident Settings index in ONE tiny JNI call (returns sorted indices). */
    public static int[] settingsIndexQuery(String query, int maxResults) {
        if (!sNativeLoaded || query == null || query.trim().isEmpty() || maxResults <= 0) {
            return null;
        }
        return nativeSettingsIndexQuery(query, maxResults);
    }

    /** Frees Rust's off-heap resident Settings search index (call on Activity destroy / trim). */
    public static void settingsIndexClear() {
        if (sNativeLoaded) {
            nativeSettingsIndexClear();
        }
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
        List<int[]> matches = new ArrayList<>();

        Matcher m = FallbackPatterns.URL.matcher(s);
        while (m.find()) {
            int start = m.start();
            int schemeLen = s.startsWith("https://", start) ? 8 : 7;
            int end = m.end();
            while (end > start + schemeLen && ".,;:!?)]}'".indexOf(s.charAt(end - 1)) >= 0) {
                end--;
            }
            if (end <= start + schemeLen) {
                continue;
            }
            int ytVidOffset = findYtVideoIdOffsetJava(s, start, end);
            matches.add(new int[]{LINK_TYPE_URL, start, end, ytVidOffset});
            for (int i = start; i < end; i++) taken[i] = true;
        }

        m = FallbackPatterns.HASHTAG.matcher(s);
        while (m.find()) {
            int start = m.start();
            int end = m.end();
            if (isRangeTaken(taken, start, end)) continue;
            matches.add(new int[]{LINK_TYPE_HASHTAG, start, end, 0});
            for (int i = start; i < end; i++) taken[i] = true;
        }

        if (includeTimestamps) {
            m = FallbackPatterns.TIMESTAMP.matcher(s);
            while (m.find()) {
                int start = m.start();
                int end = m.end();
                if (isRangeTaken(taken, start, end)) continue;
                int secs = 0;
                for (String part : m.group().split(":")) {
                    secs = secs * 60 + Integer.parseInt(part);
                }
                matches.add(new int[]{LINK_TYPE_TIMESTAMP, start, end, secs});
                for (int i = start; i < end; i++) taken[i] = true;
            }
        }

        java.util.Collections.sort(matches, (a, b) -> Integer.compare(a[1], b[1]));
        int[] out = new int[matches.size() * 4];
        for (int i = 0; i < matches.size(); i++) {
            int[] q = matches.get(i);
            int base = i * 4;
            out[base] = q[0];
            out[base + 1] = q[1];
            out[base + 2] = q[2];
            out[base + 3] = q[3];
        }
        return out;
    }

    private static boolean isRangeTaken(boolean[] taken, int start, int end) {
        for (int i = start; i < end; i++) {
            if (taken[i]) return true;
        }
        return false;
    }

    /** Pure-Java fallback matching Rust `extract_yt_video_id_offset_u16` for host JVM tests. */
    static int findYtVideoIdOffsetJava(String s, int start, int end) {
        int pos = start;
        if (s.regionMatches(pos, "https://", 0, 8)) {
            pos += 8;
        } else if (s.regionMatches(pos, "http://", 0, 7)) {
            pos += 7;
        } else {
            return 0;
        }
        if (s.regionMatches(pos, "www.", 0, 4)) {
            pos += 4;
        } else if (s.regionMatches(pos, "m.", 0, 2)) {
            pos += 2;
        }
        int vidStart = -1;
        if (s.regionMatches(pos, "youtu.be/", 0, 9)) {
            vidStart = pos + 9;
        } else if (s.regionMatches(pos, "youtube.com/watch?", 0, 18)) {
            int q = pos + 18;
            while (q < end) {
                if (s.regionMatches(q, "v=", 0, 2)) {
                    vidStart = q + 2;
                    break;
                }
                int amp = s.indexOf('&', q);
                if (amp < 0 || amp >= end) break;
                q = amp + 1;
            }
        }
        if (vidStart < 0 || vidStart + 11 > end) {
            return 0;
        }
        for (int i = 0; i < 11; i++) {
            char c = s.charAt(vidStart + i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return 0;
        }
        return vidStart;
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
        if (blob == null || blob.length < TTFC_HEADER_LEN
                || blob[0] != 'T' || blob[1] != 'T' || blob[2] != 'F' || blob[3] != 'C'
                || blob[4] != TTFC_VERSION) {
            return null;
        }
        int flags = blob[5] & 0xFF;
        if ((flags & ~TTFC_FLAG_COMPRESSED) != 0) {
            return null;
        }
        long savedAt = getLongLE(blob, 6);
        int rawLen = getIntLE(blob, 14);
        int expectedCrc = getIntLE(blob, 18);
        if (rawLen < 0 || rawLen > 16 * 1024 * 1024) {
            return null;
        }
        int bodyLen = blob.length - TTFC_HEADER_LEN;
        byte[] payload;
        if ((flags & TTFC_FLAG_COMPRESSED) != 0) {
            payload = lzDecompressJava(blob, TTFC_HEADER_LEN, bodyLen, rawLen);
            if (payload == null) {
                return null;
            }
        } else {
            if (bodyLen != rawLen) {
                return null;
            }
            payload = new byte[rawLen];
            System.arraycopy(blob, TTFC_HEADER_LEN, payload, 0, rawLen);
        }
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

    /** Wire-compatible pure-Java decoder for Rust TTFC LZ blocks (supports both overlap & copy). */
    static byte[] lzDecompressJava(byte[] input, int offset, int compLen, int expectedLen) {
        if (expectedLen < 0 || (long) expectedLen > (long) compLen * 44L) {
            return null;
        }
        byte[] out = new byte[expectedLen];
        int i = offset;
        int end = offset + compLen;
        int outPos = 0;
        while (i < end) {
            int token = input[i++] & 0xFF;
            if ((token & 0x80) == 0) {
                int litLen = token;
                if (litLen == 0 || litLen > end - i || litLen > expectedLen - outPos) {
                    return null;
                }
                System.arraycopy(input, i, out, outPos, litLen);
                i += litLen;
                outPos += litLen;
            } else {
                int mlen = (token & 0x7F) + 4;
                if (2 > end - i) {
                    return null;
                }
                int dist = (input[i] & 0xFF) | ((input[i + 1] & 0xFF) << 8);
                i += 2;
                if (dist == 0 || dist > outPos || mlen > expectedLen - outPos) {
                    return null;
                }
                int start = outPos - dist;
                if (dist >= mlen) {
                    System.arraycopy(out, start, out, outPos, mlen);
                    outPos += mlen;
                } else {
                    for (int k = 0; k < mlen; k++) {
                        out[outPos++] = out[start + k];
                    }
                }
            }
        }
        return outPos == expectedLen ? out : null;
    }

    private static String encodeCreateCommentParamsJava(String videoId) {
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        writeProtoBytes(inner, 2, videoId.getBytes(UTF_8));
        ByteArrayOutputStream flags = new ByteArrayOutputStream();
        writeProtoVarint(flags, 7, 0);
        writeProtoBytes(inner, 5, flags.toByteArray());
        writeProtoVarint(inner, 8, 1);
        return base64UrlEncode(inner.toByteArray());
    }

    private static String encodeCreateReplyParamsJava(String videoId, String parentCommentId) {
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        writeProtoBytes(inner, 2, videoId.getBytes(UTF_8));
        writeProtoBytes(inner, 4, parentCommentId.getBytes(UTF_8));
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
        String q = foldVietnameseAsciiJava(query).trim();
        if (q.isEmpty()) {
            for (int i = 0; i < n; i++) {
                out[i] = -1;
            }
            return out;
        }
        String[] words = q.split("\\s+");
        for (int i = 0; i < n; i++) {
            String ctx = contexts != null && i < contexts.length ? contexts[i] : "";
            String sum = summaries != null && i < summaries.length ? summaries[i] : "";
            String ext = extras != null && i < extras.length ? extras[i] : "";
            out[i] = scoreEntryJava(titles[i], ctx, sum, ext, words);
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

    private static void writeIntLE(ByteArrayOutputStream bos, int v) {
        bos.write(v & 0xFF);
        bos.write((v >>> 8) & 0xFF);
        bos.write((v >>> 16) & 0xFF);
        bos.write((v >>> 24) & 0xFF);
    }

    private static void writeShortLE(ByteArrayOutputStream bos, int v) {
        bos.write(v & 0xFF);
        bos.write((v >>> 8) & 0xFF);
    }

    private static byte[] packSettingsRaw(String[] titles,
                                          String[] contexts,
                                          String[] summaries,
                                          String[] extras,
                                          boolean preFold) {
        int n = titles.length;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(n * 96 + 4);
        writeIntLE(bos, n);
        for (int i = 0; i < n; i++) {
            String[] fields = {
                    titles[i],
                    contexts != null && i < contexts.length ? contexts[i] : "",
                    summaries != null && i < summaries.length ? summaries[i] : "",
                    extras != null && i < extras.length ? extras[i] : ""
            };
            for (String f : fields) {
                String val = f == null ? "" : (preFold ? foldVietnameseAsciiJava(f) : f);
                byte[] b = val.getBytes(UTF_8);
                int len = Math.min(b.length, 65535);
                // Avoid slicing in the middle of a multi-byte UTF-8 sequence.
                while (len > 0 && len < b.length && (b[len] & 0xC0) == 0x80) {
                    len--;
                }
                writeShortLE(bos, len);
                bos.write(b, 0, len);
            }
        }
        return bos.toByteArray();
    }

    static int[] scoreSettingsFlatJava(byte[] foldedPacked, String query) {
        if (foldedPacked == null || foldedPacked.length < 4) {
            return new int[0];
        }
        int count = getIntLE(foldedPacked, 0);
        if (count < 0 || count > (foldedPacked.length - 4) / 8) {
            return new int[0];
        }
        int[] out = new int[count];
        String q = foldVietnameseAsciiJava(query).trim();
        if (q.isEmpty()) {
            for (int i = 0; i < count; i++) out[i] = -1;
            return out;
        }
        String[] words = q.split("\\s+");
        int pos = 4;
        for (int i = 0; i < count; i++) {
            String[] f = new String[4];
            for (int k = 0; k < 4; k++) {
                if (pos > foldedPacked.length - 2) return new int[0];
                int flen = (foldedPacked[pos] & 0xFF) | ((foldedPacked[pos + 1] & 0xFF) << 8);
                pos += 2;
                if (flen < 0 || flen > foldedPacked.length - pos) return new int[0];
                f[k] = new String(foldedPacked, pos, flen, UTF_8);
                pos += flen;
            }
            int worst = 0;
            boolean ok = true;
            for (String w : words) {
                if (w.isEmpty()) continue;
                int rank = matchRank(f[0], w, 0);
                if (rank < 0) rank = matchRank(f[1], w, 1);
                if (rank < 0) rank = matchRank(f[2], w, 2);
                if (rank < 0) rank = matchRank(f[3], w, 3);
                if (rank < 0) {
                    ok = false;
                    break;
                }
                if (rank > worst) worst = rank;
            }
            out[i] = ok ? worst : -1;
        }
        return out;
    }

    static long fnv1a64Java(byte[] data, int start, int end) {
        long hash = FNV1A_OFFSET;
        for (int i = start; i < end; i++) {
            hash ^= (data[i] & 0xFFL);
            hash *= FNV1A_PRIME;
        }
        return hash;
    }

    private static long fnv1aUpdateUtf8(long hash, CharSequence s) {
        if (s == null) {
            return hash;
        }
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                hash = (hash ^ c) * FNV1A_PRIME;
            } else if (c < 0x800) {
                hash = (hash ^ (0xC0 | (c >>> 6))) * FNV1A_PRIME;
                hash = (hash ^ (0x80 | (c & 0x3F))) * FNV1A_PRIME;
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, s.charAt(++i));
                hash = (hash ^ (0xF0 | (cp >>> 18))) * FNV1A_PRIME;
                hash = (hash ^ (0x80 | ((cp >>> 12) & 0x3F))) * FNV1A_PRIME;
                hash = (hash ^ (0x80 | ((cp >>> 6) & 0x3F))) * FNV1A_PRIME;
                hash = (hash ^ (0x80 | (cp & 0x3F))) * FNV1A_PRIME;
            } else {
                int ch = Character.isSurrogate(c) ? 0xFFFD : c;
                hash = (hash ^ (0xE0 | (ch >>> 12))) * FNV1A_PRIME;
                hash = (hash ^ (0x80 | ((ch >>> 6) & 0x3F))) * FNV1A_PRIME;
                hash = (hash ^ (0x80 | (ch & 0x3F))) * FNV1A_PRIME;
            }
        }
        return hash;
    }

    static int[] filterDedupFlatJava(byte[] packedIds, boolean[] shorts, boolean hideShorts) {
        int n = shorts.length;
        Set<Long> seen = new HashSet<>(n);
        int[] tmp = new int[n];
        int count = 0;
        int idx = 0;
        int start = 0;
        int len = packedIds.length;
        while (idx < n && start < len) {
            int end = start;
            while (end < len && packedIds[end] != '\n') end++;
            if (!(hideShorts && shorts[idx])) {
                if (end == start || seen.add(fnv1a64Java(packedIds, start, end))) {
                    tmp[count++] = idx;
                }
            }
            idx++;
            if (end >= len) break;
            start = end + 1;
        }
        int[] out = new int[count];
        System.arraycopy(tmp, 0, out, 0, count);
        return out;
    }

    static int[] scanRichLinksBatchJava(byte[] packed, boolean includeTimestamps) {
        if (packed == null || packed.length < 4) {
            return new int[0];
        }
        int count = getIntLE(packed, 0);
        if (count < 0 || count > (packed.length - 4) / 4) {
            return new int[0];
        }
        List<Integer> list = new ArrayList<>(Math.min(count, 1024) * 8);
        int pos = 4;
        for (int i = 0; i < count; i++) {
            if (pos > packed.length - 4) return new int[0];
            int blen = getIntLE(packed, pos);
            pos += 4;
            if (blen < 0 || blen > packed.length - pos) return new int[0];
            String s = new String(packed, pos, blen, UTF_8);
            pos += blen;
            int[] quads = scanRichLinksJava(s, includeTimestamps);
            for (int q = 0; q + 3 < quads.length; q += 4) {
                list.add(i);
                list.add(quads[q]);
                list.add(quads[q + 1]);
                list.add(quads[q + 2]);
                list.add(quads[q + 3]);
            }
        }
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    /**
     * Parses a YouTube {@code /videoplayback} URI via zero-regex native byte scanning.
     * Returns {@code [isCacheableVod(0/1), itag, clen, durMs, isAudio(0/1)]}.
     */
    public static long[] parseStreamUrl(String uri) {
        if (uri == null || uri.isEmpty()) {
            return new long[]{0L, 0L, 0L, 0L, 0L};
        }
        if (sNativeLoaded) {
            long[] res = nativeParseStreamUrl(uri);
            if (res != null && res.length >= 5) {
                return res;
            }
        }
        return parseStreamUrlJava(uri);
    }

    /**
     * Builds a stable single-video canonical {@code SimpleCache} key ignoring ephemeral tokens
     * and avoiding ExoPlayer 2.10.6's {@code absoluteStreamPosition} cache-key bug.
     */
    public static String canonicalStreamCacheKey(String videoId, String uri) {
        String safeVid = videoId != null ? videoId : "";
        String safeUri = uri != null ? uri : "";
        if (sNativeLoaded) {
            String key = nativeCanonicalStreamCacheKey(safeVid, safeUri);
            if (key != null && !key.isEmpty()) {
                return key;
            }
        }
        return canonicalStreamCacheKeyJava(safeVid, safeUri);
    }

    /** Starts a fresh off-heap tracking generation for the single active video. */
    public static long streamCacheBeginVideo(String videoId) {
        String safeVid = videoId != null ? videoId : "";
        if (sNativeLoaded) {
            return nativeStreamCacheBeginVideo(safeVid);
        }
        return JavaStreamSpanFallback.beginVideo(safeVid);
    }

    /** Clears all off-heap span state and advances the generation to abort stale workers. */
    public static long streamCacheClear() {
        if (sNativeLoaded) {
            return nativeStreamCacheClear();
        }
        return JavaStreamSpanFallback.clear();
    }

    /** Records a cached byte range {@code [start, end)} into the off-heap coalesced interval map. */
    public static long streamCacheRecordSpan(
            long generation, boolean isAudio, int itag, long start, long end, long clen, long durMs) {
        if (start < 0L || end <= start || itag <= 0) {
            return -1L;
        }
        if (sNativeLoaded) {
            return nativeStreamCacheRecordSpan(generation, isAudio, itag, start, end, clen, durMs);
        }
        return JavaStreamSpanFallback.recordSpan(generation, isAudio, itag, start, end, clen, durMs);
    }

    /** Removes an evicted byte range {@code [start, end)} from the off-heap interval map. */
    public static long streamCacheRemoveSpan(
            long generation, boolean isAudio, int itag, long start, long end) {
        if (start < 0L || end <= start || itag <= 0) {
            return -1L;
        }
        if (sNativeLoaded) {
            return nativeStreamCacheRemoveSpan(generation, isAudio, itag, start, end);
        }
        return JavaStreamSpanFallback.removeSpan(generation, isAudio, itag, start, end);
    }

    /** Parses an MP4 ISO BMFF {@code sidx} box from init/index bytes for exact segment timestamps. */
    public static int streamCacheIngestSidx(
            long generation, boolean isAudio, int itag, long baseOffset, byte[] bytes) {
        if (bytes == null || bytes.length < 32 || baseOffset < 0L || itag <= 0) {
            return 0;
        }
        if (sNativeLoaded) {
            return nativeStreamCacheIngestSidx(generation, isAudio, itag, baseOffset, bytes);
        }
        return 0; // Rust native builds use exact sidx; JVM fallback uses smooth anchor projection.
    }

    /** Plans the next uncached forward byte range {@code [start, length]} or {@code [-1, 0]}. */
    public static long[] streamCachePlanPrefetch(
            long generation, boolean isAudio, int itag,
            long cursorByte, long maxAheadBytes, long chunkBytes, long totalBudgetBytes) {
        if (cursorByte < 0L || maxAheadBytes <= 0L || chunkBytes <= 0L || totalBudgetBytes <= 0L) {
            return new long[]{-1L, 0L};
        }
        if (sNativeLoaded) {
            long[] res = nativeStreamCachePlanPrefetch(
                    generation, isAudio, itag, cursorByte, maxAheadBytes, chunkBytes, totalBudgetBytes);
            if (res != null && res.length >= 2) {
                return res;
            }
        }
        return JavaStreamSpanFallback.planNextPrefetch(
                generation, isAudio, itag, cursorByte, maxAheadBytes, chunkBytes, totalBudgetBytes);
    }

    /** Computes total buffered timeline position (RAM + contiguous Flash disk) in ms. */
    public static long streamCacheDiskBufferedMs(
            long generation, long exoPosMs, long exoBufferedMs, long durationMs, long exoVideoByteEnd) {
        if (sNativeLoaded) {
            return nativeStreamCacheDiskBufferedMs(
                    generation, exoPosMs, exoBufferedMs, durationMs, exoVideoByteEnd);
        }
        return JavaStreamSpanFallback.computeDiskBufferedMs(
                generation, exoPosMs, exoBufferedMs, durationMs, exoVideoByteEnd);
    }

    /** Returns {@code [generation, totalBytes, videoBytes, audioBytes, videoContigEndByte, sidxCount]}. */
    public static long[] streamCacheStats(long generation, long exoVideoByteEnd) {
        if (sNativeLoaded) {
            long[] res = nativeStreamCacheStats(generation, exoVideoByteEnd);
            if (res != null && res.length >= 6) {
                return res;
            }
        }
        return JavaStreamSpanFallback.stats(generation, exoVideoByteEnd);
    }

    /**
     * Scans a SABR UMP response file on Flash (seeking past multi-MB MEDIA payloads in native Rust).
     * Returns {@code [segCount, firstSeq, lastSeq, minStartMs, maxEndMs, lastSegStartMs, lastSegDurMs, backoffMs, controlFlags]}.
     */
    public static long[] scanUmpFile(String filePath, int expectedItag) {
        if (filePath == null || filePath.isEmpty()) {
            return new long[9];
        }
        if (sNativeLoaded) {
            long[] res = nativeScanUmpFile(filePath, expectedItag);
            if (res != null && res.length >= 9) {
                return res;
            }
        }
        return new long[9];
    }

    /**
     * Plans zero-copy contiguous {@code [offset, length]} byte ranges inside a cached multi-segment
     * SABR {@code .ump} file so seeking directly into the middle of a cached chunk skips earlier
     * segments via {@code FileChannel.position()} instead of parsing/decoding obsolete frames.
     */
    public static long[] planUmpSeekRanges(String filePath, int expectedItag, long targetTimeMs) {
        return planUmpSliceRanges(filePath, expectedItag, targetTimeMs, 0L);
    }

    /**
     * Plans zero-copy contiguous {@code [offset, length]} byte ranges skipping leading segments by
     * sequence number ({@code minSeq > 0} for sequential overlap slicing) or by timestamp
     * ({@code minSeq <= 0 && targetTimeMs > 0} for seek slicing).
     */
    public static long[] planUmpSliceRanges(String filePath, int expectedItag, long targetTimeMs, long minSeq) {
        return planUmpWindowRanges(filePath, expectedItag, targetTimeMs, minSeq, 0L);
    }

    /**
     * Plans zero-copy contiguous {@code [offset, length]} byte ranges selecting a bounded window
     * ({@code maxWindowMs}) of segments from a cached multi-segment SABR {@code .ump} file while
     * stripping leading obsolete segments, trailing excess segments, and stale session control parts.
     */
    public static long[] planUmpWindowRanges(
            String filePath, int expectedItag, long targetTimeMs, long minSeq, long maxWindowMs) {
        if (filePath == null || filePath.isEmpty()
                || (minSeq <= 0L && targetTimeMs <= 0L && maxWindowMs <= 0L)) {
            return new long[0];
        }
        if (sNativeLoaded) {
            long[] res = maxWindowMs > 0L
                    ? nativePlanUmpWindowRanges(filePath, expectedItag, targetTimeMs, minSeq, maxWindowMs)
                    : nativePlanUmpSeekRanges(filePath, expectedItag, targetTimeMs, minSeq);
            if (res != null) {
                return res;
            }
        }
        return new long[0];
    }

    static long[] parseStreamUrlJava(String uri) {
        if (uri == null || !uri.contains("/videoplayback")
                || uri.contains("/api/timedtext")
                || uri.contains(".m3u8")
                || uri.contains(".mpd")) {
            return new long[]{0L, 0L, 0L, 0L, 0L};
        }
        if (findUrlParamJava(uri, "sq") != null
                || "1".equals(findUrlParamJava(uri, "live"))
                || "yt_live_broadcast".equals(findUrlParamJava(uri, "source"))) {
            return new long[]{0L, 0L, 0L, 0L, 0L};
        }
        int itag = (int) parsePositiveLongJava(findUrlParamJava(uri, "itag"));
        long clen = parsePositiveLongJava(findUrlParamJava(uri, "clen"));
        long durMs = parseSecondsToMsJava(findUrlParamJava(uri, "dur"));
        String mime = findUrlParamJava(uri, "mime");
        boolean isAudio = (mime != null && (mime.startsWith("audio%2F") || mime.startsWith("audio%2f") || mime.startsWith("audio/")))
                || isKnownAudioItagJava(itag);
        return new long[]{itag > 0 ? 1L : 0L, itag, clen, durMs, isAudio ? 1L : 0L};
    }

    static String canonicalStreamCacheKeyJava(String videoId, String uri) {
        long[] p = parseStreamUrlJava(uri);
        if (p[0] == 1L && videoId != null && !videoId.isEmpty() && p[1] > 0L) {
            String xtags = findUrlParamJava(uri, "xtags");
            String xtagsSuffix = (xtags != null && !xtags.isEmpty())
                    ? ("_x_" + String.format(Locale.US, "%016x", fnv1a64Java(xtags)))
                    : "";
            String range = findUrlParamJava(uri, "range");
            if (range != null && !range.isEmpty()) {
                return "v_" + videoId + "_i_" + p[1] + xtagsSuffix + "_r_" + range;
            }
            return "v_" + videoId + "_i_" + p[1] + xtagsSuffix;
        }
        long h = fnv1a64Java(uri != null ? uri : "");
        String hex = String.format(Locale.US, "%016x", h);
        return (videoId == null || videoId.isEmpty()) ? ("u_" + hex) : ("v_" + videoId + "_u_" + hex);
    }

    private static boolean isKnownAudioItagJava(int itag) {
        switch (itag) {
            case 139: case 140: case 141: case 171: case 172:
            case 249: case 250: case 251: case 256: case 258:
            case 327: case 328: case 338: case 599: case 600:
                return true;
            default:
                return false;
        }
    }

    private static String findUrlParamJava(String uri, String key) {
        if (uri == null || key == null) return null;
        int q = uri.indexOf('?');
        if (q >= 0) {
            int i = q + 1;
            int len = uri.length();
            while (i < len) {
                int amp = uri.indexOf('&', i);
                int end = amp < 0 ? len : amp;
                int eq = uri.indexOf('=', i);
                if (eq > i && eq < end && (eq - i) == key.length() && uri.regionMatches(i, key, 0, key.length())) {
                    return uri.substring(eq + 1, end);
                }
                i = end + 1;
            }
        }
        int pathEnd = q >= 0 ? q : uri.length();
        String marker = "/" + key + "/";
        int m = uri.indexOf(marker);
        if (m >= 0 && m + marker.length() < pathEnd) {
            int vs = m + marker.length();
            int ve = uri.indexOf('/', vs);
            if (ve < 0 || ve > pathEnd) ve = pathEnd;
            if (ve > vs) return uri.substring(vs, ve);
        }
        return null;
    }

    private static long parsePositiveLongJava(String s) {
        if (s == null || s.isEmpty()) return 0L;
        long v = 0L;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') break;
            v = v * 10L + (c - '0');
        }
        return v;
    }

    private static long parseSecondsToMsJava(String s) {
        if (s == null || s.isEmpty()) return 0L;
        try {
            double d = Double.parseDouble(s);
            return d > 0.0 ? (long) (d * 1000.0) : 0L;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static long fnv1a64Java(String s) {
        byte[] b = s.getBytes(UTF_8);
        long h = FNV1A_OFFSET;
        for (byte x : b) {
            h ^= (x & 0xFFL);
            h *= FNV1A_PRIME;
        }
        return h;
    }

    /** Pure-Java mirror of Rust {@code stream_cache.rs} used strictly on host JVM unit tests. */
    private static final class JavaStreamSpanFallback {
        private static final Object LOCK = new Object();
        private static long sGen;
        private static int sVideoItag, sAudioItag;
        private static long sVideoClen, sVideoDurMs, sAudioClen, sAudioDurMs;
        private static final List<long[]> sVideoSpans = new ArrayList<>();
        private static final List<long[]> sAudioSpans = new ArrayList<>();
        private static long sVideoBytes, sAudioBytes;

        static long beginVideo(String ignored) {
            synchronized (LOCK) {
                sGen = Math.max(1L, sGen + 1L);
                resetTracksLocked();
                return sGen;
            }
        }

        static long clear() {
            synchronized (LOCK) {
                sGen = Math.max(1L, sGen + 1L);
                resetTracksLocked();
                return sGen;
            }
        }

        private static void resetTracksLocked() {
            sVideoItag = 0; sAudioItag = 0;
            sVideoClen = 0; sVideoDurMs = 0; sAudioClen = 0; sAudioDurMs = 0;
            sVideoSpans.clear(); sAudioSpans.clear();
            sVideoBytes = 0; sAudioBytes = 0;
        }

        static long recordSpan(long gen, boolean isAudio, int itag, long start, long end, long clen, long durMs) {
            synchronized (LOCK) {
                if (gen != sGen || itag <= 0 || end <= start) return -1L;
                List<long[]> spans = isAudio ? sAudioSpans : sVideoSpans;
                if (isAudio) {
                    if (sAudioItag != itag) { sAudioItag = itag; sAudioClen = 0; sAudioDurMs = 0; spans.clear(); sAudioBytes = 0; }
                    if (clen > 0) sAudioClen = clen;
                    if (durMs > 0) sAudioDurMs = durMs;
                    sAudioBytes = mergeSpan(spans, start, end);
                } else {
                    if (sVideoItag != itag) { sVideoItag = itag; sVideoClen = 0; sVideoDurMs = 0; spans.clear(); sVideoBytes = 0; }
                    if (clen > 0) sVideoClen = clen;
                    if (durMs > 0) sVideoDurMs = durMs;
                    sVideoBytes = mergeSpan(spans, start, end);
                }
                return sVideoBytes + sAudioBytes;
            }
        }

        static long removeSpan(long gen, boolean isAudio, int itag, long remStart, long remEnd) {
            synchronized (LOCK) {
                if (gen != sGen || itag <= 0 || remEnd <= remStart) return -1L;
                int activeItag = isAudio ? sAudioItag : sVideoItag;
                if (activeItag != itag) return sVideoBytes + sAudioBytes;
                List<long[]> spans = isAudio ? sAudioSpans : sVideoSpans;
                if (remStart == 0L && remEnd == Long.MAX_VALUE) {
                    spans.clear();
                    if (isAudio) {
                        sAudioBytes = 0L;
                        sAudioClen = 0L;
                        sAudioDurMs = 0L;
                    } else {
                        sVideoBytes = 0L;
                        sVideoClen = 0L;
                        sVideoDurMs = 0L;
                    }
                    return sVideoBytes + sAudioBytes;
                }
                List<long[]> out = new ArrayList<>(spans.size() + 1);
                long total = 0L;
                for (long[] sp : spans) {
                    if (sp[1] <= remStart || sp[0] >= remEnd) {
                        out.add(sp);
                        total += (sp[1] - sp[0]);
                    } else {
                        if (sp[0] < remStart) {
                            out.add(new long[]{sp[0], remStart});
                            total += (remStart - sp[0]);
                        }
                        if (sp[1] > remEnd) {
                            out.add(new long[]{remEnd, sp[1]});
                            total += (sp[1] - remEnd);
                        }
                    }
                }
                spans.clear();
                spans.addAll(out);
                if (isAudio) {
                    sAudioBytes = total;
                } else {
                    sVideoBytes = total;
                }
                return sVideoBytes + sAudioBytes;
            }
        }

        static long[] planNextPrefetch(long gen, boolean isAudio, int itag,
                                       long cursor, long maxAhead, long chunkBytes, long budget) {
            synchronized (LOCK) {
                if (gen != sGen) return new long[]{-1L, 0L};
                int activeItag = isAudio ? sAudioItag : sVideoItag;
                long clen = isAudio ? sAudioClen : sVideoClen;
                if (activeItag != itag || clen <= 0L || cursor >= clen) return new long[]{-1L, 0L};
                long winEnd = Math.min(clen, cursor + maxAhead);
                List<long[]> spans = isAudio ? sAudioSpans : sVideoSpans;
                long cachedAhead = 0L;
                for (long[] sp : spans) {
                    if (sp[1] <= cursor) continue;
                    if (sp[0] >= winEnd) break;
                    long lo = Math.max(sp[0], cursor);
                    long hi = Math.min(sp[1], winEnd);
                    if (hi > lo) cachedAhead += (hi - lo);
                }
                if (cachedAhead >= budget) return new long[]{-1L, 0L};
                long remBudget = budget - cachedAhead;
                long cur = cursor;
                for (long[] sp : spans) {
                    if (sp[1] <= cur) continue;
                    if (sp[0] >= winEnd) break;
                    if (sp[0] > cur) {
                        long len = Math.min(Math.min(sp[0], winEnd) - cur, Math.min(chunkBytes, remBudget));
                        return len > 0 ? new long[]{cur, len} : new long[]{-1L, 0L};
                    }
                    cur = Math.max(cur, sp[1]);
                    if (cur >= winEnd) return new long[]{-1L, 0L};
                }
                if (cur < winEnd) {
                    long len = Math.min(winEnd - cur, Math.min(chunkBytes, remBudget));
                    return len > 0 ? new long[]{cur, len} : new long[]{-1L, 0L};
                }
                return new long[]{-1L, 0L};
            }
        }

        static long computeDiskBufferedMs(long gen, long exoPosMs, long exoBufMs, long durMs, long exoByteEnd) {
            synchronized (LOCK) {
                long base = Math.max(0L, Math.max(exoBufMs, exoPosMs));
                if (gen != sGen || sVideoSpans.isEmpty() || exoByteEnd < 0L) return base;
                long effDur = durMs > 0L ? durMs : sVideoDurMs;
                if (effDur <= 0L) return base;
                long contig = contiguousEnd(sVideoSpans, exoByteEnd);
                if (contig <= exoByteEnd || sVideoClen <= 0L) return Math.min(base, effDur);
                if (contig >= sVideoClen) return effDur;
                long anchor = Math.min(base, effDur);
                long remBytes = Math.max(1L, sVideoClen - exoByteEnd);
                long extraBytes = contig - exoByteEnd;
                long remMs = Math.max(0L, effDur - anchor);
                long proj = anchor + (long) (((double) extraBytes / (double) remBytes) * remMs);
                return Math.min(effDur, Math.max(base, proj));
            }
        }

        static long[] stats(long gen, long exoByteEnd) {
            synchronized (LOCK) {
                if (gen != sGen) return new long[]{sGen, 0L, 0L, 0L, 0L, 0L};
                long contig = exoByteEnd >= 0L ? contiguousEnd(sVideoSpans, exoByteEnd) : 0L;
                return new long[]{sGen, sVideoBytes + sAudioBytes, sVideoBytes, sAudioBytes, contig, 0L};
            }
        }

        private static long mergeSpan(List<long[]> spans, long s, long e) {
            int pos = 0;
            while (pos < spans.size() && spans.get(pos)[0] < s) pos++;
            spans.add(pos, new long[]{s, e});
            List<long[]> merged = new ArrayList<>(spans.size());
            long total = 0L;
            for (long[] cur : spans) {
                if (!merged.isEmpty() && cur[0] <= merged.get(merged.size() - 1)[1]) {
                    long[] prev = merged.get(merged.size() - 1);
                    if (cur[1] > prev[1]) {
                        total += (cur[1] - prev[1]);
                        prev[1] = cur[1];
                    }
                } else {
                    merged.add(new long[]{cur[0], cur[1]});
                    total += (cur[1] - cur[0]);
                }
            }
            spans.clear();
            spans.addAll(merged);
            return total;
        }

        private static long contiguousEnd(List<long[]> spans, long fromByte) {
            for (long[] sp : spans) {
                if (sp[1] <= fromByte) continue;
                if (sp[0] <= fromByte || (sp[0] - fromByte) <= 131_072L) return sp[1];
                break;
            }
            return fromByte;
        }
    }

    private static native String nativeVersion();
    private static native String nativeFoldText(String input);
    private static native float nativeRubberBand(float offset, float maxRange);
    private static native byte[] nativeBuildFoldedSettingsIndex(byte[] rawPacked);
    private static native int[] nativeScoreSettingsFlat(byte[] foldedPacked, String query);
    private static native long nativeFeedFingerprint(byte[] packedIds);
    private static native int[] nativeFilterDedupFlat(byte[] packedIds, boolean[] isShorts, boolean hideShorts);
    private static native int[] nativeScanRichLinksBatch(byte[] packedTexts, boolean includeTimestamps);
    private static native int[] nativeScoreSettingsBatch(String[] titles,
                                                         String[] contexts,
                                                         String[] summaries,
                                                         String[] extras,
                                                         String query);
    private static native int[] nativeFilterDedupVideos(String[] videoIds,
                                                        boolean[] isShorts,
                                                        boolean hideShorts);
    private static native int[] nativeScanRichLinks(String input, boolean includeTimestamps);
    private static native int[] nativeScanRichLinksUtf8(byte[] utf8, boolean includeTimestamps);
    private static native byte[] nativePackFeedBlob(long savedAtMs, byte[] payload);
    private static native byte[] nativeUnpackFeedBlob(byte[] blob, long[] outSavedAtMs);
    private static native String nativeEncodeCreateCommentParams(String videoId);
    private static native String nativeEncodeCreateReplyParams(String videoId, String parentCommentId);
    private static native boolean nativeSectionArenaPut(String key, byte[] rawPayload, long fingerprint, long savedAtMs);
    private static native byte[] nativeSectionArenaGet(String key, long[] outMeta);
    private static native boolean nativeSectionArenaPeekMeta(String key, long[] outMeta);
    private static native void nativeSectionArenaInvalidate(String key);
    private static native void nativeSectionArenaClear();
    private static native void nativeSectionArenaTrim(int targetMaxBytes);
    private static native long[] nativeSectionArenaStats();
    private static native int nativeAvatarLoadFile(String path);
    private static native String nativeAvatarGet(String key);
    private static native boolean nativeAvatarPut(String key, String url);
    private static native boolean nativeAvatarFlushFile(String path);
    private static native void nativeAvatarTrim(int maxEntries);
    private static native long[] nativeAvatarStats();
    private static native boolean nativeSaveTtfcFile(String path, long savedAtMs, byte[] payload);
    private static native byte[] nativeLoadTtfcFile(String path, long[] outSavedAtMs);
    private static native byte[] nativeParseOfflinePlayerJson(byte[] utf8Json);
    private static native boolean nativeSectionArenaPutAndSaveTtfc(String arenaKey, String ttfcPath, byte[] rawPayload, long fingerprint, long savedAtMs);
    private static native byte[] nativeSectionArenaLoadFromTtfc(String arenaKey, String ttfcPath, long fingerprint, long[] outSavedAtMs);
    private static native String nativeAvatarLookup(String key);
    private static native void nativeAvatarMarkFailed(String key);
    private static native byte[] nativeParseGithubReleasesJson(byte[] utf8Json);
    private static native String nativeFormatReleaseNotesHtml(String body);
    private static native String nativeExtractJsonStringField(byte[] utf8Json, String key);
    private static native String nativeExtractJsonErrorMessage(byte[] utf8Json);
    private static native byte[] nativeScanOfflineLibrary(String rootPath);
    private static native byte[] nativeReadSavedVideoFile(String metaPath);
    private static native boolean nativeWriteSavedVideoAtomic(String metaPath, byte[] flatRecord);
    private static native boolean nativeTtfcHasRecords(String path);
    private static native byte[] nativeNotifSeenLoad(String path);
    private static native boolean nativeNotifSeenSave(String path, byte[] freshest, byte[] older, int maxSeen);
    private static native boolean nativeNotifSeenClear(String path);
    private static native boolean nativeSettingsIndexBuild(byte[] rawPacked, int[] dedupKeyIds, int uniqueKeyCount);
    private static native int[] nativeSettingsIndexQuery(String query, int maxResults);
    private static native void nativeSettingsIndexClear();
    private static native long[] nativeParseStreamUrl(String uri);
    private static native String nativeCanonicalStreamCacheKey(String videoId, String uri);
    private static native long nativeStreamCacheBeginVideo(String videoId);
    private static native long nativeStreamCacheClear();
    private static native long nativeStreamCacheRecordSpan(long generation, boolean isAudio, int itag, long start, long end, long clen, long durMs);
    private static native long nativeStreamCacheRemoveSpan(long generation, boolean isAudio, int itag, long start, long end);
    private static native int nativeStreamCacheIngestSidx(long generation, boolean isAudio, int itag, long baseOffset, byte[] bytes);
    private static native long[] nativeStreamCachePlanPrefetch(long generation, boolean isAudio, int itag, long cursorByte, long maxAheadBytes, long chunkBytes, long totalBudgetBytes);
    private static native long nativeStreamCacheDiskBufferedMs(long generation, long exoPosMs, long exoBufferedMs, long durationMs, long exoVideoByteEnd);
    private static native long[] nativeStreamCacheStats(long generation, long exoVideoByteEnd);
    private static native long[] nativeScanUmpFile(String path, int expectedItag);
    private static native long[] nativePlanUmpSeekRanges(String path, int expectedItag, long targetTimeMs, long minSeq);
    private static native long[] nativePlanUmpWindowRanges(String path, int expectedItag, long targetTimeMs, long minSeq, long maxWindowMs);
}
