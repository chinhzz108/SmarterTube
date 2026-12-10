package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Resources;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.liskovsoft.smartyoutubetv2.mobile.ui.base.KakashiMotion;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.util.Locale;

/**
 * Kakashi touch gesture controller for the phone video player:
 * - Vertical swipe on the left half (fullscreen): smooth screen brightness with 12-bit OEM scaling
 * - Vertical swipe on the right half (fullscreen): smooth media volume with percentage HUD
 * - Horizontal swipe anywhere (portrait or fullscreen): smooth scrub-to-seek with delta + time HUD
 * - Center downward swipe (fullscreen): exit back cleanly
 */
final class SwipeGestures {
    /** Re-dispatches an event through the player's normal (non-swipe) touch handling. */
    interface Router {
        boolean route(MotionEvent event);
    }

    /** Playback seek bridge for horizontal swipe-to-seek. */
    interface SeekHost {
        long getPositionMs();
        long getDurationMs();
        void seekTo(long positionMs);
    }

    private static final int IDLE = 0;
    private static final int PENDING = 1;
    private static final int SWIPING_LEVEL = 2;
    private static final int SWIPING_SEEK = 3;
    private static final int SWIPING_EXIT_FS = 4;

    private static final float FULL_RANGE_FRACTION = 0.56f; // 0 -> 100% across comfortable thumb drag
    private static final float MIN_BRIGHTNESS = 0.01f;
    private static final int INDICATOR_HIDE_MS = 850;
    private static final float EXIT_FS_TRIGGER_DP = 52f;

    private final Activity mActivity;
    private final AudioManager mAudio;
    private final View mIndicator;
    private final ImageView mIndicatorIcon;
    private final ProgressBar mIndicatorLevel;
    @Nullable
    private final TextView mIndicatorValue;
    @Nullable
    private final SeekHost mSeekHost;
    private final int mSlop;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mHideIndicator;
    private final int[] mAreaLoc = new int[2];

    private int mState = IDLE;
    private MotionEvent mDown;
    private int mZone = SwipeGesturePolicy.ZONE_CENTER;
    private boolean mVolume;
    private boolean mVolumeAllowed = true;
    private boolean mBrightnessAllowed = true;
    private boolean mHorizontalSeekAllowed = true;
    @Nullable
    private View mAreaView;
    @Nullable
    private Runnable mExitFullscreenAction;
    @Nullable
    private Runnable mOnEngaged;
    private float mStartLevel;
    private float mOriginX;
    private float mOriginY;
    private int mAreaWidth;
    private int mAreaHeight;
    private long mSeekStartMs;
    private long mSeekDurationMs;
    private long mSeekTargetMs;
    private boolean mHitBoundary;

    /** Returns null if the indicator isn't in the player layout. */
    static SwipeGestures create(Activity activity, @Nullable SeekHost seekHost) {
        View indicator = activity.findViewById(R.id.mobile_swipe_indicator);
        return indicator != null ? new SwipeGestures(activity, indicator, seekHost) : null;
    }

    private SwipeGestures(Activity activity, View indicator, @Nullable SeekHost seekHost) {
        mActivity = activity;
        mAudio = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        mIndicator = indicator;
        mIndicatorIcon = indicator.findViewById(R.id.mobile_swipe_indicator_icon);
        mIndicatorLevel = indicator.findViewById(R.id.mobile_swipe_indicator_level);
        mIndicatorValue = indicator.findViewById(R.id.mobile_swipe_indicator_value);
        mSeekHost = seekHost;
        mSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        mHideIndicator = () -> KakashiMotion.fadeOut(mIndicator, View.GONE, 200);
    }

    /** Whether a touch sequence is being held back or swiped. */
    boolean isActive() {
        return mState != IDLE;
    }

    /** A DOWN in the swipe area: hold it briefly until the thumb reveals tap vs swipe direction. */
    boolean start(MotionEvent down,
                  View area,
                  boolean volumeAllowed,
                  boolean brightnessAllowed,
                  boolean horizontalSeekAllowed,
                  @Nullable Runnable exitFullscreenAction,
                  @Nullable Runnable onEngaged) {
        reset();
        mDown = MotionEvent.obtain(down);
        mAreaView = area;
        mAreaWidth = Math.max(area.getWidth(), 1);
        mAreaHeight = Math.max(area.getHeight(), 1);
        area.getLocationOnScreen(mAreaLoc);
        float localX = down.getRawX() - mAreaLoc[0];
        float xFrac = Math.max(0f, Math.min(1f, localX / (float) mAreaWidth));
        mZone = SwipeGesturePolicy.resolveZone(xFrac, exitFullscreenAction != null);
        mVolume = mZone == SwipeGesturePolicy.ZONE_RIGHT;
        mVolumeAllowed = volumeAllowed;
        mBrightnessAllowed = brightnessAllowed;
        mHorizontalSeekAllowed = horizontalSeekAllowed;
        mExitFullscreenAction = exitFullscreenAction;
        mOnEngaged = onEngaged;
        mState = PENDING;
        mHitBoundary = false;
        return true;
    }

    /** The rest of a held or swiping gesture. */
    boolean handle(MotionEvent event, Router router) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE: {
                if (mState == SWIPING_LEVEL) {
                    float delta = (mOriginY - event.getRawY()) / (mAreaHeight * FULL_RANGE_FRACTION);
                    applyLevel(mStartLevel + delta);
                    return true;
                }
                if (mState == SWIPING_SEEK) {
                    applyHorizontalSeek(event.getRawX() - mOriginX);
                    return true;
                }
                if (mState == SWIPING_EXIT_FS) {
                    float dragY = Math.max(0f, event.getRawY() - mOriginY);
                    if (mAreaView != null) {
                        float density = mActivity.getResources().getDisplayMetrics().density;
                        float p = Math.min(1f, dragY / (140f * density));
                        float scale = 1f - 0.07f * p;
                        mAreaView.animate().cancel();
                        mAreaView.setScaleX(scale);
                        mAreaView.setScaleY(scale);
                        mAreaView.setTranslationY(dragY * 0.28f);
                    }
                    return true;
                }
                if (mDown == null) {
                    return false;
                }
                float dx = Math.abs(event.getRawX() - mDown.getRawX());
                float dy = Math.abs(event.getRawY() - mDown.getRawY());
                if (dy > mSlop && dy > dx * 1.15f) {
                    boolean downward = event.getRawY() > mDown.getRawY();
                    if (mZone == SwipeGesturePolicy.ZONE_CENTER) {
                        if (downward && mExitFullscreenAction != null) {
                            engage();
                            mState = SWIPING_EXIT_FS;
                            mOriginY = event.getRawY();
                            return true;
                        }
                        if (mVolumeAllowed || mBrightnessAllowed) {
                            // Even slight vertical drag near dead center when exit isn't triggered falls
                            // gracefully to the closer half instead of dropping dead.
                            float localX = mDown.getRawX() - mAreaLoc[0];
                            mVolume = localX >= mAreaWidth * 0.5f;
                            if ((mVolume && mVolumeAllowed) || (!mVolume && mBrightnessAllowed)) {
                                engageLevel(event);
                                return true;
                            }
                        }
                        return replay(event, router);
                    }
                    if (mZone == SwipeGesturePolicy.ZONE_RIGHT && !mVolumeAllowed) {
                        return replay(event, router);
                    }
                    if (mZone == SwipeGesturePolicy.ZONE_LEFT && !mBrightnessAllowed) {
                        return replay(event, router);
                    }
                    engageLevel(event);
                    return true;
                }
                if (dx > mSlop && dx > dy * 1.15f) {
                    if (mHorizontalSeekAllowed && mSeekHost != null && mSeekHost.getDurationMs() > 0) {
                        engage();
                        mState = SWIPING_SEEK;
                        mOriginX = event.getRawX();
                        mSeekStartMs = mSeekHost.getPositionMs();
                        mSeekDurationMs = mSeekHost.getDurationMs();
                        mSeekTargetMs = mSeekStartMs;
                        applyHorizontalSeek(0f);
                        return true;
                    }
                    return replay(event, router);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (mState == SWIPING_LEVEL) {
                    reset();
                    scheduleHide();
                    return true;
                }
                if (mState == SWIPING_SEEK) {
                    long target = mSeekTargetMs;
                    long start = mSeekStartMs;
                    reset();
                    if (mSeekHost != null && Math.abs(target - start) >= 400L) {
                        KakashiMotion.hapticTick(mIndicator);
                        mSeekHost.seekTo(target);
                    }
                    scheduleHide();
                    return true;
                }
                if (mState == SWIPING_EXIT_FS) {
                    float dragY = event.getRawY() - mOriginY;
                    float density = mActivity.getResources().getDisplayMetrics().density;
                    Runnable action = mExitFullscreenAction;
                    View area = mAreaView;
                    resetAreaTransform(area);
                    reset();
                    if (dragY >= EXIT_FS_TRIGGER_DP * density && action != null) {
                        if (area != null) {
                            KakashiMotion.hapticTick(area);
                        }
                        action.run();
                    }
                    return true;
                }
                return replay(event, router); // tap (or second tap of double-tap)
            case MotionEvent.ACTION_POINTER_DOWN:
                if (mState == PENDING) {
                    return replay(event, router);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancel();
                return true;
            default:
                return true;
        }
    }

    private void engage() {
        if (mOnEngaged != null) {
            mOnEngaged.run();
        }
    }

    private void engageLevel(MotionEvent event) {
        engage();
        mState = SWIPING_LEVEL;
        mOriginY = event.getRawY();
        mStartLevel = currentLevel();
        showLevelIndicator(mStartLevel);
    }

    /** Drop a held or swiping gesture without replaying it (e.g. pinch, 2x hold, or portrait drag took over). */
    void cancel() {
        boolean swiping = mState == SWIPING_LEVEL || mState == SWIPING_SEEK;
        if (mState == SWIPING_EXIT_FS) {
            resetAreaTransform(mAreaView);
        }
        reset();
        if (swiping) {
            scheduleHide();
        }
    }

    /** Clears pending indicator hide callbacks and drops any held gesture on view teardown. */
    void destroy() {
        mHandler.removeCallbacksAndMessages(null);
        mIndicator.animate().cancel();
        reset();
        mAreaView = null;
        mExitFullscreenAction = null;
        mOnEngaged = null;
    }

    private static void resetAreaTransform(@Nullable View area) {
        if (area == null) {
            return;
        }
        area.animate()
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(160)
                .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                .start();
    }

    private void scheduleHide() {
        mHandler.removeCallbacks(mHideIndicator);
        mHandler.postDelayed(mHideIndicator, INDICATOR_HIDE_MS);
    }

    private boolean replay(MotionEvent event, Router router) {
        MotionEvent down = mDown;
        mDown = null;
        mState = IDLE;
        if (down != null) {
            router.route(down);
            down.recycle();
        }
        return router.route(event);
    }

    private void reset() {
        mState = IDLE;
        if (mDown != null) {
            mDown.recycle();
            mDown = null;
        }
    }

    private float currentLevel() {
        if (mVolume) {
            int max = mAudio != null ? mAudio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 0;
            return max > 0 ? Math.max(0f, Math.min(1f, (float) mAudio.getStreamVolume(AudioManager.STREAM_MUSIC) / max)) : 0f;
        }
        float window = mActivity.getWindow().getAttributes().screenBrightness;
        if (window >= 0f && window <= 1f) {
            return window;
        }
        ContentResolver resolver = mActivity.getContentResolver();
        float floatSetting = Settings.System.getFloat(resolver, "screen_brightness_float", -1f);
        int intSetting = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128);
        int maxConfig = readSystemBrightnessMax();
        return SwipeGesturePolicy.normalizeSystemBrightness(floatSetting, intSetting, maxConfig);
    }

    private static int readSystemBrightnessMax() {
        try {
            Resources sys = Resources.getSystem();
            int id = sys.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android");
            if (id != 0) {
                return sys.getInteger(id);
            }
        } catch (Resources.NotFoundException ignored) {
        }
        return 255;
    }

    private void applyLevel(float level) {
        float clamped = Math.max(0f, Math.min(1f, level));
        boolean atEdge = clamped <= 0.001f || clamped >= 0.999f;
        if (atEdge && !mHitBoundary) {
            mHitBoundary = true;
            KakashiMotion.hapticTick(mIndicator);
        } else if (!atEdge) {
            mHitBoundary = false;
        }

        if (mVolume) {
            if (mAudio != null && !(Build.VERSION.SDK_INT >= 21 && mAudio.isVolumeFixed())) {
                int max = mAudio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int index = Math.round(clamped * max);
                if (index != mAudio.getStreamVolume(AudioManager.STREAM_MUSIC)) {
                    mAudio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0);
                }
            }
        } else {
            WindowManager.LayoutParams attrs = mActivity.getWindow().getAttributes();
            attrs.screenBrightness = Math.max(MIN_BRIGHTNESS, clamped);
            mActivity.getWindow().setAttributes(attrs);
        }
        showLevelIndicator(clamped);
    }

    private void applyHorizontalSeek(float dx) {
        long span = SwipeGesturePolicy.computeSeekSpanMs(mSeekDurationMs);
        long deltaMs = span > 0 ? Math.round((dx / (float) mAreaWidth) * span) : 0L;
        mSeekTargetMs = Math.max(0L, Math.min(mSeekDurationMs, mSeekStartMs + deltaMs));
        long appliedDeltaSec = (mSeekTargetMs - mSeekStartMs) / 1000L;

        mHandler.removeCallbacks(mHideIndicator);
        mIndicatorIcon.setVisibility(View.VISIBLE);
        mIndicatorIcon.setImageResource(appliedDeltaSec >= 0
                ? R.drawable.ic_player_skip_next : R.drawable.ic_player_skip_previous);
        mIndicatorIcon.setColorFilter(0xFF38BDF8);
        mIndicatorLevel.setVisibility(View.VISIBLE);
        mIndicatorLevel.setProgress(mSeekDurationMs > 0
                ? (int) (100L * mSeekTargetMs / mSeekDurationMs) : 0);
        if (mIndicatorValue != null) {
            String sign = appliedDeltaSec >= 0 ? "+" : "-";
            long absSec = Math.abs(appliedDeltaSec);
            String deltaLabel = sign + formatTime(absSec * 1000L);
            mIndicatorValue.setText(deltaLabel + "  •  " + formatTime(mSeekTargetMs) + " / " + formatTime(mSeekDurationMs));
            mIndicatorValue.setVisibility(View.VISIBLE);
        }
        revealIndicator();
    }

    private void showLevelIndicator(float level) {
        mHandler.removeCallbacks(mHideIndicator);
        int pct = Math.round(Math.max(0f, Math.min(1f, level)) * 100);
        mIndicatorIcon.setVisibility(View.VISIBLE);
        mIndicatorIcon.clearColorFilter();
        mIndicatorIcon.setImageResource(mVolume ? R.drawable.ic_swipe_volume : R.drawable.ic_swipe_brightness);
        mIndicatorLevel.setVisibility(View.VISIBLE);
        mIndicatorLevel.setProgress(pct);
        if (mIndicatorValue != null) {
            mIndicatorValue.setText(pct + "%");
            mIndicatorValue.setVisibility(View.VISIBLE);
        }
        revealIndicator();
    }

    private void revealIndicator() {
        mIndicator.bringToFront();
        if (mIndicator.getVisibility() != View.VISIBLE) {
            mIndicator.animate().cancel();
            mIndicator.setAlpha(0f);
            mIndicator.setScaleX(0.92f);
            mIndicator.setScaleY(0.92f);
            mIndicator.setVisibility(View.VISIBLE);
            mIndicator.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(140)
                    .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                    .start();
        } else if (mIndicator.getAlpha() < 0.99f) {
            mIndicator.animate().cancel();
            mIndicator.setAlpha(1f);
            mIndicator.setScaleX(1f);
            mIndicator.setScaleY(1f);
        }
    }

    private static String formatTime(long ms) {
        long total = Math.max(0L, ms / 1000L);
        long h = total / 3600L;
        long m = (total % 3600L) / 60L;
        long s = total % 60L;
        return h > 0
                ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
                : String.format(Locale.ROOT, "%d:%02d", m, s);
    }
}
