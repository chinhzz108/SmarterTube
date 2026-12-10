package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

/**
 * Pure rotation & layout policy for the phone player (Portrait <-> Landscape <-> Upright Fullscreen).
 *
 * Isolates the exact geometry calculations that must stay invariant across orientation changes:
 * - TextureView surface layout params (prevents stale pixel lock from SurfacePlaybackFragment)
 * - Root portrait safe padding vs edge-to-edge fullscreen (prevents double status bar / clipped nav)
 * - Cutout inset orientation sanitization (prevents stale portrait top cutout creating landscape top gaps)
 * - DisplayMetrics orientation sync (prevents MotherActivity.initDpi() swapping widthPixels/heightPixels)
 */
final class PlayerRotationPolicy {
    /** Sentinel matching ViewGroup.LayoutParams.MATCH_PARENT (-1). */
    static final int MATCH_PARENT = -1;

    private PlayerRotationPolicy() {
    }

    /**
     * Target {width, height} for the video SurfaceView/TextureView inside AspectRatioFrameLayout.
     *
     * At 0/180 degrees (normal playback), MATCH_PARENT lets AspectRatioFrameLayout drive the exact
     * size in both FIT and ZOOM (Fill screen) modes across every rotation without getting frozen at
     * the previous orientation's pixel dimensions. At 90/270 degrees (manual video rotation), compute
     * the rotated pixel bounds matching upstream's scaleIfNeeded() formula.
     */
    static int[] resolveSurfaceLayout(int containerWidth, int containerHeight, float rotationDegrees) {
        float normalized = ((rotationDegrees % 360f) + 360f) % 360f;
        boolean sideways = Math.abs(normalized - 90f) < 1f || Math.abs(normalized - 270f) < 1f;
        if (!sideways) {
            return new int[]{MATCH_PARENT, MATCH_PARENT};
        }
        if (containerWidth <= 0 || containerHeight <= 0) {
            return new int[]{MATCH_PARENT, MATCH_PARENT};
        }
        float ratio = containerWidth / (float) containerHeight;
        if (containerWidth >= containerHeight) {
            int width = containerHeight;
            int height = Math.max(1, Math.round(containerHeight / ratio));
            return new int[]{width, height};
        } else {
            // Portrait container rotated 90/270 degrees: rotated visual width equals layout height,
            // so cap layout height to containerWidth and preserve aspect ratio.
            int width = Math.max(1, Math.round(containerWidth * ratio));
            int height = containerWidth;
            return new int[]{width, height};
        }
    }

    /**
     * Computes {left, top, right, bottom} padding in pixels for mobile_playback_root.
     *
     * - Fullscreen (landscape or upright fullscreen): always 0 on all edges for true edge-to-edge video.
     * - Portrait with edge-to-edge decor (API 30+ where setDecorFitsSystemWindows stays false across
     *   all orientations): pad directly by system bars + top cutout so rotating Landscape -> Portrait
     *   never races against DecorView relayout or loc[1].
     * - Portrait legacy fallback (API < 30): subtract rootTopInWindow to avoid double status padding.
     */
    static int[] resolveRootPadding(boolean fullscreen,
                                    boolean edgeToEdgeDecor,
                                    int sysLeft,
                                    int sysTop,
                                    int sysRight,
                                    int sysBottom,
                                    int cutoutTop,
                                    int rootTopInWindow,
                                    int rootHeight,
                                    int decorHeight) {
        if (fullscreen) {
            return new int[]{0, 0, 0, 0};
        }
        int safeSysLeft = Math.max(0, sysLeft);
        int safeSysTop = Math.max(0, sysTop);
        int safeSysRight = Math.max(0, sysRight);
        int safeSysBottom = Math.max(0, sysBottom);
        int topNeed = Math.max(safeSysTop, Math.max(0, cutoutTop));

        if (edgeToEdgeDecor) {
            return new int[]{safeSysLeft, topNeed, safeSysRight, safeSysBottom};
        }

        int top = Math.max(0, topNeed - Math.max(0, rootTopInWindow));
        int bottom = 0;
        if (decorHeight > 0 && rootHeight > 0) {
            int rootBottomInWindow = Math.max(0, rootTopInWindow) + rootHeight;
            int alreadyCleared = decorHeight - rootBottomInWindow;
            if (alreadyCleared < safeSysBottom) {
                bottom = Math.max(0, safeSysBottom - Math.max(0, alreadyCleared));
            }
        }
        return new int[]{0, top, 0, bottom};
    }

    /**
     * Guards ModernPlayerChrome against stale DisplayCutout insets from the previous orientation
     * during the brief frame between onConfigurationChanged() and the fresh WindowInsets dispatch.
     *
     * Returns {left, top, right, bottom} cutout safe insets aligned to the target orientation.
     */
    static int[] sanitizeCutoutForOrientation(boolean landscape,
                                              int rootWidth,
                                              int rootHeight,
                                              int cutoutLeft,
                                              int cutoutTop,
                                              int cutoutRight,
                                              int cutoutBottom) {
        int l = Math.max(0, cutoutLeft);
        int t = Math.max(0, cutoutTop);
        int r = Math.max(0, cutoutRight);
        int b = Math.max(0, cutoutBottom);

        if (rootWidth > 0 && rootHeight > 0) {
            boolean rootMatchesLandscape = rootWidth > rootHeight;
            if (landscape && !rootMatchesLandscape) {
                // Target is landscape, but root & insets are still from portrait (top camera cutout):
                // project top cutout symmetrically to sides so top bar never jumps down 138px!
                int side = Math.max(t, Math.max(l, r));
                return new int[]{side, 0, side, 0};
            }
            if (!landscape && rootMatchesLandscape) {
                // Target is portrait, but root & insets are still from landscape (side camera cutout).
                int top = Math.max(t, Math.max(l, r));
                return new int[]{0, top, 0, 0};
            }
        } else if (landscape && t > 0 && l == 0 && r == 0) {
            // Before first layout: portrait cutout leaked into landscape.
            return new int[]{t, 0, t, 0};
        }
        return new int[]{l, t, r, b};
    }

    /**
     * Ensures DisplayMetrics widthPixels/heightPixels match the actual target orientation
     * (countering MotherActivity.initDpi()'s cached first-orientation metrics copy).
     */
    static int[] syncMetricsDimensions(boolean landscape, int widthPx, int heightPx) {
        int longSide = Math.max(widthPx, heightPx);
        int shortSide = Math.min(widthPx, heightPx);
        if (longSide <= 0 || shortSide <= 0) {
            return new int[]{widthPx, heightPx};
        }
        return landscape ? new int[]{longSide, shortSide} : new int[]{shortSide, longSide};
    }
}
