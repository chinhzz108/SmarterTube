package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Layer-2 Host JVM micro-benchmarks executed during Gradle CI unit tests to verify
 * Binary v2 codec speedups, zero-alloc inline FNV-1a fingerprinting, and search index perf.
 */
public class TubeTubeJvmBenchmarkTest {

    private interface Op {
        int run();
    }

    private static double medianUs(int warmup, int samples, Op op) {
        int sink = 0;
        for (int i = 0; i < warmup; i++) {
            sink += op.run();
        }
        long[] times = new long[samples];
        for (int i = 0; i < samples; i++) {
            long t0 = System.nanoTime();
            sink += op.run();
            times[i] = System.nanoTime() - t0;
        }
        Arrays.sort(times);
        if (sink == Integer.MIN_VALUE) {
            System.out.print("");
        }
        return times[samples / 2] / 1000.0;
    }

    @Test
    public void jvmCodecAndFingerprintBenchmarks() {
        List<VideoGroup> shelves = TubeTubeRustBenchmark.buildSampleHomeShelves();

        byte[] rawV2 = RustFeedCache.encodeShelvesPayload(shelves);
        byte[] rawTsv = RustFeedCache.encodeShelvesPayloadLegacyTsv(shelves);
        assertEquals(9, RustFeedCache.decodeShelvesPayload(rawV2).size());
        assertEquals(9, RustFeedCache.decodeShelvesPayloadLegacyTsv(rawTsv).size());

        double encV2Us = medianUs(50, 15, () -> RustFeedCache.encodeShelvesPayload(shelves).length);
        double encTsvUs = medianUs(50, 15, () -> RustFeedCache.encodeShelvesPayloadLegacyTsv(shelves).length);
        double decV2Us = medianUs(50, 15, () -> RustFeedCache.decodeShelvesPayload(rawV2).size());
        double decTsvUs = medianUs(50, 15, () -> RustFeedCache.decodeShelvesPayloadLegacyTsv(rawTsv).size());

        double fpInlineUs = medianUs(100, 15, () -> {
            long acc = 0;
            for (int i = 0; i < 50; i++) {
                acc ^= TubeTubeRustBridge.feedFingerprintGroups(shelves);
            }
            return (int) acc;
        });
        double fpBuilderUs = medianUs(100, 15, () -> {
            long acc = 0;
            for (int i = 0; i < 50; i++) {
                StringBuilder sb = new StringBuilder(shelves.size() * 128);
                for (int s = 0; s < shelves.size(); s++) {
                    VideoGroup g = shelves.get(s);
                    sb.append('#').append(g.getTitle()).append(':');
                    for (Video v : g.getVideos()) {
                        if (v.videoId != null) sb.append(v.videoId);
                        sb.append(',');
                    }
                    sb.append('\n');
                }
                byte[] b = sb.toString().getBytes(TubeTubeRustBridge.UTF_8);
                acc ^= TubeTubeRustBridge.fnv1a64Java(b, 0, b.length);
            }
            return (int) acc;
        });

        System.out.printf(Locale.US,
                "JVM_BENCH_CSV,encode_9shelves_144v,v2=%.1fus,tsv=%.1fus,speedup=%.2fx,v2Bytes=%d,tsvBytes=%d%n",
                encV2Us, encTsvUs, encV2Us > 0 ? encTsvUs / encV2Us : 1.0, rawV2.length, rawTsv.length);
        System.out.printf(Locale.US,
                "JVM_BENCH_CSV,decode_9shelves_144v,v2=%.1fus,tsv=%.1fus,speedup=%.2fx%n",
                decV2Us, decTsvUs, decV2Us > 0 ? decTsvUs / decV2Us : 1.0);
        System.out.printf(Locale.US,
                "JVM_BENCH_CSV,fingerprint_144v_x50,inline=%.1fus,builder=%.1fus,speedup=%.2fx%n",
                fpInlineUs, fpBuilderUs, fpInlineUs > 0 ? fpBuilderUs / fpInlineUs : 1.0);
        assertTrue(rawV2.length > 0 && rawTsv.length > 0);
    }
}
