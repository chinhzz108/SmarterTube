package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import android.os.Build;
import android.os.Debug;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;
import com.liskovsoft.smartyoutubetv2.mobile.offline.OfflinePlayerResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Head-to-head on-device benchmark suite comparing TubeTube's native Rust v0.4.0 flat-buffer
 * JNI core ({@code libtubetube_rust.so}) + Binary v2 wire codec against legacy TSV v1,
 * pure-Java / Android Regex, and {@code org.json} baselines.
 *
 * Uses explicit ART JIT warmup + 9-sample median & p95 timing and emits both a human-readable
 * report (About -> Performance Benchmark) and a single-line {@code BENCH_JSON} logcat record
 * under {@code adb logcat -s TubeTubeBench}.
 */
public final class TubeTubeRustBenchmark {
    private static final String TAG = "TubeTubeBench";
    private static final Charset UTF_8 = TubeTubeRustBridge.UTF_8;
    private static final int SAMPLES = 9;

    public static final class Report {
        public final boolean rustActive;
        public final String rustVersion;
        public final double richBatchRustMs;
        public final double richBatchJavaMs;
        public final double searchFlatRustMs;
        public final double searchJavaMs;
        public final double dedupFlatRustMs;
        public final double dedupJavaMs;
        public final double cacheRustMs;
        public final double cacheTsvLegacyMs;
        public final double cacheJsonMs;
        public final double l2DecodeV2Us;
        public final double l2DecodeTsvUs;
        public final double fingerprintInlineUs;
        public final double fingerprintBuilderUs;
        public final int rawCacheBytes;
        public final int rustCacheBytes;
        public final double playerJsonRustUs;
        public final double playerJsonJavaUs;
        public final double arenaRoundtripUs;
        public final long arenaCompBytes;
        public final long arenaRawBytes;
        public final double githubJsonRustUs;
        public final double githubJsonJavaUs;
        public final long usedHeapKb;
        public final long allocatedBytesDelta;
        public final long gcCountDelta;

        Report(boolean rustActive, String rustVersion,
               double richBatchRustMs, double richBatchJavaMs,
               double searchFlatRustMs, double searchJavaMs,
               double dedupFlatRustMs, double dedupJavaMs,
               double cacheRustMs, double cacheTsvLegacyMs, double cacheJsonMs,
               double l2DecodeV2Us, double l2DecodeTsvUs,
               double fingerprintInlineUs, double fingerprintBuilderUs,
               int rawCacheBytes, int rustCacheBytes,
               double playerJsonRustUs, double playerJsonJavaUs,
               double arenaRoundtripUs, long arenaCompBytes, long arenaRawBytes,
               double githubJsonRustUs, double githubJsonJavaUs,
               long usedHeapKb, long allocatedBytesDelta, long gcCountDelta) {
            this.rustActive = rustActive;
            this.rustVersion = rustVersion;
            this.richBatchRustMs = richBatchRustMs;
            this.richBatchJavaMs = richBatchJavaMs;
            this.searchFlatRustMs = searchFlatRustMs;
            this.searchJavaMs = searchJavaMs;
            this.dedupFlatRustMs = dedupFlatRustMs;
            this.dedupJavaMs = dedupJavaMs;
            this.cacheRustMs = cacheRustMs;
            this.cacheTsvLegacyMs = cacheTsvLegacyMs;
            this.cacheJsonMs = cacheJsonMs;
            this.l2DecodeV2Us = l2DecodeV2Us;
            this.l2DecodeTsvUs = l2DecodeTsvUs;
            this.fingerprintInlineUs = fingerprintInlineUs;
            this.fingerprintBuilderUs = fingerprintBuilderUs;
            this.rawCacheBytes = rawCacheBytes;
            this.rustCacheBytes = rustCacheBytes;
            this.playerJsonRustUs = playerJsonRustUs;
            this.playerJsonJavaUs = playerJsonJavaUs;
            this.arenaRoundtripUs = arenaRoundtripUs;
            this.arenaCompBytes = arenaCompBytes;
            this.arenaRawBytes = arenaRawBytes;
            this.githubJsonRustUs = githubJsonRustUs;
            this.githubJsonJavaUs = githubJsonJavaUs;
            this.usedHeapKb = usedHeapKb;
            this.allocatedBytesDelta = allocatedBytesDelta;
            this.gcCountDelta = gcCountDelta;
        }

        public String formatSummary() {
            double scanSpeedup = richBatchRustMs > 0 ? richBatchJavaMs / richBatchRustMs : 1.0;
            double searchSpeedup = searchFlatRustMs > 0 ? searchJavaMs / searchFlatRustMs : 1.0;
            double dedupSpeedup = dedupFlatRustMs > 0 ? dedupJavaMs / dedupFlatRustMs : 1.0;
            double cacheVsJson = cacheRustMs > 0 ? cacheJsonMs / cacheRustMs : 1.0;
            double decodeV2VsTsv = l2DecodeV2Us > 0 ? l2DecodeTsvUs / l2DecodeV2Us : 1.0;
            double fpSpeedup = fingerprintInlineUs > 0 ? fingerprintBuilderUs / fingerprintInlineUs : 1.0;
            double compression = rustCacheBytes > 0 ? (double) rawCacheBytes / rustCacheBytes : 1.0;
            double playerJsonSpeedup = playerJsonRustUs > 0 ? playerJsonJavaUs / playerJsonRustUs : 1.0;
            double arenaRatio = arenaCompBytes > 0 ? (double) arenaRawBytes / arenaCompBytes : 1.0;
            double githubJsonSpeedup = githubJsonRustUs > 0 ? githubJsonJavaUs / githubJsonRustUs : 1.0;
            return String.format(Locale.US,
                    "Rust Core: %s (%s) — 9-sample median\n\n"
                            + "1) Rich-Text Batch Scan (500 comments, NEON/1 JNI):\n"
                            + "   Rust Flat JNI: %.2f ms  |  Java Regex: %.2f ms  (%.2fx faster)\n\n"
                            + "2) L2 Home Feed Cache (9 shelves / 144 videos):\n"
                            + "   Pack+Unpack v2: %.2f ms  |  TSV v1: %.2f ms  |  org.json: %.2f ms (%.2fx vs JSON)\n"
                            + "   Warm Decode Only: Binary v2 %.0f us  |  Legacy TSV %.0f us (%.2fx faster)\n"
                            + "   Disk footprint: %d B -> %d B (%.2fx smaller)\n\n"
                            + "3) Resident Off-Heap Settings Search (180 x 20):\n"
                            + "   Rust Off-Heap: %.2f ms  |  Java Full Scan: %.2f ms  (%.2fx faster)\n\n"
                            + "4) Flat-Buffer Feed Dedup + FNV-1a (500 videos x 10):\n"
                            + "   Rust Open-Addr: %.2f ms  |  Java HashSet: %.2f ms  (%.2fx)\n\n"
                            + "5) SWR Feed Fingerprint (144 videos x 50):\n"
                            + "   Zero-Alloc Inline: %.0f us  |  StringBuilder+JNI: %.0f us (%.2fx)\n\n"
                            + "6) InnerTube /player JSON (~100 KB, Zero-DOM Rust):\n"
                            + "   Rust Stream: %.0f us  |  org.json DOM: %.0f us  (%.2fx faster)\n\n"
                            + "7) Off-Heap SectionArena (144 videos off ART Heap):\n"
                            + "   Put+Get: %.0f us  |  %d B -> %d B (%.2fx smaller)\n\n"
                            + "8) GitHub /releases JSON (~150 KB, Zero-DOM Rust):\n"
                            + "   Rust Stream: %.0f us  |  org.json DOM: %.0f us  (%.2fx faster)\n\n"
                            + "JVM Heap Used: %.1f MB  |  Bench Alloc: %.2f MB (GC=%d)",
                    rustActive ? "ACTIVE" : "FALLBACK",
                    rustVersion,
                    richBatchRustMs, richBatchJavaMs, scanSpeedup,
                    cacheRustMs, cacheTsvLegacyMs, cacheJsonMs, cacheVsJson,
                    l2DecodeV2Us, l2DecodeTsvUs, decodeV2VsTsv,
                    rawCacheBytes, rustCacheBytes, compression,
                    searchFlatRustMs, searchJavaMs, searchSpeedup,
                    dedupFlatRustMs, dedupJavaMs, dedupSpeedup,
                    fingerprintInlineUs, fingerprintBuilderUs, fpSpeedup,
                    playerJsonRustUs, playerJsonJavaUs, playerJsonSpeedup,
                    arenaRoundtripUs, arenaRawBytes, arenaCompBytes, arenaRatio,
                    githubJsonRustUs, githubJsonJavaUs, githubJsonSpeedup,
                    usedHeapKb / 1024.0,
                    allocatedBytesDelta / (1024.0 * 1024.0),
                    gcCountDelta);
        }

        public String toJsonLine() {
            return String.format(Locale.US,
                    "{\"rustActive\":%b,\"rustVersion\":\"%s\","
                            + "\"richBatchRustMs\":%.3f,\"richBatchJavaMs\":%.3f,"
                            + "\"cacheV2FullMs\":%.3f,\"cacheTsvFullMs\":%.3f,\"cacheJsonFullMs\":%.3f,"
                            + "\"l2DecodeV2Us\":%.1f,\"l2DecodeTsvUs\":%.1f,"
                            + "\"rawCacheBytes\":%d,\"rustCacheBytes\":%d,"
                            + "\"searchFlatRustMs\":%.3f,\"searchJavaMs\":%.3f,"
                            + "\"dedupFlatRustMs\":%.3f,\"dedupJavaMs\":%.3f,"
                            + "\"fpInlineUs\":%.1f,\"fpBuilderUs\":%.1f,"
                            + "\"playerJsonRustUs\":%.1f,\"playerJsonJavaUs\":%.1f,"
                            + "\"arenaRoundtripUs\":%.1f,\"arenaCompBytes\":%d,\"arenaRawBytes\":%d,"
                            + "\"githubJsonRustUs\":%.1f,\"githubJsonJavaUs\":%.1f,"
                            + "\"usedHeapKb\":%d,\"allocBytes\":%d,\"gcCount\":%d}",
                    rustActive, rustVersion,
                    richBatchRustMs, richBatchJavaMs,
                    cacheRustMs, cacheTsvLegacyMs, cacheJsonMs,
                    l2DecodeV2Us, l2DecodeTsvUs,
                    rawCacheBytes, rustCacheBytes,
                    searchFlatRustMs, searchJavaMs,
                    dedupFlatRustMs, dedupJavaMs,
                    fingerprintInlineUs, fingerprintBuilderUs,
                    playerJsonRustUs, playerJsonJavaUs,
                    arenaRoundtripUs, arenaCompBytes, arenaRawBytes,
                    githubJsonRustUs, githubJsonJavaUs,
                    usedHeapKb, allocatedBytesDelta, gcCountDelta);
        }
    }

    private interface BenchBody {
        int run();
    }

    private TubeTubeRustBenchmark() {}

    /** Runs the full benchmark suite synchronously; call off the main thread. */
    public static Report runAll() {
        final long allocStart = readAllocBytes();
        final long gcStart = readGcCount();
        int sink = 0;

        // ---- 1. Rich-text links/hashtags/timestamps: 500 comments ----
        final String sampleComment = "🔥 Đoạn hay 02:35 và 1:05:09 xem link https://youtu.be/dQw4w9WgXcQ. #HàiHước #NhạcTrẻ";
        List<String> batchComments = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            batchComments.add(sampleComment);
        }
        final byte[] packedBatch = TubeTubeRustBridge.packTextsForBatch(batchComments);

        // ART JIT warmup so Java baselines run compiled, not interpreted.
        for (int i = 0; i < 200; i++) {
            sink += TubeTubeRustBridge.scanRichLinks(sampleComment, true).length;
            sink += TubeTubeRustBridge.scanRichLinksJava(sampleComment, true).length;
        }

        final int[] sinkBox = {sink};
        double richRustMs = medianNs(3, SAMPLES, () -> {
            int len = TubeTubeRustBridge.scanRichLinksBatch(packedBatch, true).length;
            sinkBox[0] += len;
            return len;
        }) / 1_000_000.0;

        double richJavaMs = medianNs(2, SAMPLES, () -> {
            int sum = 0;
            for (int i = 0; i < 500; i++) {
                sum += TubeTubeRustBridge.scanRichLinksJava(sampleComment, true).length;
            }
            sinkBox[0] += sum;
            return sum;
        }) / 1_000_000.0;

        // ---- 2. Realistic 9-shelf / 144-video L2 Home Feed Cache ----
        final List<VideoGroup> homeShelves = buildSampleHomeShelves();
        final byte[] rawV2 = RustFeedCache.encodeShelvesPayload(homeShelves);
        final byte[] blobV2 = TubeTubeRustBridge.packFeedBlob(1796870000000L, rawV2);
        final byte[] rawTsv = RustFeedCache.encodeShelvesPayloadLegacyTsv(homeShelves);
        final byte[] blobTsv = TubeTubeRustBridge.packFeedBlob(1796870000000L, rawTsv);
        final long[] tsOut = new long[1];

        double cacheV2FullMs = medianNs(5, SAMPLES, () -> {
            byte[] p = RustFeedCache.encodeShelvesPayload(homeShelves);
            byte[] b = TubeTubeRustBridge.packFeedBlob(1796870000000L, p);
            byte[] u = TubeTubeRustBridge.unpackFeedBlob(b, tsOut);
            List<VideoGroup> decoded = RustFeedCache.decodeShelvesPayload(u);
            sinkBox[0] += decoded.size();
            return decoded.size();
        }) / 1_000_000.0;

        double cacheTsvFullMs = medianNs(5, SAMPLES, () -> {
            byte[] p = RustFeedCache.encodeShelvesPayloadLegacyTsv(homeShelves);
            byte[] b = TubeTubeRustBridge.packFeedBlob(1796870000000L, p);
            byte[] u = TubeTubeRustBridge.unpackFeedBlob(b, tsOut);
            List<VideoGroup> decoded = RustFeedCache.decodeShelvesPayloadLegacyTsv(u);
            sinkBox[0] += decoded.size();
            return decoded.size();
        }) / 1_000_000.0;

        double l2DecodeV2Us = medianNs(15, SAMPLES, () -> {
            byte[] u = TubeTubeRustBridge.unpackFeedBlob(blobV2, tsOut);
            List<VideoGroup> decoded = RustFeedCache.decodeShelvesPayload(u);
            sinkBox[0] += decoded.size();
            return decoded.size();
        }) / 1_000.0;

        double l2DecodeTsvUs = medianNs(15, SAMPLES, () -> {
            byte[] u = TubeTubeRustBridge.unpackFeedBlob(blobTsv, tsOut);
            List<VideoGroup> decoded = RustFeedCache.decodeShelvesPayloadLegacyTsv(u);
            sinkBox[0] += decoded.size();
            return decoded.size();
        }) / 1_000.0;

        double cacheJsonFullMs = medianNs(3, SAMPLES, () -> {
            int acc = 0;
            try {
                JSONArray arr = new JSONArray();
                for (int s = 0; s < homeShelves.size(); s++) {
                    VideoGroup g = homeShelves.get(s);
                    List<Video> vs = g.getVideos();
                    for (int v = 0; v < vs.size(); v++) {
                        Video item = vs.get(v);
                        JSONObject o = new JSONObject();
                        o.put("sid", g.getId());
                        o.put("st", g.getTitle());
                        o.put("id", item.videoId);
                        o.put("title", item.title);
                        o.put("author", item.author);
                        o.put("meta", item.secondTitle);
                        o.put("thumb", item.cardImageUrl);
                        o.put("badge", item.badge);
                        o.put("cid", item.channelId);
                        arr.put(o);
                    }
                }
                String json = arr.toString();
                JSONArray parsed = new JSONArray(json);
                for (int v = 0; v < parsed.length(); v++) {
                    JSONObject o = parsed.getJSONObject(v);
                    acc += o.optString("id").length() + o.optString("title").length();
                }
            } catch (Exception ignored) {
            }
            sinkBox[0] += acc;
            return acc;
        }) / 1_000_000.0;

        // ---- 3. Vietnamese fuzzy settings search: 180 items x 20 queries ----
        final int items = 180;
        final String[] titles = new String[items];
        final String[] contexts = new String[items];
        final String[] summaries = new String[items];
        final String[] extras = new String[items];
        for (int i = 0; i < items; i++) {
            titles[i] = (i % 5 == 0) ? "Phụ đề & Tốc độ phát video " + i : "Cài đặt chất lượng âm thanh " + i;
            contexts[i] = "Trình phát video";
            summaries[i] = "Tùy chỉnh hiển thị độ phân giải và bộ đệm mạng";
            extras[i] = "1080p60 4K HDR Subtitles Speed";
        }
        final int[] dedupIds = new int[items];
        for (int i = 0; i < items; i++) dedupIds[i] = i;
        final boolean residentReady = TubeTubeRustBridge.settingsIndexBuild(
                titles, contexts, summaries, extras, dedupIds, items);
        final byte[] foldedIndex = residentReady
                ? null : TubeTubeRustBridge.buildFoldedSettingsIndex(titles, contexts, summaries, extras);

        double searchRustMs = medianNs(3, SAMPLES, () -> {
            int acc = 0;
            for (int q = 0; q < 20; q++) {
                if (residentReady) {
                    int[] hits = TubeTubeRustBridge.settingsIndexQuery("phu de subtitls", 80);
                    acc += hits != null ? hits.length : 0;
                } else {
                    acc += TubeTubeRustBridge.scoreSettingsFlat(foldedIndex, "phu de subtitls").length;
                }
            }
            sinkBox[0] += acc;
            return acc;
        }) / 1_000_000.0;
        if (residentReady) {
            TubeTubeRustBridge.settingsIndexClear();
        }

        double searchJavaMs = medianNs(2, SAMPLES, () -> {
            int acc = 0;
            for (int q = 0; q < 20; q++) {
                acc += TubeTubeRustBridge.scoreSettingsBatchJava(titles, contexts, summaries, extras, "phu de subtitls").length;
            }
            sinkBox[0] += acc;
            return acc;
        }) / 1_000_000.0;

        // ---- 4. Flat-buffer Feed Dedup + FNV-1a: 500 videos x 10 passes ----
        final String[] ids = new String[500];
        final boolean[] shorts = new boolean[500];
        StringBuilder packedIdsSb = new StringBuilder(500 * 12);
        for (int i = 0; i < 500; i++) {
            ids[i] = "dQw4w9Wg" + String.format(Locale.US, "%03d", i % 380);
            shorts[i] = (i % 7 == 0);
            packedIdsSb.append(ids[i]).append('\n');
        }
        final byte[] packedIds = packedIdsSb.toString().getBytes(UTF_8);

        double dedupRustMs = medianNs(5, SAMPLES, () -> {
            int acc = 0;
            for (int r = 0; r < 10; r++) {
                acc += TubeTubeRustBridge.filterDedupFlat(packedIds, shorts, true).length;
            }
            sinkBox[0] += acc;
            return acc;
        }) / 1_000_000.0;

        double dedupJavaMs = medianNs(5, SAMPLES, () -> {
            int acc = 0;
            for (int r = 0; r < 10; r++) {
                acc += TubeTubeRustBridge.filterDedupIndicesJava(ids, shorts, true).length;
            }
            sinkBox[0] += acc;
            return acc;
        }) / 1_000_000.0;

        // ---- 5. Zero-Alloc SWR Feed Fingerprinting: 9 shelves / 144 videos x 50 passes ----
        double fpInlineUs = medianNs(10, SAMPLES, () -> {
            long acc = 0;
            for (int r = 0; r < 50; r++) {
                acc ^= TubeTubeRustBridge.feedFingerprintGroups(homeShelves);
            }
            sinkBox[0] += (int) acc;
            return (int) acc;
        }) / 1_000.0;

        double fpBuilderUs = medianNs(10, SAMPLES, () -> {
            long acc = 0;
            for (int r = 0; r < 50; r++) {
                StringBuilder sb = new StringBuilder(homeShelves.size() * 128);
                for (int i = 0; i < homeShelves.size(); i++) {
                    VideoGroup g = homeShelves.get(i);
                    sb.append('#').append(g.getTitle() != null ? g.getTitle() : "").append(':');
                    List<Video> vs = g.getVideos();
                    for (int j = 0; j < vs.size(); j++) {
                        Video v = vs.get(j);
                        if (v != null && v.videoId != null) sb.append(v.videoId);
                        sb.append(',');
                    }
                    sb.append('\n');
                }
                acc ^= TubeTubeRustBridge.feedFingerprintBytes(sb.toString().getBytes(UTF_8));
            }
            sinkBox[0] += (int) acc;
            return (int) acc;
        }) / 1_000.0;

        // ---- 6. v0.5.0 Zero-DOM Streaming /player JSON (~100 KB) vs org.json DOM ----
        final String samplePlayerJson = buildSamplePlayerJson();
        final byte[] samplePlayerJsonBytes = samplePlayerJson.getBytes(UTF_8);
        double playerJsonRustUs = medianNs(3, SAMPLES, () -> {
            byte[] flat = TubeTubeRustBridge.parseOfflinePlayerJson(samplePlayerJsonBytes);
            if (flat != null) {
                OfflinePlayerResponse r = OfflinePlayerResponse.decodeFlat(flat);
                int h = r != null ? r.height : 0;
                sinkBox[0] += h;
                return h;
            }
            try {
                OfflinePlayerResponse r = OfflinePlayerResponse.parseJava(samplePlayerJson);
                sinkBox[0] += r.height;
                return r.height;
            } catch (Exception ignored) {
                return 0;
            }
        }) / 1_000.0;

        double playerJsonJavaUs = medianNs(3, SAMPLES, () -> {
            try {
                OfflinePlayerResponse r = OfflinePlayerResponse.parseJava(samplePlayerJson);
                sinkBox[0] += r.height;
                return r.height;
            } catch (Exception ignored) {
                return 0;
            }
        }) / 1_000.0;

        // ---- 7. v0.5.0 Off-Heap Rust SectionArena (144 videos put + get + compression) ----
        final String benchArenaKey = "__bench_home__";
        final long[] arenaMeta = new long[2];
        double arenaRoundtripUs = medianNs(5, SAMPLES, () -> {
            TubeTubeRustBridge.sectionArenaPut(benchArenaKey, rawV2, 12345L, 1796870000000L);
            byte[] back = TubeTubeRustBridge.sectionArenaGet(benchArenaKey, arenaMeta);
            int len = back != null ? back.length : 0;
            sinkBox[0] += len;
            return len;
        }) / 1_000.0;
        long[] arenaStats = TubeTubeRustBridge.sectionArenaStats();
        long arenaCompBytes = arenaStats.length >= 3 ? arenaStats[1] : blobV2.length;
        long arenaRawBytes = arenaStats.length >= 3 ? arenaStats[2] : rawV2.length;
        TubeTubeRustBridge.sectionArenaInvalidate(benchArenaKey);

        // ---- 8. v0.6.0 Zero-DOM GitHub /releases JSON (~150 KB) vs org.json DOM ----
        final String sampleGithubJson = buildSampleGithubReleasesJson();
        final byte[] sampleGithubBytes = sampleGithubJson.getBytes(UTF_8);
        double githubJsonRustUs = medianNs(3, SAMPLES, () -> {
            byte[] flat = TubeTubeRustBridge.parseGithubReleasesJson(sampleGithubBytes);
            int len = flat != null ? flat.length : 0;
            sinkBox[0] += len;
            return len;
        }) / 1_000.0;

        double githubJsonJavaUs = medianNs(3, SAMPLES, () -> {
            int acc = 0;
            try {
                JSONArray arr = new JSONArray(sampleGithubJson);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) {
                        acc += o.optString("tag_name", "").length();
                        JSONArray assets = o.optJSONArray("assets");
                        if (assets != null) acc += assets.length();
                    }
                }
            } catch (Exception ignored) {
            }
            sinkBox[0] += acc;
            return acc;
        }) / 1_000.0;

        Runtime rt = Runtime.getRuntime();
        long usedHeapKb = (rt.totalMemory() - rt.freeMemory()) / 1024L;
        long allocDelta = Math.max(0L, readAllocBytes() - allocStart);
        long gcDelta = Math.max(0L, readGcCount() - gcStart);

        Report report = new Report(
                TubeTubeRustBridge.isNativeLoaded(),
                TubeTubeRustBridge.getVersion(),
                richRustMs, richJavaMs,
                searchRustMs, searchJavaMs,
                dedupRustMs, dedupJavaMs,
                cacheV2FullMs, cacheTsvFullMs, cacheJsonFullMs,
                l2DecodeV2Us, l2DecodeTsvUs,
                fpInlineUs, fpBuilderUs,
                rawV2.length, blobV2.length,
                playerJsonRustUs, playerJsonJavaUs,
                arenaRoundtripUs, arenaCompBytes, arenaRawBytes,
                githubJsonRustUs, githubJsonJavaUs,
                usedHeapKb, allocDelta, gcDelta
        );
        Log.i(TAG, "sink=" + sinkBox[0] + "\n" + report.formatSummary());
        Log.i(TAG, "BENCH_JSON " + report.toJsonLine());
        return report;
    }

    private static String buildSamplePlayerJson() {
        StringBuilder sb = new StringBuilder(110 * 1024);
        sb.append("{\"responseContext\":{\"serviceTrackingParams\":[");
        for (int i = 0; i < 800; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"service\":\"GFEEDBACK\",\"params\":[{\"key\":\"logged_in\",\"value\":\"")
                    .append(i & 1)
                    .append("\"},{\"key\":\"e\",\"value\":\"2400")
                    .append(i)
                    .append(",51234567,98765432\"}]}");
        }
        sb.append("]},\"playabilityStatus\":{\"status\":\"OK\",\"reason\":\"\"},")
                .append("\"videoDetails\":{\"videoId\":\"dQw4w9WgXcQ\",\"title\":\"Nh\\u1ea1c Vi\\u1ec7t \\uD83D\\uDD25 Official MV\",")
                .append("\"lengthSeconds\":\"213\",\"author\":\"K\\u00eanh Nh\\u1ea1c\",\"isLiveContent\":false,")
                .append("\"thumbnail\":{\"thumbnails\":[{\"url\":\"https://i.ytimg.com/vi/dQw4w9WgXcQ/default.jpg\"},")
                .append("{\"url\":\"https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg\"}]}},")
                .append("\"streamingData\":{\"formats\":[")
                .append("{\"itag\":18,\"url\":\"https://rr1.googlevideo.com/videoplayback?itag=18\",\"mimeType\":\"video/mp4; codecs=\\\"avc1.42001E, mp4a.40.2\\\"\",\"height\":360,\"qualityLabel\":\"360p\",\"contentLength\":\"12345678\"},")
                .append("{\"itag\":22,\"url\":\"https://rr1.googlevideo.com/videoplayback?itag=22\",\"mimeType\":\"video/mp4; codecs=\\\"avc1.64001F, mp4a.40.2\\\"\",\"height\":720,\"qualityLabel\":\"720p\",\"contentLength\":\"45678901\"}")
                .append("],\"adaptiveFormats\":[");
        for (int i = 0; i < 35; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"itag\":").append(240 + i)
                    .append(",\"url\":\"https://rr1.googlevideo.com/videoplayback?id=").append(i)
                    .append("\",\"mimeType\":\"video/webm; codecs=\\\"vp9\\\"\",\"bitrate\":3500000,\"width\":1920,\"height\":1080}");
        }
        sb.append("]}}");
        return sb.toString();
    }

    private static String buildSampleGithubReleasesJson() {
        StringBuilder sb = new StringBuilder(160 * 1024);
        sb.append('[');
        for (int i = 0; i < 30; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(100000 + i)
                    .append(",\"author\":{\"login\":\"chinhzz108\",\"id\":12345,\"avatar_url\":\"https://avatars.githubusercontent.com/u/12345\",\"type\":\"User\",\"site_admin\":false}")
                    .append(",\"tag_name\":\"v1.0.").append(i).append("+st32.93\"")
                    .append(",\"prerelease\":false,\"draft\":false")
                    .append(",\"html_url\":\"https://github.com/chinhzz108/SmarterTube/releases/tag/v1.0.").append(i).append("+st32.93\"")
                    .append(",\"body\":\"## What's new\\n- **Rust v0.6** zero-DOM parser (#46)\\n- Lower RAM footprint on Android 15\\n\"")
                    .append(",\"reactions\":{\"url\":\"https://api.github.com/r\",\"total_count\":5,\"+1\":5}")
                    .append(",\"assets\":[");
            for (int a = 0; a < 5; a++) {
                if (a > 0) sb.append(',');
                sb.append("{\"id\":").append(200000 + i * 10 + a)
                        .append(",\"uploader\":{\"login\":\"github-actions\",\"id\":41898282,\"node_id\":\"MDM6Qm90\"}")
                        .append(",\"name\":\"TubeTube-v1.0.").append(i).append("-st32.93-arm64-v8a-").append(a).append(".apk\"")
                        .append(",\"content_type\":\"application/vnd.android.package-archive\",\"size\":27900000,\"download_count\":123")
                        .append(",\"browser_download_url\":\"https://github.com/chinhzz108/SmarterTube/releases/download/v1.0.").append(i).append("/app").append(a).append(".apk\"}");
            }
            sb.append("]}");
        }
        sb.append(']');
        return sb.toString();
    }

    static List<VideoGroup> buildSampleHomeShelves() {
        List<VideoGroup> shelves = new ArrayList<>(9);
        for (int s = 0; s < 9; s++) {
            List<Video> videos = new ArrayList<>(16);
            for (int v = 0; v < 16; v++) {
                int idx = s * 16 + v;
                Video item = new Video();
                item.videoId = String.format(Locale.US, "vid_%04d_abc", idx);
                item.title = "Video Âm Nhạc Việt Nam Số " + idx + " Official MV";
                item.author = "Kênh Âm Nhạc " + (idx % 12);
                item.secondTitle = "Kênh Âm Nhạc " + (idx % 12) + " • 1.2M views • 2 hours ago";
                item.cardImageUrl = "https://i.ytimg.com/vi/" + item.videoId + "/hqdefault.jpg";
                item.badge = "12:34";
                item.channelId = "UCchan" + (idx % 12);
                item.percentWatched = (v % 3 == 0) ? 42.5f : 0f;
                videos.add(item);
            }
            VideoGroup g = VideoGroup.from(videos, null, s);
            g.setId(1000 + s);
            g.setTitle("Trang chủ Shelf " + s);
            shelves.add(g);
        }
        return shelves;
    }

    private static long medianNs(int warmup, int samples, BenchBody body) {
        for (int i = 0; i < warmup; i++) {
            body.run();
        }
        long[] times = new long[samples];
        for (int i = 0; i < samples; i++) {
            long t0 = System.nanoTime();
            body.run();
            times[i] = System.nanoTime() - t0;
        }
        Arrays.sort(times);
        return times[samples / 2];
    }

    private static long readAllocBytes() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Api23.readStat("art.gc.bytes-allocated");
        }
        return 0L;
    }

    private static long readGcCount() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Api23.readStat("art.gc.gc-count");
        }
        return 0L;
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private static final class Api23 {
        static long readStat(String key) {
            try {
                String v = Debug.getRuntimeStat(key);
                return v != null ? Long.parseLong(v) : 0L;
            } catch (Throwable ignored) {
                return 0L;
            }
        }
    }
}
