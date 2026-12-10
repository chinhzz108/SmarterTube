package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;

/**
 * Horizontal {@link LinearLayout} used for the Kakashi bottom navigation bar that cleanly
 * intercepts horizontal swipes even when child tab views have {@code OnClickListener}s, while
 * letting ordinary taps pass straight through to the child tabs.
 */
public class SwipeInterceptLinearLayout extends LinearLayout {
    public interface OnHorizontalSwipeListener {
        /** @param delta +1 when swiping left (next tab), -1 when swiping right (previous tab). */
        void onHorizontalSwipe(int delta);
    }

    private final int mTouchSlop;
    private float mDownX;
    private float mDownY;
    private boolean mSwiped;
    @Nullable
    private OnHorizontalSwipeListener mSwipeListener;

    public SwipeInterceptLinearLayout(Context context) {
        this(context, null);
    }

    public SwipeInterceptLinearLayout(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public SwipeInterceptLinearLayout(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    public void setOnHorizontalSwipeListener(@Nullable OnHorizontalSwipeListener listener) {
        mSwipeListener = listener;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (mSwipeListener == null) {
            return super.onInterceptTouchEvent(ev);
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownX = ev.getX();
                mDownY = ev.getY();
                mSwiped = false;
                return false;
            case MotionEvent.ACTION_MOVE: {
                float dx = ev.getX() - mDownX;
                float dy = ev.getY() - mDownY;
                if (!mSwiped && Math.abs(dx) > mTouchSlop * 2.5f && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                    mSwiped = true;
                    mSwipeListener.onHorizontalSwipe(dx < 0 ? 1 : -1);
                    return true;
                }
                return mSwiped;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mSwiped = false;
                return false;
            default:
                return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mSwipeListener == null) {
            return super.onTouchEvent(event);
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE: {
                float dx = event.getX() - mDownX;
                float dy = event.getY() - mDownY;
                if (!mSwiped && Math.abs(dx) > mTouchSlop * 2.5f && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                    mSwiped = true;
                    mSwipeListener.onHorizontalSwipe(dx < 0 ? 1 : -1);
                }
                return mSwiped || super.onTouchEvent(event);
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                boolean handled = mSwiped;
                mSwiped = false;
                return handled || super.onTouchEvent(event);
            default:
                return super.onTouchEvent(event);
        }
    }
}
