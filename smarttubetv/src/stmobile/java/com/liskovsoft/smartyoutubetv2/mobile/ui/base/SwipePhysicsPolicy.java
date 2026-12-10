package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

/**
 * Pure-Java velocity-and-distance decision rules for touch and swipe gestures across SmarterTube
 * (Shorts vertical pager, portrait player drag-to-minimize / drag-to-fullscreen, bottom sheets,
 * mini-player bar, and Home drawer swipe). Kept Android-free so every edge case is JVM unit tested.
 */
public final class SwipePhysicsPolicy {
    public static final int PAGE_STAY = 0;
    public static final int PAGE_NEXT = 1;
    public static final int PAGE_PREV = -1;

    public static final int VIDEO_DRAG_NONE = 0;
    public static final int VIDEO_DRAG_FULLSCREEN = 1;
    public static final int VIDEO_DRAG_MINIMIZE = 2;

    public static final int MINI_STAY = 0;
    public static final int MINI_EXPAND = 1;
    public static final int MINI_DISMISS = 2;

    private static final float PAGE_DISTANCE_FRACTION = 0.14f;
    private static final float PAGE_FLING_VELOCITY_DP = 520f;
    private static final float PAGE_FLING_MIN_DRAG_DP = 18f;

    private static final float VIDEO_FULLSCREEN_MAX_DP = 68f;
    private static final float VIDEO_MINIMIZE_MAX_DP = 56f;
    private static final float VIDEO_FLING_VELOCITY_DP = 380f;
    private static final float VIDEO_FLING_MIN_DRAG_DP = 14f;
    private static final float VIDEO_CANCEL_UP_FLING_DP = 650f;

    private static final float SHEET_DISMISS_MAX_DP = 96f;
    private static final float SHEET_FLING_VELOCITY_DP = 620f;
    private static final float SHEET_FLING_MIN_DRAG_DP = 18f;

    private static final float MINI_EXPAND_DP = 30f;
    private static final float MINI_FLING_VELOCITY_DP = 500f;
    private static final float MINI_DISMISS_FRACTION = 0.28f;

    private SwipePhysicsPolicy() {}

    /**
     * Decides whether releasing a Shorts vertical swipe commits to the next/previous Short or
     * springs back. Supports both distance drags and quick low-distance thumb flicks.
     *
     * @param dragDy     signed drag delta from drag start (negative = swiped up toward next)
     * @param velocityY  signed vertical velocity in px/sec (negative = flicked up)
     * @param pageHeight height of the Shorts viewport in px
     * @param density    display density (px per dp)
     * @param hasPrev    whether a previous Short exists
     * @param hasNext    whether a next Short exists
     */
    public static int decideVerticalPage(float dragDy, float velocityY, int pageHeight,
                                         float density, boolean hasPrev, boolean hasNext) {
        if (pageHeight <= 0 || density <= 0f) {
            return PAGE_STAY;
        }
        float distThresh = pageHeight * PAGE_DISTANCE_FRACTION;
        float velThresh = PAGE_FLING_VELOCITY_DP * density;
        float minDragForFling = PAGE_FLING_MIN_DRAG_DP * density;

        boolean commitNext = hasNext && (dragDy < -distThresh
                || (velocityY < -velThresh && dragDy < -minDragForFling));
        if (commitNext) {
            return PAGE_NEXT;
        }
        boolean commitPrev = hasPrev && (dragDy > distThresh
                || (velocityY > velThresh && dragDy > minDragForFling));
        if (commitPrev) {
            return PAGE_PREV;
        }
        return PAGE_STAY;
    }

    /**
     * Decides the outcome of an interactive vertical drag on the 16:9 portrait video strip:
     * swipe up enters fullscreen, swipe down minimizes to the mini-player (or closes).
     */
    public static int decidePortraitVideoDrag(float dragDy, float velocityY,
                                              int videoHeight, float density) {
        if (videoHeight <= 0 || density <= 0f) {
            return VIDEO_DRAG_NONE;
        }
        float upThresh = Math.min(videoHeight * 0.22f, VIDEO_FULLSCREEN_MAX_DP * density);
        float downThresh = Math.min(videoHeight * 0.22f, VIDEO_MINIMIZE_MAX_DP * density);
        float velThresh = VIDEO_FLING_VELOCITY_DP * density;
        float minFlingDrag = VIDEO_FLING_MIN_DRAG_DP * density;
        float cancelUpFling = VIDEO_CANCEL_UP_FLING_DP * density;

        if (-dragDy > upThresh || (velocityY < -velThresh && -dragDy > minFlingDrag)) {
            return VIDEO_DRAG_FULLSCREEN;
        }
        // Commit minimize on any deliberate downward drag past threshold (ignoring minor upward
        // thumb-lift wobble unless the user explicitly flicked strongly back upward) or quick flick.
        if ((dragDy > downThresh && velocityY > -cancelUpFling)
                || (velocityY > velThresh && dragDy > minFlingDrag)) {
            return VIDEO_DRAG_MINIMIZE;
        }
        return VIDEO_DRAG_NONE;
    }

    /** Decides whether releasing a downward drag on a bottom sheet should dismiss it. */
    public static boolean shouldDismissSheet(float dragDy, float velocityY,
                                             int sheetHeight, float density) {
        if (dragDy <= 0f || sheetHeight <= 0 || density <= 0f) {
            return false;
        }
        float distThresh = Math.min(sheetHeight * 0.28f, SHEET_DISMISS_MAX_DP * density);
        float velThresh = SHEET_FLING_VELOCITY_DP * density;
        float minFlingDrag = SHEET_FLING_MIN_DRAG_DP * density;
        return dragDy > distThresh || (velocityY > velThresh && dragDy > minFlingDrag);
    }

    /**
     * Decides whether a gesture on the mini-player bar expands it (swipe up), dismisses it
     * (swipe left/right), or springs back.
     */
    public static int decideMiniPlayerGesture(float dx, float dy, float vx, float vy,
                                              int barWidth, float density, boolean horizontalMode) {
        if (barWidth <= 0 || density <= 0f) {
            return MINI_STAY;
        }
        float velThresh = MINI_FLING_VELOCITY_DP * density;
        if (horizontalMode) {
            float dismissDist = barWidth * MINI_DISMISS_FRACTION;
            if (Math.abs(dx) > dismissDist
                    || (Math.abs(vx) > velThresh && Math.abs(dx) > 24f * density)) {
                return MINI_DISMISS;
            }
            return MINI_STAY;
        }
        if (-dy > MINI_EXPAND_DP * density
                || (vy < -velThresh && -dy > 12f * density)) {
            return MINI_EXPAND;
        }
        return MINI_STAY;
    }

    /**
     * Strict angle check for the Home screen right-swipe-to-open-drawer gesture so vertical
     * scrolling never accidentally pops the drawer open.
     */
    public static boolean shouldOpenDrawerSwipe(float dx, float dy, int touchSlop) {
        return dx > touchSlop * 1.35f && dx > Math.abs(dy) * 1.65f;
    }
}
