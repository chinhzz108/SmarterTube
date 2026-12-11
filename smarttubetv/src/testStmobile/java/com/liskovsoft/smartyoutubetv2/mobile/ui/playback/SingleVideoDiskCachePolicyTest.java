package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SingleVideoDiskCachePolicyTest {
    private static final long MB = 1024L * 1024L;

    @Test
    public void diskBudgetRespectsNetworkTypeAndFreeStorageSafetyFloor() {
        long plentyStorage = 20L * 1024L * MB; // 20 GB free
        assertEquals(360L * MB, SingleVideoDiskCachePolicy.computeDiskBudgetBytes(true, false, plentyStorage));
        assertEquals(96L * MB, SingleVideoDiskCachePolicy.computeDiskBudgetBytes(false, true, plentyStorage));
        // Metered Wi-Fi hotspot still uses conservative cellular cap
        assertEquals(96L * MB, SingleVideoDiskCachePolicy.computeDiskBudgetBytes(true, true, plentyStorage));

        // 1 GB free -> 15% cap = ~153 MB (< 360 MB Wi-Fi cap, > 96 MB cellular cap)
        long oneGbFree = 1024L * MB;
        long wifi1g = SingleVideoDiskCachePolicy.computeDiskBudgetBytes(true, false, oneGbFree);
        assertTrue(wifi1g > 150L * MB && wifi1g <= 155L * MB);
        assertEquals(96L * MB, SingleVideoDiskCachePolicy.computeDiskBudgetBytes(false, true, oneGbFree));

        // Below 300 MB free storage -> disk prefetch disabled (0 B)
        assertEquals(0L, SingleVideoDiskCachePolicy.computeDiskBudgetBytes(true, false, 299L * MB));
        assertEquals(0L, SingleVideoDiskCachePolicy.computeDiskBudgetBytes(true, false, 0L));
    }

    @Test
    public void prefetchGateStrictlyRequiresForegroundNonLiveVodAndWarmup() {
        // Happy path: foreground visible, not background audio-only, DASH VOD, not live, warmed up, 360 MB budget
        assertTrue(SingleVideoDiskCachePolicy.shouldRunPrefetch(true, false, true, false, true, 360L * MB));

        // Leaving app / onStop -> MUST stop immediately
        assertFalse(SingleVideoDiskCachePolicy.shouldRunPrefetch(false, false, true, false, true, 360L * MB));
        // Entering background MP3 audio-only -> MUST stop immediately
        assertFalse(SingleVideoDiskCachePolicy.shouldRunPrefetch(true, true, true, false, true, 360L * MB));
        // Non-DASH source (SABR/HLS) -> disabled
        assertFalse(SingleVideoDiskCachePolicy.shouldRunPrefetch(true, false, false, false, true, 360L * MB));
        // Live stream -> disabled
        assertFalse(SingleVideoDiskCachePolicy.shouldRunPrefetch(true, false, true, true, true, 360L * MB));
        // Still in startup warmup -> wait so first frame gets 100% bandwidth
        assertFalse(SingleVideoDiskCachePolicy.shouldRunPrefetch(true, false, true, false, false, 360L * MB));
        // Low storage -> disabled
        assertFalse(SingleVideoDiskCachePolicy.shouldRunPrefetch(true, false, true, false, true, 0L));

        assertFalse(SingleVideoDiskCachePolicy.isWarmupSatisfied(1_000L, 512L * 1024L));
        // Fast initial 2 MB download at 500ms must NOT bypass startup warmup and fight ExoPlayer!
        assertFalse(SingleVideoDiskCachePolicy.isWarmupSatisfied(500L, 2L * MB));
        assertFalse(SingleVideoDiskCachePolicy.isWarmupSatisfied(3_500L, 2L * MB));
        assertTrue(SingleVideoDiskCachePolicy.isWarmupSatisfied(5_000L, 0L));

        // RAM headroom gate: prefetcher yields whenever ExoPlayer's RAM runway < 8s!
        assertFalse(SingleVideoDiskCachePolicy.hasHealthyRamForPrefetch(0L));
        assertFalse(SingleVideoDiskCachePolicy.hasHealthyRamForPrefetch(7_999L));
        assertTrue(SingleVideoDiskCachePolicy.hasHealthyRamForPrefetch(8_000L));
        assertTrue(SingleVideoDiskCachePolicy.hasHealthyRamForPrefetch(15_000L));
    }

    @Test
    public void ramTargetsStayUltraLowForVodAndDropTo3Point5MbForBackgroundMp3() {
        // Background MP3 (audio-only) drops to ~3.5 MB regardless of device RAM
        assertEquals(SingleVideoDiskCachePolicy.RAM_TARGET_AUDIO_ONLY_BYTES,
                SingleVideoDiskCachePolicy.computeRamTargetBytes(false, true, true, false));
        assertEquals(SingleVideoDiskCachePolicy.RAM_TARGET_AUDIO_ONLY_BYTES,
                SingleVideoDiskCachePolicy.computeRamTargetBytes(false, false, false, false));

        // Live low-latency mode
        assertEquals(8 * 1024 * 1024,
                SingleVideoDiskCachePolicy.computeRamTargetBytes(true, true, false, true));

        // Disk-backed 1080p/1440p VOD: 24 MB (>=4GB) / 16 MB (<4GB) RAM ceiling
        assertEquals(24 * 1024 * 1024,
                SingleVideoDiskCachePolicy.computeRamTargetBytes(true, true, true, false));
        assertEquals(16 * 1024 * 1024,
                SingleVideoDiskCachePolicy.computeRamTargetBytes(true, false, true, false));

        // Non-disk-backed fallback (HLS/progressive): 32 MB (>=4GB) / 20 MB (<4GB)
        assertEquals(32 * 1024 * 1024,
                SingleVideoDiskCachePolicy.computeRamTargetBytes(true, true, false, false));
        assertEquals(20 * 1024 * 1024,
                SingleVideoDiskCachePolicy.computeRamTargetBytes(true, false, false, false));
    }

    @Test
    public void audioCompanionPrefetchesAheadOfVideoTimelineRatio() {
        // Video 20% cached, audio 10% cached -> fetch audio first so seeking forward has audio ready
        assertTrue(SingleVideoDiskCachePolicy.shouldPrefetchAudioFirst(200, 1000, 10, 100));
        // Video 20% cached, audio 25% cached -> audio already >= +2% ahead -> fetch video
        assertFalse(SingleVideoDiskCachePolicy.shouldPrefetchAudioFirst(200, 1000, 25, 100));
        // Audio already at 100% EOF -> fetch video
        assertFalse(SingleVideoDiskCachePolicy.shouldPrefetchAudioFirst(500, 1000, 100, 100));
    }

    @Test
    public void bridgeParsesVideoplaybackUrlCanonicalKeyAndSlidingDiskRing() {
        String url1 = "https://rr1---sn.googlevideo.com/videoplayback?expire=1800000&itag=308&clen=600000000&dur=600.0&mime=video%2Fwebm&rn=1&rbuf=5000";
        String url2 = "https://rr4---sn.googlevideo.com/videoplayback?expire=1800999&itag=308&clen=600000000&dur=600.0&mime=video%2Fwebm&rn=9&rbuf=18000";

        long[] parsed = TubeTubeRustBridge.parseStreamUrl(url1);
        assertEquals(1L, parsed[0]);
        assertEquals(308L, parsed[1]);
        assertEquals(600_000_000L, parsed[2]);
        assertEquals(600_000L, parsed[3]);
        assertEquals(0L, parsed[4]);

        // Ephemeral tokens & CDN host differences MUST produce the EXACT same canonical SimpleCache key
        assertEquals("v_abc123XYZ00_i_308", TubeTubeRustBridge.canonicalStreamCacheKey("abc123XYZ00", url1));
        assertEquals("v_abc123XYZ00_i_308", TubeTubeRustBridge.canonicalStreamCacheKey("abc123XYZ00", url2));

        // Multi-language / dubbed audio streams sharing an itag but differing in xtags MUST NOT collide!
        String audioEn = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&clen=12000000&dur=600.0&mime=audio%2Fwebm&xtags=acont%3Doriginal%3Alang%3Den&rn=1";
        String audioVi = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&clen=12000000&dur=600.0&mime=audio%2Fwebm&xtags=acont%3Ddubbed%3Alang%3Dvi&rn=2";
        String audioEn2 = "https://rr9---sn.googlevideo.com/videoplayback?itag=251&clen=12000000&dur=600.0&mime=audio%2Fwebm&xtags=acont%3Doriginal%3Alang%3Den&rn=8";
        String keyEn = TubeTubeRustBridge.canonicalStreamCacheKey("abc123XYZ00", audioEn);
        String keyVi = TubeTubeRustBridge.canonicalStreamCacheKey("abc123XYZ00", audioVi);
        String keyEn2 = TubeTubeRustBridge.canonicalStreamCacheKey("abc123XYZ00", audioEn2);
        assertEquals(keyEn, keyEn2);
        assertFalse("Different xtags must yield distinct cache keys", keyEn.equals(keyVi));
        assertTrue(keyEn.startsWith("v_abc123XYZ00_i_251_x_"));

        // Live & subtitle URLs rejected
        assertEquals(0L, TubeTubeRustBridge.parseStreamUrl("https://rr1.googlevideo.com/videoplayback?itag=303&sq=100")[0]);
        assertEquals(0L, TubeTubeRustBridge.parseStreamUrl("https://www.youtube.com/api/timedtext?v=abc")[0]);

        // Sliding window prefetch planning + diskBufferedMs projection
        long gen = TubeTubeRustBridge.streamCacheBeginVideo("abc123XYZ00");
        TubeTubeRustBridge.streamCacheRecordSpan(gen, false, 308, 0L, 20L * MB, 600L * MB, 600_000L);
        long[] plan1 = TubeTubeRustBridge.streamCachePlanPrefetch(gen, false, 308, 10L * MB, 360L * MB, 1L * MB, 360L * MB);
        assertArrayEquals(new long[]{20L * MB, 1L * MB}, plan1);

        // Simulate LRU eviction of [15 MB, 20 MB) -> removeSpan syncs tracker so planner re-fetches evicted gap!
        TubeTubeRustBridge.streamCacheRemoveSpan(gen, false, 308, 15L * MB, 20L * MB);
        long[] afterEvict = TubeTubeRustBridge.streamCachePlanPrefetch(gen, false, 308, 10L * MB, 360L * MB, 1L * MB, 360L * MB);
        assertArrayEquals(new long[]{15L * MB, 1L * MB}, afterEvict);
        TubeTubeRustBridge.streamCacheRecordSpan(gen, false, 308, 15L * MB, 20L * MB, 600L * MB, 600_000L);

        // Simulate 320 MB cached contiguously on Flash while ExoPlayer RAM cursor is at 20 MB (20s)
        TubeTubeRustBridge.streamCacheRecordSpan(gen, false, 308, 20L * MB, 320L * MB, 600L * MB, 600_000L);
        long diskBufMs = TubeTubeRustBridge.streamCacheDiskBufferedMs(gen, 5_000L, 20_000L, 600_000L, 20L * MB);
        assertEquals(320_000L, diskBufMs); // 5m20s preloaded on Flash!

        // Budget exhausted ahead of 20 MB when budget is 300 MB (320 - 20 = 300 MB ahead)
        long[] exhausted = TubeTubeRustBridge.streamCachePlanPrefetch(gen, false, 308, 20L * MB, 300L * MB, 1L * MB, 300L * MB);
        assertArrayEquals(new long[]{-1L, 0L}, exhausted);

        // Playhead slides forward to 120 MB -> only 200 MB left ahead -> sliding ring resumes cleanly!
        long[] resumed = TubeTubeRustBridge.streamCachePlanPrefetch(gen, false, 308, 120L * MB, 300L * MB, 1L * MB, 300L * MB);
        assertArrayEquals(new long[]{320L * MB, 1L * MB}, resumed);

        // Clear invalidates old generation immediately
        long gen2 = TubeTubeRustBridge.streamCacheClear();
        assertTrue(gen2 > gen);
        assertEquals(20_000L, TubeTubeRustBridge.streamCacheDiskBufferedMs(gen, 5_000L, 20_000L, 600_000L, 20L * MB));
    }
}
