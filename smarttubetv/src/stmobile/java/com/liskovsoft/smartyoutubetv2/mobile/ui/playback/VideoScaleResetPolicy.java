package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

/**
 * Pure policy governing per-video screen-scale resets and pinch/fill coordination in the phone
 * player.
 *
 * No matter how the user zooms, fills, stretches, or changes aspect ratio on Video A, switching
 * to Video B must always restore clean default Fit (100%, natural aspect ratio) so every new
 * video opens undistorted and properly centered. Metadata refreshes of the same video keep the
 * user's current zoom intact.
 */
final class VideoScaleResetPolicy {
    private static final float ASPECT_EPSILON = 0.0001f;
    private static final float PINCH_UNFILL_FACTOR = 0.96f;

    private VideoScaleResetPolicy() {
    }

    /** True only when switching to a different non-empty videoId (not a same-video metadata refresh). */
    static boolean shouldResetScaleForVideo(String lastResetVideoId, String newVideoId) {
        if (newVideoId == null || newVideoId.isEmpty()) {
            return false;
        }
        return !newVideoId.equals(lastResetVideoId);
    }

    /** True when PlayerData still holds a persisted non-default resize, percentage zoom, or aspect override. */
    static boolean hasNonDefaultPersistedScale(int resizeMode,
                                               int zoomPercents,
                                               float aspectRatio,
                                               int defaultResizeMode,
                                               float defaultAspectRatio) {
        boolean customResize = resizeMode != defaultResizeMode;
        boolean customZoom = zoomPercents > 0 && zoomPercents != 100;
        boolean customAspect = Math.abs(aspectRatio - defaultAspectRatio) > ASPECT_EPSILON;
        return customResize || customZoom || customAspect;
    }

    /** True when pinching inward while Fill Screen (RESIZE_MODE_ZOOM) is active should snap back to Fit. */
    static boolean shouldUnfillOnPinchIn(boolean fillScreen, float currentScale, float scaleFactor) {
        return fillScreen && currentScale <= 1.01f && scaleFactor < PINCH_UNFILL_FACTOR;
    }
}
