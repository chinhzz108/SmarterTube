package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SwipePhysicsPolicyTest {
    private static final float DENSITY = 3.0f; // typical 1080p phone (xxhdpi)
    private static final int PAGE_HEIGHT = 2000;

    @Test
    public void shortsQuickFlickAdvancesEvenWhenShortDistance() {
        // Only 80px (~26dp) dragged up, but fast upward flick velocity -> commits NEXT.
        int res = SwipePhysicsPolicy.decideVerticalPage(-80f, -2000f, PAGE_HEIGHT, DENSITY, true, true);
        assertEquals(SwipePhysicsPolicy.PAGE_NEXT, res);
    }

    @Test
    public void shortsQuickFlickDownReturnsPrev() {
        int res = SwipePhysicsPolicy.decideVerticalPage(80f, 2000f, PAGE_HEIGHT, DENSITY, true, true);
        assertEquals(SwipePhysicsPolicy.PAGE_PREV, res);
    }

    @Test
    public void shortsRespectsMissingPrevBoundary() {
        // Swiping down on first Short (hasPrev=false) stays put.
        int res = SwipePhysicsPolicy.decideVerticalPage(500f, 2500f, PAGE_HEIGHT, DENSITY, false, true);
        assertEquals(SwipePhysicsPolicy.PAGE_STAY, res);
    }

    @Test
    public void shortsSlowDragCommitsPastDistanceThreshold() {
        int res = SwipePhysicsPolicy.decideVerticalPage(-320f, -50f, PAGE_HEIGHT, DENSITY, true, true);
        assertEquals(SwipePhysicsPolicy.PAGE_NEXT, res);
    }

    @Test
    public void shortsTinyAccidentalMoveSnapsBack() {
        int res = SwipePhysicsPolicy.decideVerticalPage(-40f, -100f, PAGE_HEIGHT, DENSITY, true, true);
        assertEquals(SwipePhysicsPolicy.PAGE_STAY, res);
    }

    @Test
    public void portraitVideoDragDownMinimizes() {
        int res = SwipePhysicsPolicy.decidePortraitVideoDrag(280f, 100f, 600, DENSITY);
        assertEquals(SwipePhysicsPolicy.VIDEO_DRAG_MINIMIZE, res);
    }

    @Test
    public void portraitVideoSlowDragWithThumbLiftWobbleStillMinimizes() {
        // User drags down to bottom bar and lifts thumb with tiny negative wobble (-150 px/s).
        int res = SwipePhysicsPolicy.decidePortraitVideoDrag(520f, -150f, 600, DENSITY);
        assertEquals(SwipePhysicsPolicy.VIDEO_DRAG_MINIMIZE, res);
    }

    @Test
    public void portraitVideoStrongUpwardPushCancelsMinimize() {
        // User started dragging down, changed mind, and flicked back up rapidly.
        int res = SwipePhysicsPolicy.decidePortraitVideoDrag(200f, -2400f, 600, DENSITY);
        assertEquals(SwipePhysicsPolicy.VIDEO_DRAG_NONE, res);
    }

    @Test
    public void portraitVideoCasualQuickFlickDownMinimizes() {
        int res = SwipePhysicsPolicy.decidePortraitVideoDrag(60f, 1300f, 600, DENSITY);
        assertEquals(SwipePhysicsPolicy.VIDEO_DRAG_MINIMIZE, res);
    }

    @Test
    public void portraitVideoQuickFlickUpEntersFullscreen() {
        int res = SwipePhysicsPolicy.decidePortraitVideoDrag(-90f, -2100f, 600, DENSITY);
        assertEquals(SwipePhysicsPolicy.VIDEO_DRAG_FULLSCREEN, res);
    }

    @Test
    public void sheetDismissesOnVelocityOrDistance() {
        assertTrue(SwipePhysicsPolicy.shouldDismissSheet(80f, 2200f, 900, DENSITY));
        assertTrue(SwipePhysicsPolicy.shouldDismissSheet(300f, 0f, 900, DENSITY));
        assertFalse(SwipePhysicsPolicy.shouldDismissSheet(40f, 100f, 900, DENSITY));
        assertFalse(SwipePhysicsPolicy.shouldDismissSheet(-120f, -1000f, 900, DENSITY));
    }

    @Test
    public void miniPlayerSwipesExpandAndDismiss() {
        assertEquals(SwipePhysicsPolicy.MINI_EXPAND,
                SwipePhysicsPolicy.decideMiniPlayerGesture(0f, -100f, 0f, -200f, 1080, DENSITY, false));
        assertEquals(SwipePhysicsPolicy.MINI_DISMISS,
                SwipePhysicsPolicy.decideMiniPlayerGesture(340f, 0f, 200f, 0f, 1080, DENSITY, true));
        assertEquals(SwipePhysicsPolicy.MINI_STAY,
                SwipePhysicsPolicy.decideMiniPlayerGesture(60f, 0f, 100f, 0f, 1080, DENSITY, true));
    }

    @Test
    public void drawerSwipeRejectsDiagonalVerticalScroll() {
        assertFalse(SwipePhysicsPolicy.shouldOpenDrawerSwipe(40f, 45f, 24));
        assertTrue(SwipePhysicsPolicy.shouldOpenDrawerSwipe(60f, 20f, 24));
    }
}
