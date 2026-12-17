package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.annotation.Nullable;

/**
 * Adds interactive finger-tracking swipe-down-to-dismiss to any bottom-sheet card.
 * Tracks raw screen coordinates so it works smoothly even while translating the sheet itself,
 * checks whether an optional scrollable child is at the top before taking over, applies soft
 * rubber-band resistance on upward pulls, and uses velocity-aware settle animations.
 */
public final class SheetDragDismissHelper {
    public interface ScrollCheck {
        boolean canScrollUp();
    }

    private final View mSheet;
    @Nullable
    private final View mScrim;
    @Nullable
    private final ScrollCheck mScrollCheck;
    private final Runnable mOnDismiss;
    private final int mTouchSlop;
    private final float mDensity;
    // True when driven from activity-level dispatchTouchEvent (window-local DecorView coords,
    // invariant to OEM freeform scale factors); false when attached directly to a translating view.
    private final boolean mUseWindowCoords;

    private VelocityTracker mVelocity;
    private float mDownRawX;
    private float mDownRawY;
    private float mDragOriginRawY;
    private boolean mTracking;
    private boolean mDragging;

    private SheetDragDismissHelper(View sheet, @Nullable View scrim,
                                   @Nullable ScrollCheck scrollCheck, Runnable onDismiss,
                                   boolean useWindowCoords) {
        mSheet = sheet;
        mScrim = scrim;
        mScrollCheck = scrollCheck;
        mOnDismiss = onDismiss;
        mUseWindowCoords = useWindowCoords;
        mTouchSlop = ViewConfiguration.get(sheet.getContext()).getScaledTouchSlop();
        mDensity = sheet.getResources().getDisplayMetrics().density;
    }

    /** Attach directly to a drag handle or header view (always draggable). */
    public static SheetDragDismissHelper attachHandle(View handle, View sheet,
                                                      @Nullable View scrim, Runnable onDismiss) {
        SheetDragDismissHelper helper = new SheetDragDismissHelper(sheet, scrim, null, onDismiss, false);
        handle.setOnTouchListener((v, event) -> helper.onTouchEvent(event, true, !v.isClickable()));
        return helper;
    }

    /** Create a helper driven externally (e.g. from activity/chrome touch interception). */
    public static SheetDragDismissHelper create(View sheet, @Nullable View scrim,
                                                @Nullable ScrollCheck scrollCheck, Runnable onDismiss) {
        return new SheetDragDismissHelper(sheet, scrim, scrollCheck, onDismiss, true);
    }

    private float coordX(MotionEvent event) {
        return mUseWindowCoords ? event.getX() : event.getRawX();
    }

    private float coordY(MotionEvent event) {
        return mUseWindowCoords ? event.getY() : event.getRawY();
    }

    public boolean isDragging() {
        return mDragging;
    }

    /** Cancels any active drag tracking and recycles VelocityTracker cleanly. */
    public void cancel() {
        mTracking = false;
        mDragging = false;
        resetTracker();
    }

    /**
     * Feed a touch event starting on the sheet.
     *
     * @param forceDraggable true when touch started on the drag handle/title (skip scroll check)
     * @return true if this helper consumed the event as a sheet drag
     */
    public boolean onTouchEvent(MotionEvent event, boolean forceDraggable) {
        return onTouchEvent(event, forceDraggable, false);
    }

    private boolean onTouchEvent(MotionEvent event, boolean forceDraggable, boolean consumeDown) {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                resetTracker();
                mVelocity = VelocityTracker.obtain();
                addRawMovement(event);
                mDownRawX = coordX(event);
                mDownRawY = coordY(event);
                mTracking = true;
                mDragging = false;
                return consumeDown;

            case MotionEvent.ACTION_MOVE: {
                if (!mTracking) {
                    return false;
                }
                addRawMovement(event);
                float dx = coordX(event) - mDownRawX;
                float dy = coordY(event) - mDownRawY;
                if (!mDragging) {
                    if (Math.abs(dy) < mTouchSlop && Math.abs(dx) < mTouchSlop) {
                        return false;
                    }
                    if (Math.abs(dx) > Math.abs(dy)) {
                        // Horizontal gesture inside sheet — stop tracking.
                        mTracking = false;
                        return false;
                    }
                    if (dy > mTouchSlop && (forceDraggable || mScrollCheck == null || !mScrollCheck.canScrollUp())) {
                        mDragging = true;
                        mDragOriginRawY = coordY(event);
                        mSheet.animate().cancel();
                        if (mScrim != null) {
                            mScrim.animate().cancel();
                        }
                    } else if (dy < -mTouchSlop && forceDraggable) {
                        // Gentle rubber-band when pulling handle upward.
                        mDragging = true;
                        mDragOriginRawY = coordY(event);
                        mSheet.animate().cancel();
                    } else if (dy < -mTouchSlop) {
                        mTracking = false;
                        return false;
                    }
                }
                if (mDragging) {
                    float dragY = coordY(event) - mDragOriginRawY;
                    float visualY = dragY >= 0f
                            ? dragY
                            : KakashiMotion.applyRubberBand(dragY, 44f * mDensity);
                    mSheet.setTranslationY(visualY);
                    updateScrimAlpha(visualY);
                    return true;
                }
                return false;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!mDragging) {
                    mTracking = false;
                    resetTracker();
                    return false;
                }
                float dragY = mSheet.getTranslationY();
                float vy = 0f;
                if (mVelocity != null) {
                    addRawMovement(event);
                    mVelocity.computeCurrentVelocity(1000);
                    vy = mVelocity.getYVelocity();
                }
                mTracking = false;
                mDragging = false;
                resetTracker();

                int h = Math.max(mSheet.getHeight(), 1);
                if (action == MotionEvent.ACTION_UP
                        && SwipePhysicsPolicy.shouldDismissSheet(dragY, vy, h, mDensity)) {
                    KakashiMotion.hapticTick(mSheet);
                    long dur = KakashiMotion.computeFlingDurationMs(h - dragY, vy, 120, 220);
                    if (mScrim != null) {
                        mScrim.animate().alpha(0f).setDuration(dur).start();
                    }
                    mSheet.animate()
                            .translationY(h)
                            .setDuration(dur)
                            .setInterpolator(KakashiMotion.DECEL_QUINT)
                            .withEndAction(() -> {
                                mSheet.setTranslationY(0f);
                                if (mScrim != null) {
                                    mScrim.setAlpha(1f);
                                }
                                mOnDismiss.run();
                            })
                            .start();
                } else {
                    long dur = KakashiMotion.computeFlingDurationMs(Math.abs(dragY), vy, 140, 240);
                    mSheet.animate()
                            .translationY(0f)
                            .setDuration(dur)
                            .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                            .start();
                    if (mScrim != null) {
                        mScrim.animate().alpha(1f).setDuration(dur).start();
                    }
                }
                return true;
            }

            default:
                return false;
        }
    }

    private void addRawMovement(MotionEvent event) {
        if (mVelocity == null) {
            return;
        }
        MotionEvent copy = MotionEvent.obtain(event);
        copy.setLocation(coordX(event), coordY(event));
        mVelocity.addMovement(copy);
        copy.recycle();
    }

    private void updateScrimAlpha(float visualY) {
        if (mScrim == null) {
            return;
        }
        int h = Math.max(mSheet.getHeight(), 1);
        float progress = Math.max(0f, Math.min(1f, visualY / h));
        mScrim.setAlpha(1f - progress * 0.75f);
    }

    private void resetTracker() {
        if (mVelocity != null) {
            mVelocity.recycle();
            mVelocity = null;
        }
    }
}
