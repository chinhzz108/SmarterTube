package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.liskovsoft.smartyoutubetv2.mobile.ui.base.KakashiMotion;
import com.liskovsoft.smartyoutubetv2.tv.R;

/**
 * Press and hold on the video to play at 2x while held (phone, non-Shorts).
 * Restyled with the Kakashi Chidori HUD pill, smooth spring scale-in, and subtle haptic feedback.
 */
final class HoldSpeed {
    interface Host {
        float getSpeed();
        void setSpeed(float speed);
        /** The hold fired: cancel anything the first touch started. */
        void onHoldStarted(MotionEvent down);
    }

    private final Host mHost;
    private final HoldSpeedPolicy mPolicy = new HoldSpeedPolicy();
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final int mSlop;
    private final int mTimeoutMs;
    private final TextView mIndicator;
    private MotionEvent mDown;
    private boolean mPending;

    private final Runnable mFire = this::fire;

    private void fire() {
        mPending = false;
        if (mDown == null) return;
        float target = mPolicy.begin(mHost.getSpeed());
        if (Float.isNaN(target)) return;
        mHost.setSpeed(target);
        KakashiMotion.hapticTick(mIndicator);
        mIndicator.animate().cancel();
        mIndicator.setAlpha(0f);
        mIndicator.setScaleX(0.86f);
        mIndicator.setScaleY(0.86f);
        mIndicator.setVisibility(View.VISIBLE);
        mIndicator.bringToFront();
        mIndicator.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(150)
                .setInterpolator(KakashiMotion.SOFT_SPRING)
                .start();
        mHost.onHoldStarted(mDown);
    }

    private HoldSpeed(Activity activity, Host host) {
        mHost = host;
        ViewConfiguration vc = ViewConfiguration.get(activity);
        mSlop = vc.getScaledTouchSlop();
        mTimeoutMs = ViewConfiguration.getLongPressTimeout();
        float d = activity.getResources().getDisplayMetrics().density;
        mIndicator = new TextView(activity);
        mIndicator.setText("⚡ 2x");
        mIndicator.setTextColor(0xFF38BDF8);
        mIndicator.setTypeface(null, Typeface.BOLD);
        mIndicator.setTextSize(14);
        mIndicator.setPadding((int) (16 * d), (int) (7 * d), (int) (16 * d), (int) (7 * d));
        mIndicator.setBackgroundResource(R.drawable.bg_kakashi_hud_pill);
        mIndicator.setVisibility(View.GONE);
        mIndicator.setClickable(false);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = (int) (64 * d);
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content != null) {
            content.addView(mIndicator, lp);
        }
    }

    static HoldSpeed create(Activity activity, Host host) {
        return new HoldSpeed(activity, host);
    }

    boolean isHolding() {
        return mPolicy.isHolding();
    }

    boolean handle(MotionEvent e, boolean canStart) {
        int action = e.getActionMasked();
        if (mPolicy.isHolding()) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                release();
            }
            return true;
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                cancelPending();
                if (canStart) {
                    mDown = MotionEvent.obtain(e);
                    mPending = true;
                    mHandler.postDelayed(mFire, mTimeoutMs);
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (mPending && mDown != null && HoldSpeedPolicy.movedTooFar(
                        e.getX() - mDown.getX(), e.getY() - mDown.getY(), mSlop)) {
                    cancelPending();
                }
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                cancelPending();
                break;
            default:
                break;
        }
        return false;
    }

    /** Restores the previous speed and fades out the indicator; safe to call any time. */
    void release() {
        cancelPending();
        float restore = mPolicy.end();
        if (!Float.isNaN(restore)) {
            mHost.setSpeed(restore);
        }
        KakashiMotion.fadeOut(mIndicator, View.GONE, 140);
    }

    /** Removes indicator and clears any pending long-press callbacks on fragment teardown. */
    void destroy() {
        release();
        mHandler.removeCallbacksAndMessages(null);
        mIndicator.animate().cancel();
        if (mIndicator.getParent() instanceof ViewGroup) {
            ((ViewGroup) mIndicator.getParent()).removeView(mIndicator);
        }
    }

    private void cancelPending() {
        mHandler.removeCallbacks(mFire);
        mPending = false;
        if (mDown != null) {
            mDown.recycle();
            mDown = null;
        }
    }
}
