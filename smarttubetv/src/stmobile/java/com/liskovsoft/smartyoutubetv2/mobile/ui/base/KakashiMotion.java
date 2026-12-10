package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import android.graphics.Outline;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.view.animation.OvershootInterpolator;

import androidx.core.view.animation.PathInterpolatorCompat;

import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

/**
 * Shared Kakashi motion curves, hardware-accelerated rounded clipping, tactile press feedback,
 * and velocity-aware fling helpers for smooth 60/120fps Android touch UX.
 */
public final class KakashiMotion {
    /** Smooth Material emphasized-decelerate curve for sheets, pagers, and transitions. */
    public static final Interpolator SMOOTH_DECEL = PathInterpolatorCompat.create(0.18f, 0.88f, 0.25f, 1.0f);
    /** Crisp settle curve for quick spring-backs and chrome fades. */
    public static final Interpolator FAST_OUT_SLOW_IN = PathInterpolatorCompat.create(0.4f, 0f, 0.2f, 1f);
    /** Gentle deceleration for interactive gesture completion. */
    public static final Interpolator DECEL_QUINT = new DecelerateInterpolator(2.2f);
    /** Subtle spring pop for active nav icons and heart bursts. */
    public static final Interpolator SOFT_SPRING = new OvershootInterpolator(1.35f);

    private KakashiMotion() {}

    /** Clips a view to rounded corners using GPU outline clipping (API 21+, no-op below). */
    public static void clipRounded(View view, float radiusDp) {
        if (view == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return;
        }
        final float radiusPx = radiusDp * view.getResources().getDisplayMetrics().density;
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radiusPx);
            }
        });
        view.setClipToOutline(true);
    }

    /** Subtle scale-down on touch press so cards and pills feel alive under the thumb. */
    public static void attachPressScale(View view) {
        if (view == null) {
            return;
        }
        view.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.animate().cancel();
                    v.animate().scaleX(0.97f).scaleY(0.97f)
                            .setDuration(90)
                            .setInterpolator(FAST_OUT_SLOW_IN)
                            .start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.animate().cancel();
                    v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(150)
                            .setInterpolator(SMOOTH_DECEL)
                            .start();
                    break;
                default:
                    break;
            }
            return false; // never consume: let click/long-click/scroll proceed normally
        });
    }

    /** Gentle tactile feedback on gesture thresholds and tab selections. */
    public static void hapticTick(View view) {
        if (view == null) {
            return;
        }
        int constant = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                ? HapticFeedbackConstants.CLOCK_TICK
                : HapticFeedbackConstants.VIRTUAL_KEY;
        view.performHapticFeedback(constant, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
    }

    /** Fade a view in smoothly without snapping visibility if already visible at full alpha. */
    public static void fadeIn(View view, long durationMs) {
        if (view == null) {
            return;
        }
        // Always cancel any in-flight fadeOut FIRST so its withEndAction cannot hide the view later.
        view.animate().cancel();
        if (view.getVisibility() == View.VISIBLE && view.getAlpha() >= 0.99f) {
            return;
        }
        if (view.getVisibility() != View.VISIBLE) {
            view.setAlpha(0f);
            view.setVisibility(View.VISIBLE);
        }
        view.animate()
                .alpha(1f)
                .setDuration(durationMs)
                .setInterpolator(FAST_OUT_SLOW_IN)
                .setListener(null)
                .start();
    }

    /** Fade a view out smoothly, then set endVisibility (INVISIBLE or GONE). */
    public static void fadeOut(View view, int endVisibility, long durationMs) {
        if (view == null || view.getVisibility() != View.VISIBLE) {
            return;
        }
        view.animate().cancel();
        view.animate()
                .alpha(0f)
                .setDuration(durationMs)
                .setInterpolator(FAST_OUT_SLOW_IN)
                .withEndAction(() -> {
                    view.setVisibility(endVisibility);
                    view.setAlpha(1f);
                })
                .start();
    }

    /** Pop-bounce an icon or pill lightly when selected. */
    public static void popBounce(View view) {
        if (view == null) {
            return;
        }
        view.animate().cancel();
        view.setScaleX(0.88f);
        view.setScaleY(0.88f);
        view.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(220)
                .setInterpolator(SOFT_SPRING)
                .start();
    }

    /**
     * Computes a natural settle duration based on remaining distance and release velocity so fast
     * flicks feel snappy and gentle releases glide smoothly.
     */
    public static long computeFlingDurationMs(float remainingPx, float velocityPxPerSec,
                                              int minMs, int maxMs) {
        float absDist = Math.abs(remainingPx);
        float absVel = Math.abs(velocityPxPerSec);
        if (absDist < 1f) {
            return minMs;
        }
        if (absVel > 200f) {
            // Physics-inspired: time ≈ 1.4 * distance / velocity, clamped to comfortable bounds.
            long ms = Math.round((absDist / absVel) * 1400f);
            return Math.max(minMs, Math.min(maxMs, ms));
        }
        return maxMs;
    }

    /**
     * Smooth DesignBookmark-inspired rubber-band damping (powered by native Rust core on Android).
     */
    public static float applyRubberBand(float offset, float maxRange) {
        return TubeTubeRustBridge.rubberBand(offset, maxRange);
    }

    /**
     * DesignBookmark "Like burst" tactile micro-interaction: spring-pops the tapped control
     * with a crisp haptic tick while staying 100% GPU RenderThread accelerated.
     */
    public static void likeBurst(View view) {
        if (view == null) {
            return;
        }
        hapticTick(view);
        view.animate().cancel();
        view.animate()
                .scaleX(1.22f)
                .scaleY(1.22f)
                .setDuration(110)
                .setInterpolator(FAST_OUT_SLOW_IN)
                .withEndAction(() -> view.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(220)
                        .setInterpolator(SOFT_SPRING)
                        .start())
                .start();
    }

    /**
     * DesignBookmark "Tab pill" sliding indicator: glides the shared frosted capsule horizontally
     * to align behind {@code targetTab} with spring-deceleration physics.
     */
    public static void slideTabPillTo(View pill, View targetTab, boolean animate) {
        if (pill == null || targetTab == null) {
            return;
        }
        Runnable apply = () -> {
            int tabW = targetTab.getWidth();
            int pillW = pill.getWidth();
            if (tabW <= 0 || pillW <= 0) {
                return;
            }
            int parentLeft = targetTab.getParent() instanceof View
                    ? ((View) targetTab.getParent()).getLeft() : 0;
            float targetX = parentLeft + targetTab.getLeft() + (tabW - pillW) * 0.5f - pill.getLeft();
            pill.setVisibility(View.VISIBLE);
            pill.animate().cancel();
            if (!animate) {
                pill.setTranslationX(targetX);
                pill.setScaleX(1f);
            } else {
                pill.animate()
                        .translationX(targetX)
                        .setDuration(220)
                        .setInterpolator(SMOOTH_DECEL)
                        .start();
            }
        };
        if (targetTab.getWidth() > 0 && pill.getWidth() > 0) {
            apply.run();
        } else {
            targetTab.post(apply);
        }
    }
}
