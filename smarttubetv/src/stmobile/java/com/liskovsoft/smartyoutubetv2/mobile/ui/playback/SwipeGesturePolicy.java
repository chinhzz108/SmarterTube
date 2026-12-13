package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

/**
 * Pure gesture zoning, brightness normalization, and horizontal scrub range rules for the phone
 * player. Kept Android-free so every edge case is unit-tested in isolation.
 */
final class SwipeGesturePolicy {
    static final int ZONE_LEFT = 0;
    static final int ZONE_CENTER = 1;
    static final int ZONE_RIGHT = 2;

    static final long MIN_SEEK_SPAN_MS = 60_000L;
    static final long MAX_SEEK_SPAN_MS = 240_000L;

    private SwipeGesturePolicy() {}

    /**
     * Split the video surface into intuitive left (brightness), center (optional downward exit
     * fullscreen), and right (volume) halves. Almost the entire left/right halves trigger
     * brightness/volume instead of squeezing them into narrow outer 30% strips.
     */
    static int resolveZone(float xFrac, boolean canExitFullscreen) {
        if (canExitFullscreen && xFrac >= 0.44f && xFrac <= 0.56f) {
            return ZONE_CENTER;
        }
        return xFrac < 0.50f ? ZONE_LEFT : ZONE_RIGHT;
    }

    /**
     * Normalize system brightness across standard Android 8-bit (0..255) and OEM high-precision
     * displays (e.g. ColorOS / RealmeUI / MIUI 0..1023, 0..2047, 0..4095, or 0.0..1.0 float).
     */
    static float normalizeSystemBrightness(float floatBrightness, int intBrightness, int maxFromConfig) {
        if (floatBrightness >= 0f && floatBrightness <= 1f) {
            return floatBrightness;
        }
        int clampedRaw = Math.max(0, intBrightness);
        int denom = maxFromConfig > 0 ? maxFromConfig : 255;
        if (clampedRaw > denom) {
            if (clampedRaw <= 1023) {
                denom = 1023;
            } else if (clampedRaw <= 2047) {
                denom = 2047;
            } else if (clampedRaw <= 4095) {
                denom = 4095;
            } else {
                denom = clampedRaw;
            }
        }
        return Math.max(0f, Math.min(1f, clampedRaw / (float) Math.max(denom, 1)));
    }

    /** Compute base horizontal seek span across one full video-width drag. */
    static long computeSeekSpanMs(long durationMs) {
        if (durationMs <= 0L) {
            return 0L;
        }
        long floor = Math.min(durationMs, MIN_SEEK_SPAN_MS);
        return Math.max(floor, Math.min(MAX_SEEK_SPAN_MS, (durationMs * 3L) / 4L));
    }

    /**
     * Progressive horizontal scrub curve: small nudges stay easy to fine-tune while wider swipes
     * accelerate smoothly (~1 min at 25% width, ~2m18s at 50% width, ~6 min at full width on long videos).
     */
    static long computeSeekDeltaMs(float dxPx, int areaWidthPx, long durationMs) {
        long span = computeSeekSpanMs(durationMs);
        if (span <= 0L || areaWidthPx <= 0 || dxPx == 0f) {
            return 0L;
        }
        float frac = dxPx / (float) areaWidthPx;
        float abs = Math.abs(frac);
        float curved = 0.80f * abs + 0.70f * abs * abs;
        long mag = Math.round(curved * span);
        return frac >= 0f ? mag : -mag;
    }

    /** True when the initial touch inside the player surface may start a swipe gesture. */
    static boolean canStartSwipe(boolean isShorts, boolean isInPip, boolean inVideoBounds, boolean hitsControl) {
        return !isShorts && !isInPip && inVideoBounds && !hitsControl;
    }
}
