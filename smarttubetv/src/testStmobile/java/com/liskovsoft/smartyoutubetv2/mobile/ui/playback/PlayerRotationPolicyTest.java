package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;

public class PlayerRotationPolicyTest {

    @Test
    public void surfaceLayout_normalZeroAnd180_usesMatchParentToPreventStalePixelFreeze() {
        assertArrayEquals(new int[]{-1, -1}, PlayerRotationPolicy.resolveSurfaceLayout(2204, 1240, 0f));
        assertArrayEquals(new int[]{-1, -1}, PlayerRotationPolicy.resolveSurfaceLayout(1240, 698, 0f));
        assertArrayEquals(new int[]{-1, -1}, PlayerRotationPolicy.resolveSurfaceLayout(2772, 1559, 180f));
        assertArrayEquals(new int[]{-1, -1}, PlayerRotationPolicy.resolveSurfaceLayout(0, 0, 0f));
    }

    @Test
    public void surfaceLayout_sideways90Or270_computesRotatedBounds() {
        int[] rotated = PlayerRotationPolicy.resolveSurfaceLayout(1920, 1080, 90f);
        assertArrayEquals(new int[]{1080, 608}, rotated);

        int[] rotatedNeg = PlayerRotationPolicy.resolveSurfaceLayout(1920, 1080, -90f);
        assertArrayEquals(new int[]{1080, 608}, rotatedNeg);

        // Portrait container rotated 90 degrees must stay inside containerWidth without overflowing
        int[] rotatedPortrait = PlayerRotationPolicy.resolveSurfaceLayout(1080, 1920, 90f);
        assertArrayEquals(new int[]{608, 1080}, rotatedPortrait);
    }

    @Test
    public void rootPadding_fullscreenAlwaysZero() {
        assertArrayEquals(new int[]{0, 0, 0, 0},
                PlayerRotationPolicy.resolveRootPadding(true, true, 0, 138, 0, 56, 138, 0, 1240, 1240));
        assertArrayEquals(new int[]{0, 0, 0, 0},
                PlayerRotationPolicy.resolveRootPadding(true, false, 0, 138, 0, 56, 138, 0, 1240, 1240));
    }

    @Test
    public void rootPadding_portraitEdgeToEdge_appliesExactStatusAndNavInsets() {
        // RMX3700 portrait: 138px status/cutout top, 56px gesture nav bottom
        assertArrayEquals(new int[]{0, 138, 0, 56},
                PlayerRotationPolicy.resolveRootPadding(false, true, 0, 138, 0, 56, 138, 0, 2772, 2772));
        // Even if cutout is taller than status bar, top uses max(sysTop, cutoutTop)
        assertArrayEquals(new int[]{0, 150, 0, 147},
                PlayerRotationPolicy.resolveRootPadding(false, true, 0, 110, 0, 147, 150, 0, 2772, 2772));
    }

    @Test
    public void rootPadding_portraitLegacyDecor_subtractsWindowOffset() {
        // Already inset by DecorView at loc[1] = 138 and bottom nav already cleared (decorH - rootBottom = 56)
        assertArrayEquals(new int[]{0, 0, 0, 0},
                PlayerRotationPolicy.resolveRootPadding(false, false, 0, 138, 0, 56, 138, 138, 2578, 2772));
        // Legacy window not inset at all (loc[1] = 0, full height 2772)
        assertArrayEquals(new int[]{0, 138, 0, 56},
                PlayerRotationPolicy.resolveRootPadding(false, false, 0, 138, 0, 56, 138, 0, 2772, 2772));
    }

    @Test
    public void sanitizeCutout_stalePortraitTopInLandscape_projectsToSidesWithoutTopJump() {
        // Immediately on Portrait -> Landscape before relayout finishes (root still 1240x2772)
        assertArrayEquals(new int[]{138, 0, 138, 0},
                PlayerRotationPolicy.sanitizeCutoutForOrientation(true, 1240, 2772, 0, 138, 0, 0));
    }

    @Test
    public void sanitizeCutout_settledLandscape_preservesActualSideCutout() {
        // After Landscape relayout completes (root 2772x1240, cutout on left 138px)
        assertArrayEquals(new int[]{138, 0, 0, 0},
                PlayerRotationPolicy.sanitizeCutoutForOrientation(true, 2772, 1240, 138, 0, 0, 0));
        // Reverse landscape (cutout on right 138px)
        assertArrayEquals(new int[]{0, 0, 138, 0},
                PlayerRotationPolicy.sanitizeCutoutForOrientation(true, 2772, 1240, 0, 0, 138, 0));
    }

    @Test
    public void sanitizeCutout_staleLandscapeSideInPortrait_projectsToTop() {
        // Immediately on Landscape -> Portrait before relayout finishes (root still 2772x1240)
        assertArrayEquals(new int[]{0, 138, 0, 0},
                PlayerRotationPolicy.sanitizeCutoutForOrientation(false, 2772, 1240, 138, 0, 0, 0));
    }

    @Test
    public void syncMetricsDimensions_alignsWidthAndHeightToTargetOrientation() {
        assertArrayEquals(new int[]{2772, 1240},
                PlayerRotationPolicy.syncMetricsDimensions(true, 1240, 2772));
        assertArrayEquals(new int[]{1240, 2772},
                PlayerRotationPolicy.syncMetricsDimensions(false, 2772, 1240));
    }
}
