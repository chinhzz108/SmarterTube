package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

/**
 * {@link SwipeRefreshLayout} tuned for screens containing horizontal carousels / ViewPagers.
 * Yields immediately when the user's swipe is predominantly horizontal so horizontal shelves and
 * channel tabs never stutter or get cancelled by pull-to-refresh.
 */
public class TouchSmoothSwipeRefreshLayout extends SwipeRefreshLayout {
    private final int mTouchSlop;
    private float mDownX;
    private float mDownY;
    private boolean mDeclinedHorizontal;

    public TouchSmoothSwipeRefreshLayout(@NonNull Context context) {
        this(context, null);
    }

    public TouchSmoothSwipeRefreshLayout(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownX = ev.getX();
                mDownY = ev.getY();
                mDeclinedHorizontal = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (mDeclinedHorizontal) {
                    return false;
                }
                float dx = Math.abs(ev.getX() - mDownX);
                float dy = Math.abs(ev.getY() - mDownY);
                if (dx > mTouchSlop && dx > dy * 0.85f) {
                    mDeclinedHorizontal = true;
                    return false;
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mDeclinedHorizontal = false;
                break;
            default:
                break;
        }
        return super.onInterceptTouchEvent(ev);
    }
}
