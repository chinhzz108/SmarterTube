package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Head-to-head on-device benchmark suite comparing TubeTube's native Rust JNI core
 * ({@code libtubetube_rust.so}) against the pure-Java / Android Regex / org.json baselines.
 *
 * Results are formatted both for in-app display (About -> Performance Benchmark) and
 * structured logcat capture (`adb logcat -s TubeTubeBench`).
 */
public final class TubeTubeRustBenchmark {
    private static final String TAG = "TubeTubeBench";

    public static final class Report {
        public final boolean rustActive;
        public final String rustVersion;
        public final double richScanRustMs;
        public final double richScanJavaMs;
        public final double searchRustMs;
        public final double searchJavaMs;
        public final double dedupRustMs;
        public final double dedupJavaMs;
        public final double cacheRustMs;
        public final double cacheJsonMs;
        public final int rawCacheBytes;
        public final int rustCacheBytes;
        public final long usedHeapKb;

        Report(boolean rustActive, String rustVersion,
               double richScanRustMs, double richScanJavaMs,
               double searchRustMs, double searchJavaMs,
               double dedupRustMs, double dedupJavaMs,
               double cacheRustMs, double cacheJsonMs,
               int rawCacheBytes, int rustCacheBytes, long usedHeapKb) {
            this.rustActive = rustActive;
            this.rustVersion = rustVersion;
            this.richScanRustMs = richScanRustMs;
            this.richScanJavaMs = richScanJavaMs;
            this.searchRustMs = searchRustMs;
            this.searchJavaMs = searchJavaMs;
            this.dedupRustMs = dedupRustMs;
            this.dedupJavaMs = dedupJavaMs;
            this.cacheRustMs = cacheRustMs;
            this.cacheJsonMs = cacheJsonMs;
            this.rawCacheBytes = rawCacheBytes;
            this.rustCacheBytes = rustCacheBytes;
            this.usedHeapKb = usedHeapKb;
        }

        public String formatSummary() {
            double scanSpeedup = richScanRustMs > 0 ? richScanJavaMs / richScanRustMs : 1.0;
            double searchSpeedup = searchRustMs > 0 ? searchJavaMs / searchRustMs : 1.0;
            double dedupSpeedup = dedupRustMs > 0 ? dedupJavaMs / dedupRustMs : 1.0;
            double cacheSpeedup = cacheRustMs > 0 ? cacheJsonMs / cacheRustMs : 1.0;
            double compression = rustCacheBytes > 0 ? (double) rawCacheBytes / rustCacheBytes : 1.0;
            return String.format(Locale.US,
                    "Rust Core: %s (%s)\n\n"
                            + "1) Rich-Text Links & Timestamps (500 comments):\n"
                            + "   Rust JNI: %.2f ms  |  Java Regex: %.2f ms  (%.2fx faster)\n\n"
                            + "2) Feed & Notifications Cache Pack+Unpack (100 videos):\n"
                            + "   Rust TTFC+LZ+CRC32: %.2f ms  |  org.json: %.2f ms  (%.2fx faster)\n"
                            + "   Disk footprint: %d B -> %d B (%.2fx smaller)\n\n"
                            + "3) Vietnamese Fuzzy Search (150 items x 20 queries):\n"
                            + "   Rust JNI: %.2f ms  |  Java: %.2f ms  (%.2fx)\n\n"
                            + "4) Video Feed Dedup + Shorts Strip (500 videos x 10):\n"
                            + "   Rust FNV-1a: %.2f ms  |  Java HashSet: %.2f ms  (%.2fx)\n\n"
                            + "App JVM Heap Used: %.1f MB",
                    rustActive ? "ACTIVE" : "FALLBACK",
                    rustVersion,
                    richScanRustMs, richScanJavaMs, scanSpeedup,
                    cacheRustMs, cacheJsonMs, cacheSpeedup,
                    rawCacheBytes, rustCacheBytes, compression,
                    searchRustMs, searchJavaMs, searchSpeedup,
                    dedupRustMs, dedupJavaMs, dedupSpeedup,
                    usedHeapKb / 1024.0);
        }
    }

    private TubeTubeRustBenchmark() {}

    /** Runs the full benchmark suite synchronously; call off the main thread. */
    public static Report runAll() {
        // Warmup ART JIT slightly so Java baseline is fair (not cold-interpreter biased).
        String sampleComment = "🔥 Đoạn hay 02:35 và 1:05:09 xem link https://youtu.be/dQw4w9WgXcQ. #HàiHước #NhạcTrẻ";
        for (int i = 0; i < 20; i++) {
            TubeTubeRustBridge.scanRichLinks(sampleComment, true);
            TubeTubeRustBridge.scanRichLinksJava(sampleComment, true);
        }

        // 1. Rich-text links/hashtags/timestamps: 500 comments
        long t0 = System.nanoTime();
        int sink = 0;
        for (int i = 0; i < 500; i++) {
            sink += TubeTubeRustBridge.scanRichLinks(sampleComment, true).length;
        }
        double richRustMs = (System.nanoTime() - t0) / 1_000_000.0;

        long t1 = System.nanoTime();
        for (int i = 0; i < 500; i++) {
            sink += TubeTubeRustBridge.scanRichLinksJava(sampleComment, true).length;
        }
        double richJavaMs = (System.nanoTime() - t1) / 1_000_000.0;

        // 2. Feed/Notifications cache codec: 100 videos pack+unpack (Rust TTFC+LZ+CRC32 vs org.json)
        StringBuilder flat = new StringBuilder(16 * 1024);
        for (int i = 0; i < 100; i++) {
            flat.append("vid_").append(i)
                    .append('\t').append("Video Âm Nhạc Việt Nam Số ").append(i)
                    .append('\t').append("Kênh Official ").append(i % 12)
                    .append('\t').append("https://i.ytimg.com/vi/vid_").append(i).append("/hqdefault.jpg")
                    .append('\t').append("12:34")
                    .append('\t').append("1.2M views • 2 hours ago")
                    .append('\n');
        }
        byte[] rawBytes = flat.toString().getBytes(StandardCharsets.UTF_8);
        long[] tsOut = new long[1];
        byte[] sampleBlob = TubeTubeRustBridge.packFeedBlob(1796870000000L, rawBytes);

        long t2 = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            byte[] b = TubeTubeRustBridge.packFeedBlob(1796870000000L, rawBytes);
            byte[] u = TubeTubeRustBridge.unpackFeedBlob(b, tsOut);
            sink += (u != null ? u.length : 0);
        }
        double cacheRustMs = (System.nanoTime() - t2) / 10_000_000.0; // per 100-video cycle

        long t3 = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            try {
                JSONArray arr = new JSONArray();
                for (int v = 0; v < 100; v++) {
                    JSONObject o = new JSONObject();
                    o.put("id", "vid_" + v);
                    o.put("title", "Video Âm Nhạc Việt Nam Số " + v);
                    o.put("author", "Kênh Official " + (v % 12));
                    o.put("thumb", "https://i.ytimg.com/vi/vid_" + v + "/hqdefault.jpg");
                    o.put("badge", "12:34");
                    o.put("meta", "1.2M views • 2 hours ago");
                    arr.put(o);
                }
                String json = arr.toString();
                JSONArray parsed = new JSONArray(json);
                for (int v = 0; v < parsed.length(); v++) {
                    JSONObject o = parsed.getJSONObject(v);
                    sink += o.optString("id").length() + o.optString("title").length();
                }
            } catch (Exception ignored) {
            }
        }
        double cacheJsonMs = (System.nanoTime() - t3) / 10_000_000.0;

        // 3. Vietnamese fuzzy settings search: 150 items x 20 queries
        int items = 150;
        String[] titles = new String[items];
        String[] contexts = new String[items];
        String[] summaries = new String[items];
        String[] extras = new String[items];
        for (int i = 0; i < items; i++) {
            titles[i] = (i % 5 == 0) ? "Phụ đề & Tốc độ phát video " + i : "Cài đặt chất lượng âm thanh " + i;
            contexts[i] = "Trình phát video";
            summaries[i] = "Tùy chỉnh hiển thị độ phân giải và bộ đệm mạng";
            extras[i] = "1080p60 4K HDR Subtitles Speed";
        }
        long t4 = System.nanoTime();
        for (int q = 0; q < 20; q++) {
            int[] res = TubeTubeRustBridge.scoreSettingsBatch(titles, contexts, summaries, extras, "phu de subtitls");
            sink += res.length;
        }
        double searchRustMs = (System.nanoTime() - t4) / 1_000_000.0;

        long t5 = System.nanoTime();
        for (int q = 0; q < 20; q++) {
            int[] res = TubeTubeRustBridge.scoreSettingsBatchJava(titles, contexts, summaries, extras, "phu de subtitls");
            sink += res.length;
        }
        double searchJavaMs = (System.nanoTime() - t5) / 1_000_000.0;

        // 4. Feed dedup + Shorts strip: 500 videos x 10 passes
        String[] ids = new String[500];
        boolean[] shorts = new boolean[500];
        for (int i = 0; i < 500; i++) {
            ids[i] = "dQw4w9Wg" + String.format(Locale.US, "%03d", i % 380);
            shorts[i] = (i % 7 == 0);
        }
        long t6 = System.nanoTime();
        for (int r = 0; r < 10; r++) {
            sink += TubeTubeRustBridge.filterDedupIndices(ids, shorts, true).length;
        }
        double dedupRustMs = (System.nanoTime() - t6) / 1_000_000.0;

        long t7 = System.nanoTime();
        for (int r = 0; r < 10; r++) {
            sink += TubeTubeRustBridge.filterDedupIndicesJava(ids, shorts, true).length;
        }
        double dedupJavaMs = (System.nanoTime() - t7) / 1_000_000.0;

        Runtime rt = Runtime.getRuntime();
        long usedHeapKb = (rt.totalMemory() - rt.freeMemory()) / 1024L;

        Report report = new Report(
                TubeTubeRustBridge.isNativeLoaded(),
                TubeTubeRustBridge.getVersion(),
                richRustMs, richJavaMs,
                searchRustMs, searchJavaMs,
                dedupRustMs, dedupJavaMs,
                cacheRustMs, cacheJsonMs,
                rawBytes.length, sampleBlob.length,
                usedHeapKb
        );
        Log.i(TAG, "sink=" + sink + "\n" + report.formatSummary());
        return report;
    }
}
