package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SwipeGesturePolicyTest {
    @Test
    public void leftAndRightHalvesCoverBroadThumbZones() {
        assertEquals(SwipeGesturePolicy.ZONE_LEFT, SwipeGesturePolicy.resolveZone(0.10f, true));
        assertEquals(SwipeGesturePolicy.ZONE_LEFT, SwipeGesturePolicy.resolveZone(0.40f, true));
        assertEquals(SwipeGesturePolicy.ZONE_CENTER, SwipeGesturePolicy.resolveZone(0.50f, true));
        assertEquals(SwipeGesturePolicy.ZONE_RIGHT, SwipeGesturePolicy.resolveZone(0.60f, true));
        assertEquals(SwipeGesturePolicy.ZONE_RIGHT, SwipeGesturePolicy.resolveZone(0.90f, true));

        // When exit-fullscreen isn't offered (e.g. non-fullscreen horizontal-only), split evenly 50/50.
        assertEquals(SwipeGesturePolicy.ZONE_LEFT, SwipeGesturePolicy.resolveZone(0.49f, false));
        assertEquals(SwipeGesturePolicy.ZONE_RIGHT, SwipeGesturePolicy.resolveZone(0.51f, false));
    }

    @Test
    public void normalizesColorOsTwelveBitAndFloatBrightnessCleanly() {
        // Float setting takes precedence when present
        assertEquals(0.42f, SwipeGesturePolicy.normalizeSystemBrightness(0.42f, 2000, 4095), 0.001f);

        // Realme / ColorOS 12-bit integer brightness (e.g. 2048 / 4095 ~= 50%) never exceeds 1.0f
        assertEquals(0.50f, SwipeGesturePolicy.normalizeSystemBrightness(-1f, 2048, 4095), 0.01f);
        // Even if system max config wasn't populated (default 255), auto-scales 2048 against 2047/4095
        float autoScaled = SwipeGesturePolicy.normalizeSystemBrightness(-1f, 1800, 255);
        assertTrue(autoScaled > 0.85f && autoScaled <= 1.0f);

        // Standard 8-bit 0..255
        assertEquals(0.50f, SwipeGesturePolicy.normalizeSystemBrightness(-1f, 128, 255), 0.01f);
        assertEquals(0f, SwipeGesturePolicy.normalizeSystemBrightness(-1f, -5, 255), 0.001f);
    }

    @Test
    public void seekSpanAndProgressiveDeltaAccelerateSmoothly() {
        assertEquals(0L, SwipeGesturePolicy.computeSeekSpanMs(0L));
        assertEquals(18_000L, SwipeGesturePolicy.computeSeekSpanMs(18_000L));
        assertEquals(60_000L, SwipeGesturePolicy.computeSeekSpanMs(70_000L));
        assertEquals(135_000L, SwipeGesturePolicy.computeSeekSpanMs(180_000L));
        assertEquals(240_000L, SwipeGesturePolicy.computeSeekSpanMs(1_800_000L));

        // 24-min anime (1_440_000ms -> span=240_000ms):
        // Small 5% nudge stays precise (~10s)
        long small = SwipeGesturePolicy.computeSeekDeltaMs(50f, 1000, 1_440_000L);
        assertTrue("small nudge should stay fine: " + small, small >= 8_000L && small <= 12_000L);
        // Comfortable 25% thumb swipe covers ~58s (fast, responsive!)
        long comfort = SwipeGesturePolicy.computeSeekDeltaMs(250f, 1000, 1_440_000L);
        assertTrue("25% swipe should jump ~1m: " + comfort, comfort >= 55_000L && comfort <= 62_000L);
        // Half-screen 50% swipe covers ~2m18s (skips OP/ED in one swipe)
        long half = SwipeGesturePolicy.computeSeekDeltaMs(500f, 1000, 1_440_000L);
        assertTrue("50% swipe should jump >2m: " + half, half >= 130_000L && half <= 145_000L);
        // Backward drag is symmetric and negative
        assertEquals(-half, SwipeGesturePolicy.computeSeekDeltaMs(-500f, 1000, 1_440_000L));
        assertEquals(0L, SwipeGesturePolicy.computeSeekDeltaMs(0f, 1000, 1_440_000L));
    }

    @Test
    public void swipeStartsOnEmptyVideoEvenWhenControlsAreVisible() {
        assertTrue(SwipeGesturePolicy.canStartSwipe(false, false, true, false));
        assertFalse(SwipeGesturePolicy.canStartSwipe(false, false, true, true));
        assertFalse(SwipeGesturePolicy.canStartSwipe(true, false, true, false));
        assertFalse(SwipeGesturePolicy.canStartSwipe(false, true, true, false));
        assertFalse(SwipeGesturePolicy.canStartSwipe(false, false, false, false));
    }
}
