package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.res.Configuration;

import org.junit.Test;

/**
 * Regression tests for Freeform / Gaming Sidebar (e.g. iQOO Z10 Turbo Pro OriginOS) touch bounds
 * and window metrics synchronization.
 */
public class FreeformTouchPolicyTest {

    @Test
    public void containsPointHandlesEdgesOutsideAndZeroSizedViews() {
        assertTrue(FreeformTouchPolicy.containsPoint(100, 200, 80, 40, 100f, 200f));
        assertTrue(FreeformTouchPolicy.containsPoint(100, 200, 80, 40, 180f, 240f));
        assertTrue(FreeformTouchPolicy.containsPoint(100, 200, 80, 40, 140f, 220f));
        assertFalse(FreeformTouchPolicy.containsPoint(100, 200, 80, 40, 99.9f, 220f));
        assertFalse(FreeformTouchPolicy.containsPoint(100, 200, 80, 40, 180.1f, 220f));
        assertFalse(FreeformTouchPolicy.containsPoint(100, 200, 80, 40, 140f, 199.9f));
        assertFalse(FreeformTouchPolicy.containsPoint(100, 200, 80, 40, 140f, 240.1f));
        assertFalse(FreeformTouchPolicy.containsPoint(0, 0, 0, 40, 0f, 10f));
        assertFalse(FreeformTouchPolicy.containsPoint(0, 0, 40, 0, 10f, 0f));
    }

    @Test
    public void resolveWindowDimensionsPrefersBoundsAndNeverLeaksFullScreenCache() {
        // Explicit API 30+ WindowMetrics bounds override stale 2800x1260 landscape game cache.
        assertArrayEquals(new int[] { 540, 1080 },
                FreeformTouchPolicy.resolveWindowDimensions(540, 1080, 360, 720, 3.0f, 2800, 1260));

        // Pre-API 30 falls back to config screenWidthDp/HeightDp * density instead of stale 2800x1260.
        assertArrayEquals(new int[] { 720, 1440 },
                FreeformTouchPolicy.resolveWindowDimensions(0, 0, 360, 720, 2.0f, 2800, 1260));

        // Only falls back to existing metrics when neither bounds nor config dp are available.
        assertArrayEquals(new int[] { 1260, 2800 },
                FreeformTouchPolicy.resolveWindowDimensions(0, 0, 0, 0, 3.0f, 1260, 2800));
    }

    @Test
    public void resolveWindowDensityUsesConfigDpiInMultiWindowAndSystemDensityFullscreen() {
        // Multi-window with dedicated OEM floating DPI (320dpi = 2.0x) and 1.1x fontScale.
        float[] mw = FreeformTouchPolicy.resolveWindowDensity(true, 320, 1.1f, 3.0f, 3.0f, 480);
        assertEquals(2.0f, mw[0], 0.001f);
        assertEquals(2.2f, mw[1], 0.001f);
        assertEquals(320f, mw[2], 0.001f);

        // Multi-window without config DPI falls back to real system density.
        float[] mwFallback = FreeformTouchPolicy.resolveWindowDensity(true, 0, 1.0f, 3.0f, 3.3f, 480);
        assertEquals(3.0f, mwFallback[0], 0.001f);
        assertEquals(3.3f, mwFallback[1], 0.001f);
        assertEquals(480f, mwFallback[2], 0.001f);

        // Fullscreen uses real system density (never TV-scaled cache).
        float[] fs = FreeformTouchPolicy.resolveWindowDensity(false, 320, 1.0f, 3.0f, 3.0f, 480);
        assertEquals(3.0f, fs[0], 0.001f);
        assertEquals(3.0f, fs[1], 0.001f);
        assertEquals(480f, fs[2], 0.001f);
    }

    @Test
    public void isLandscapeWindowUsesActualAspectRatioInMultiWindow() {
        // Tall floating window hovering over a landscape game -> portrait strip layout.
        assertFalse(FreeformTouchPolicy.isLandscapeWindow(
                true, 540, 1080, Configuration.ORIENTATION_LANDSCAPE));

        // Wide floating window -> landscape layout.
        assertTrue(FreeformTouchPolicy.isLandscapeWindow(
                true, 1080, 540, Configuration.ORIENTATION_PORTRAIT));

        // Square or unknown bounds fall back to configuration orientation.
        assertTrue(FreeformTouchPolicy.isLandscapeWindow(
                true, 600, 600, Configuration.ORIENTATION_LANDSCAPE));
        assertFalse(FreeformTouchPolicy.isLandscapeWindow(
                true, 0, 0, Configuration.ORIENTATION_PORTRAIT));

        // Fullscreen follows configuration orientation directly.
        assertTrue(FreeformTouchPolicy.isLandscapeWindow(
                false, 1260, 2800, Configuration.ORIENTATION_LANDSCAPE));
        assertFalse(FreeformTouchPolicy.isLandscapeWindow(
                false, 2800, 1260, Configuration.ORIENTATION_PORTRAIT));
    }
}
