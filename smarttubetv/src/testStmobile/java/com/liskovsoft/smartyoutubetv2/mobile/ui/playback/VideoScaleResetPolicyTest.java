package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VideoScaleResetPolicyTest {

    @Test
    public void shouldResetScaleForVideo_resetsOnNewVideoButNotSameVideoMetadataRefresh() {
        assertTrue(VideoScaleResetPolicy.shouldResetScaleForVideo(null, "videoA"));
        assertFalse(VideoScaleResetPolicy.shouldResetScaleForVideo("videoA", "videoA"));
        assertTrue(VideoScaleResetPolicy.shouldResetScaleForVideo("videoA", "videoB"));
        assertFalse(VideoScaleResetPolicy.shouldResetScaleForVideo("videoA", null));
        assertFalse(VideoScaleResetPolicy.shouldResetScaleForVideo("videoA", ""));
    }

    @Test
    public void hasNonDefaultPersistedScale_detectsResizeZoomOrAspectOverrides() {
        // Default Fit (0), zoom -1 or 100%, natural aspect (0f)
        assertFalse(VideoScaleResetPolicy.hasNonDefaultPersistedScale(0, -1, 0f, 0, 0f));
        assertFalse(VideoScaleResetPolicy.hasNonDefaultPersistedScale(0, 100, 0f, 0, 0f));
        // Custom resize (e.g. Fill/Zoom = 4, Stretch = 3)
        assertTrue(VideoScaleResetPolicy.hasNonDefaultPersistedScale(4, -1, 0f, 0, 0f));
        assertTrue(VideoScaleResetPolicy.hasNonDefaultPersistedScale(3, -1, 0f, 0, 0f));
        // Custom zoom percents (e.g. 125%, 80%)
        assertTrue(VideoScaleResetPolicy.hasNonDefaultPersistedScale(0, 125, 0f, 0, 0f));
        assertTrue(VideoScaleResetPolicy.hasNonDefaultPersistedScale(0, 80, 0f, 0, 0f));
        // Custom aspect ratio (e.g. 21:9)
        assertTrue(VideoScaleResetPolicy.hasNonDefaultPersistedScale(0, -1, 21f / 9f, 0, 0f));
    }

    @Test
    public void shouldUnfillOnPinchIn_exitsFillScreenOnInwardPinchOnly() {
        assertTrue(VideoScaleResetPolicy.shouldUnfillOnPinchIn(true, 1.0f, 0.90f));
        assertFalse(VideoScaleResetPolicy.shouldUnfillOnPinchIn(true, 1.0f, 0.99f));
        assertFalse(VideoScaleResetPolicy.shouldUnfillOnPinchIn(true, 1.0f, 1.15f));
        // Already zoomed past 1x via pinch: let PinchZoom shrink back to 1x first
        assertFalse(VideoScaleResetPolicy.shouldUnfillOnPinchIn(true, 1.4f, 0.90f));
        assertFalse(VideoScaleResetPolicy.shouldUnfillOnPinchIn(false, 1.0f, 0.85f));
    }
}
