package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import com.google.android.exoplayer2.Format;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.TrackSelectorManager;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.track.MediaTrack;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.track.VideoTrack;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class AdaptiveQualityPolicyTest {

    private static FormatItem format(String id, String title, int w, int h, float fps, int bitrateBps) {
        VideoTrack track = new VideoTrack(TrackSelectorManager.RENDERER_INDEX_VIDEO);
        track.format = Format.createVideoSampleFormat(id, null, "vp9", bitrateBps, -1, w, h, fps, null, null);
        return new FormatItem() {
            @Override public int getId() { return id.hashCode(); }
            @Override public String getFormatId() { return id; }
            @Override public CharSequence getTitle() { return title; }
            @Override public boolean isDefault() { return false; }
            @Override public boolean isSelected() { return false; }
            @Override public boolean isPreset() { return false; }
            @Override public float getFrameRate() { return fps; }
            @Override public String getLanguage() { return null; }
            @Override public int getWidth() { return w; }
            @Override public int getHeight() { return h; }
            @Override public int getType() { return FormatItem.TYPE_VIDEO; }
            @Override public MediaTrack getTrack() { return track; }
        };
    }

    private static List<AdaptiveQualityPolicy.Tier> sampleTiers() {
        List<FormatItem> formats = Arrays.asList(
                format("315", "2160p60 vp9", 3840, 2160, 60f, 18_000_000),
                format("303", "1080p60 vp9", 1920, 1080, 60f, 5_500_000),
                format("248", "1080p vp9", 1920, 1080, 30f, 3_200_000),
                format("247", "720p vp9", 1280, 720, 30f, 1_600_000),
                format("244", "480p vp9", 854, 480, 30f, 900_000),
                format("243", "360p vp9", 640, 360, 30f, 500_000),
                format("242", "240p vp9", 426, 240, 30f, 260_000),
                format("278", "144p vp9", 256, 144, 30f, 130_000)
        );
        return AdaptiveQualityPolicy.buildTiers(formats, formats.get(1));
    }

    @Test
    public void initialTierCapsAt1080pOnFastWifiAndStartsLowerOnSlowCellular() {
        List<AdaptiveQualityPolicy.Tier> tiers = sampleTiers();
        AdaptiveQualityPolicy fastWifi = new AdaptiveQualityPolicy();
        // Starting on 4K (index 0) on Auto mode -> caps at 1080p60 (index 1) on fast Wi-Fi.
        AdaptiveQualityPolicy.Decision dWifi = fastWifi.decideInitialTier(0L, tiers, 0, true, false, 40_000);
        assertEquals(AdaptiveQualityPolicy.Action.STEP_DOWN, dWifi.action);
        assertEquals("1080p60", dWifi.target.label);

        AdaptiveQualityPolicy slowCell = new AdaptiveQualityPolicy();
        // Slow metered 4G (~3 Mbps link -> conservative ~1000 kbps budget) -> starts at 480p/360p!
        AdaptiveQualityPolicy.Decision dCell = slowCell.decideInitialTier(0L, tiers, 1, false, true, 3_000);
        assertEquals(AdaptiveQualityPolicy.Action.STEP_DOWN, dCell.action);
        assertTrue("Expected <=480p on slow metered link, got " + dCell.target.label,
                dCell.target.bucketHeight <= 480);

        assertEquals(360, AdaptiveQualityPolicy.recommendedInitialMaxHeight(false, true, 1_500, 900));
        assertEquals(720, AdaptiveQualityPolicy.recommendedInitialMaxHeight(false, true, 9_000, 3_000));
        assertEquals(1080, AdaptiveQualityPolicy.recommendedInitialMaxHeight(true, false, 50_000, 12_000));
    }

    @Test
    public void proactivelyStepsDownBeforeBufferRunsDry() {
        List<AdaptiveQualityPolicy.Tier> tiers = sampleTiers();
        AdaptiveQualityPolicy policy = new AdaptiveQualityPolicy();
        policy.seedThroughputKbps(1_800); // far below 1080p60 (5500 kbps)

        // Buffer draining steadily from 10s -> 8.5s -> 7.0s -> 5.5s while STILL playing (no stall yet!)
        long t = 10_000L;
        AdaptiveQualityPolicy.Decision d1 = policy.evaluate(t, tiers, 1, 10_000L, 300_000L, 10_000L, true, true, true, 1.0f, true, false, 10_000);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, d1.action);

        AdaptiveQualityPolicy.Decision d2 = policy.evaluate(t + 1_000L, tiers, 1, 11_000L, 300_000L, 8_500L, true, true, true, 1.0f, true, false, 10_000);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, d2.action);

        // 2nd consecutive drain with severe bandwidth mismatch (< 65% of 5500 kbps) triggers proactive drop!
        AdaptiveQualityPolicy.Decision d3 = policy.evaluate(t + 2_000L, tiers, 1, 12_000L, 300_000L, 7_000L, true, true, true, 1.0f, true, false, 10_000);
        assertEquals(AdaptiveQualityPolicy.Action.STEP_DOWN, d3.action);
        assertNotNull(d3.target);
        assertTrue("Should drop to sustainable tier <=720p, got " + d3.target.label,
                d3.target.bucketHeight <= 720);
    }

    @Test
    public void emergencyStallRescuesPlaybackPromptly() {
        List<AdaptiveQualityPolicy.Tier> tiers = sampleTiers();
        AdaptiveQualityPolicy policy = new AdaptiveQualityPolicy();

        // Stalling (playWhenReady=true, isPlaying=false, buffer=500ms) for 2 seconds -> steps down!
        assertEquals(AdaptiveQualityPolicy.Action.KEEP,
                policy.evaluate(10_000L, tiers, 1, 20_000L, 300_000L, 500L, true, false, true, 1.0f, true, false, 0).action);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP,
                policy.evaluate(11_000L, tiers, 1, 20_000L, 300_000L, 500L, true, false, true, 1.0f, true, false, 0).action);
        AdaptiveQualityPolicy.Decision rescue =
                policy.evaluate(12_000L, tiers, 1, 20_000L, 300_000L, 500L, true, false, true, 1.0f, true, false, 0);
        assertEquals(AdaptiveQualityPolicy.Action.STEP_DOWN, rescue.action);
        assertEquals("1080p", rescue.target.label);
    }

    @Test
    public void conservativeStepUpRequiresBufferCushionHeadroomAndCooldownAndNeverExceeds1080p() {
        List<AdaptiveQualityPolicy.Tier> tiers = sampleTiers();
        AdaptiveQualityPolicy policy = new AdaptiveQualityPolicy();
        policy.seedThroughputKbps(18_000); // plenty of Wi-Fi headroom

        // Currently at 720p (index 3), buffer=30s -> steps up 1 tier to 1080p (index 2)
        AdaptiveQualityPolicy.Decision up1 = policy.evaluate(
                30_000L, tiers, 3, 20_000L, 300_000L, 30_000L, true, true, false, 1.0f, true, false, 50_000);
        assertEquals(AdaptiveQualityPolicy.Action.STEP_UP, up1.action);
        assertEquals("1080p", up1.target.label);

        // Immediately after (5s later): blocked by 20s cooldown -> no rapid oscillation!
        AdaptiveQualityPolicy.Decision blocked = policy.evaluate(
                35_000L, tiers, 2, 25_000L, 300_000L, 32_000L, true, true, false, 1.0f, true, false, 50_000);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, blocked.action);

        // After 21s cooldown: steps up to 1080p60 (index 1)
        AdaptiveQualityPolicy.Decision up2 = policy.evaluate(
                51_000L, tiers, 2, 41_000L, 300_000L, 35_000L, true, true, false, 1.0f, true, false, 50_000);
        assertEquals(AdaptiveQualityPolicy.Action.STEP_UP, up2.action);
        assertEquals("1080p60", up2.target.label);

        // Even 30s later with 18 Mbps and 45s buffer: stays at 1080p60 (never auto-jumps to 4K!)
        AdaptiveQualityPolicy.Decision cap = policy.evaluate(
                85_000L, tiers, 1, 75_000L, 300_000L, 45_000L, true, true, false, 1.0f, true, false, 50_000);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, cap.action);
    }

    @Test
    public void ignoresIdleFullBufferTicksSeekJumpsAndNearEndOfVideo() {
        List<AdaptiveQualityPolicy.Tier> tiers = sampleTiers();
        AdaptiveQualityPolicy policy = new AdaptiveQualityPolicy();
        policy.seedThroughputKbps(10_000);

        // Full 50s buffer: 0 bytes downloaded for 1s while not stalling must NOT poison EWMA!
        int afterIdle = policy.recordBytesSample(0L, 1_000L, false);
        assertEquals(10_000, afterIdle);

        // User seeks forward +60s into unbuffered zone -> grace period prevents false step-down!
        policy.evaluate(10_000L, tiers, 1, 10_000L, 300_000L, 30_000L, true, true, false, 1.0f, true, false, 20_000);
        AdaptiveQualityPolicy.Decision duringSeek = policy.evaluate(
                11_000L, tiers, 1, 70_000L, 300_000L, 200L, true, false, true, 1.0f, true, false, 20_000);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, duringSeek.action);

        // Last 6 seconds of video: shrinking buffer is natural, must NOT drop quality!
        policy.resetForNewVideo();
        policy.evaluate(20_000L, tiers, 1, 293_000L, 300_000L, 7_000L, true, true, false, 1.0f, true, false, 20_000);
        AdaptiveQualityPolicy.Decision nearEnd = policy.evaluate(
                21_000L, tiers, 1, 297_000L, 300_000L, 3_000L, true, true, false, 1.0f, true, false, 20_000);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, nearEnd.action);
    }

    @Test
    public void zeroByteStartupHandshakeNeverPoisonsInitialThroughputTo144p() {
        List<AdaptiveQualityPolicy.Tier> tiers = sampleTiers();
        AdaptiveQualityPolicy policy = new AdaptiveQualityPolicy();

        // First 450ms handshake + ~46 KB RTT-bound /player JSON or DASH manifest before real video chunks:
        assertEquals(0, policy.recordBytesSample(0L, 450L, true));
        assertEquals(0, policy.recordBytesSample(46_000L, 450L, false));
        assertEquals(0, policy.getEwmaKbps());

        // Fast Wi-Fi must KEEP 1080p60 (index 1) rather than falsely dropping to 144p/240p!
        AdaptiveQualityPolicy.Decision init = policy.decideInitialTier(
                500L, tiers, 1, true, false, 40_000);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, init.action);

        // Once a real >=64 KB media chunk arrives, EWMA seeds accurately.
        int seeded = policy.recordBytesSample(1_500_000L, 1_000L, false);
        assertEquals(12_000, seeded);

        // Once initialized, a 0-byte stall tick or tiny background metadata poll must not erase throughput.
        assertEquals(12_000, policy.recordBytesSample(0L, 1_000L, true));
        assertEquals(12_000, policy.recordBytesSample(20_000L, 1_000L, false));
        // A real slow trickle (>0 bytes) during a stall DOES decay EWMA conservatively.
        int decayed = policy.recordBytesSample(4_000L, 1_000L, true);
        assertTrue("Expected trickle during stall to decay EWMA below 12000, got " + decayed,
                decayed < 12_000 && decayed > 1_000);
    }

    @Test
    public void fullBufferTrickleDoesNotDecayEwmaAndLiveStreamAdaptsNearLiveEdge() {
        List<AdaptiveQualityPolicy.Tier> tiers = sampleTiers();
        AdaptiveQualityPolicy policy = new AdaptiveQualityPolicy();
        policy.seedThroughputKbps(15_000);

        // With 25s buffered ahead and not stalling, a low-rate trickle (e.g. ExoPlayer pacing)
        // must NOT drag EWMA downward!
        assertEquals(15_000, policy.recordBytesSample(64_000L, 1_000L, false, 25_000L));

        // Live stream near live edge (duration - position = 2s): nearEnd guard must NOT disable ABR!
        policy.resetForNewVideo();
        policy.seedThroughputKbps(15_000);
        // Live stream stalling at live edge -> rescues promptly
        policy.evaluate(10_000L, tiers, 1, 58_000L, 60_000L, 400L, true, false, true, 1.0f, true, false, 0, true);
        policy.evaluate(11_000L, tiers, 1, 58_000L, 60_000L, 400L, true, false, true, 1.0f, true, false, 0, true);
        AdaptiveQualityPolicy.Decision liveRescue = policy.evaluate(
                12_000L, tiers, 1, 58_000L, 60_000L, 400L, true, false, true, 1.0f, true, false, 0, true);
        assertEquals(AdaptiveQualityPolicy.Action.STEP_DOWN, liveRescue.action);

        // Live stream with healthy 9s live buffer & 18 Mbps Wi-Fi can step up (uses 8s live floor)
        AdaptiveQualityPolicy liveUpPolicy = new AdaptiveQualityPolicy();
        liveUpPolicy.seedThroughputKbps(18_000);
        AdaptiveQualityPolicy.Decision liveUp = liveUpPolicy.evaluate(
                30_000L, tiers, 3, 51_000L, 60_000L, 9_000L, true, true, false, 1.0f, true, false, 50_000, true);
        assertEquals(AdaptiveQualityPolicy.Action.STEP_UP, liveUp.action);
    }

    @Test
    public void initialSwitchNeverInterruptsHealthy1080pStartup() {
        List<AdaptiveQualityPolicy.Tier> tiers = sampleTiers();
        AdaptiveQualityPolicy policy = new AdaptiveQualityPolicy();
        // Suppose Android reports a conservative cellular link guess -> decideInitialTier suggests 480p
        AdaptiveQualityPolicy.Decision dropTo480 = policy.decideInitialTier(0L, tiers, 1, false, true, 3_000);
        assertEquals(AdaptiveQualityPolicy.Action.STEP_DOWN, dropTo480.action);

        // If 1080p60 is ALREADY playing smoothly or has >= 2s RAM buffer, NEVER flush decoder at startup!
        assertTrue(!AdaptiveQualityPolicy.shouldApplyInitialSwitch(tiers.get(1), dropTo480, true, 1_500L));
        assertTrue(!AdaptiveQualityPolicy.shouldApplyInitialSwitch(tiers.get(1), dropTo480, false, 3_500L));

        // If genuinely stalling at startup (< 2s RAM buffer and not playing), allow immediate rescue!
        assertTrue(AdaptiveQualityPolicy.shouldApplyInitialSwitch(tiers.get(1), dropTo480, false, 800L));

        // If a 4K/1440p track (> 1080p Auto cap) slipped in, still enforce the 1080p cap immediately!
        AdaptiveQualityPolicy.Decision cap4k = policy.decideInitialTier(0L, tiers, 0, true, false, 40_000);
        assertTrue(AdaptiveQualityPolicy.shouldApplyInitialSwitch(tiers.get(0), cap4k, true, 5_000L));
    }

    @Test
    public void fullyBufferedShortMusicVideoNeverWipesFlashCacheOrUnitSwitchCliffs() {
        List<AdaptiveQualityPolicy.Tier> tiers = sampleTiers();
        AdaptiveQualityPolicy policy = new AdaptiveQualityPolicy();
        policy.seedThroughputKbps(20_000); // fast Wi-Fi

        // 3-minute music video (180s) currently at 720p (index 3) with 100% buffered on Flash (160s ahead)!
        // Rule C MUST NOT fire STEP_UP to 1080p mid-song (which flushes ExoPlayer & wipes 100% Flash cache!).
        AdaptiveQualityPolicy.Decision noUp = policy.evaluate(
                30_000L, tiers, 3, 20_000L, 180_000L, 16_000L, 160_000L,
                true, true, false, 1.0f, true, false, 50_000, false);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, noUp.action);

        // Brief 1-2s buffering blip where RAM dips to 2s while 158s remain on Flash:
        // Must NOT trigger Rule B low_buf cliff or immediate Rule A step-down!
        AdaptiveQualityPolicy.Decision blip1 = policy.evaluate(
                31_000L, tiers, 1, 21_000L, 180_000L, 2_000L, 159_000L,
                true, false, true, 1.0f, true, false, 50_000, false);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, blip1.action);

        AdaptiveQualityPolicy.Decision blip2 = policy.evaluate(
                33_000L, tiers, 1, 21_000L, 180_000L, 2_000L, 159_000L,
                true, false, true, 1.0f, true, false, 50_000, false);
        assertEquals(AdaptiveQualityPolicy.Action.KEEP, blip2.action);
    }
}
