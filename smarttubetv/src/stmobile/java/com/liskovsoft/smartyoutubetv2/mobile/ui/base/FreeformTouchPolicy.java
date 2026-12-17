package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import android.content.res.Configuration;

/**
 * Pure, Android-runtime-free geometry and metrics policy for freeform / Gaming Sidebar
 * floating windows (e.g. vivo OriginOS, MIUI, One UI) and split-screen multi-window.
 *
 * Kept free of framework calls so every edge case is verified in fast JVM unit tests.
 */
public final class FreeformTouchPolicy {
    private static final float BASELINE_DPI = 160f;

    private FreeformTouchPolicy() {
    }

    /** Inclusive bounds check in window-local (unscaled DecorView) coordinates. */
    public static boolean containsPoint(int left, int top, int width, int height, float x, float y) {
        if (width <= 0 || height <= 0) {
            return false;
        }
        return x >= left && x <= left + width && y >= top && y <= top + height;
    }

    /**
     * Resolves {@code [widthPixels, heightPixels]} for the activity window.
     *
     * Prefers explicit window bounds (API 30+ {@code WindowMetrics}) when positive; otherwise
     * derives pixels from {@code configScreenWidthDp/HeightDp} so a cached full-screen
     * {@code DisplayMetrics} (e.g. 2800x1260 captured during a landscape game) can never leak
     * into a small floating window or stick around after expanding back to portrait.
     */
    public static int[] resolveWindowDimensions(
            int boundsWidth,
            int boundsHeight,
            int configWidthDp,
            int configHeightDp,
            float density,
            int fallbackWidth,
            int fallbackHeight) {
        if (boundsWidth > 0 && boundsHeight > 0) {
            return new int[] { boundsWidth, boundsHeight };
        }
        if (density > 0f && configWidthDp > 0 && configHeightDp > 0) {
            return new int[] {
                    Math.max(1, Math.round(configWidthDp * density)),
                    Math.max(1, Math.round(configHeightDp * density))
            };
        }
        return new int[] { Math.max(0, fallbackWidth), Math.max(0, fallbackHeight) };
    }

    /**
     * Resolves {@code [density, scaledDensity, densityDpi]} for a mobile window.
     *
     * In multi-window/freeform, honors {@code configDensityDpi} when valid because OEMs often
     * assign a dedicated virtual DPI to floating windows while preserving user font scale.
     * Outside multi-window (or when {@code configDensityDpi} is unset), falls back to the real
     * system display density rather than {@code MotherActivity}'s TV-scaled cache.
     */
    public static float[] resolveWindowDensity(
            boolean isMultiWindow,
            int configDensityDpi,
            float fontScale,
            float systemDensity,
            float systemScaledDensity,
            int systemDensityDpi) {
        float safeSysDensity = systemDensity > 0f ? systemDensity : 1f;
        float safeSysScaled = systemScaledDensity > 0f ? systemScaledDensity : safeSysDensity;
        int safeSysDpi = systemDensityDpi > 0
                ? systemDensityDpi
                : Math.round(safeSysDensity * BASELINE_DPI);
        if (isMultiWindow && configDensityDpi > 0) {
            float density = configDensityDpi / BASELINE_DPI;
            float scale = fontScale > 0f
                    ? fontScale
                    : (safeSysScaled / safeSysDensity);
            return new float[] { density, density * scale, configDensityDpi };
        }
        return new float[] { safeSysDensity, safeSysScaled, safeSysDpi };
    }

    /**
     * Determines whether a window should use landscape layout.
     *
     * Inside multi-window/freeform, uses the actual window aspect ratio whenever valid so a tall
     * portrait floating window hovering over a landscape game renders the portrait strip layout
     * instead of fullscreen landscape.
     */
    public static boolean isLandscapeWindow(
            boolean isMultiWindow,
            int windowWidth,
            int windowHeight,
            int configOrientation) {
        if (isMultiWindow && windowWidth > 0 && windowHeight > 0 && windowWidth != windowHeight) {
            return windowWidth > windowHeight;
        }
        return configOrientation == Configuration.ORIENTATION_LANDSCAPE;
    }
}
