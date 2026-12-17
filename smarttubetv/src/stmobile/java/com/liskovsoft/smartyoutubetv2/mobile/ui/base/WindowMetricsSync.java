package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import android.app.Activity;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import androidx.annotation.Nullable;

/**
 * Keeps an activity's {@link DisplayMetrics} aligned with its actual window bounds and real
 * density, countering {@code MotherActivity.initDpi()}'s cached full-screen TV metrics.
 */
public final class WindowMetricsSync {
    private WindowMetricsSync() {
    }

    public static boolean isInMultiWindow(Activity activity) {
        return activity != null
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                && activity.isInMultiWindowMode();
    }

    /** Returns {@code [width, height]} of the current window in pixels, or {@code [0, 0]} if unavailable. */
    @SuppressWarnings("deprecation")
    public static int[] readWindowBounds(Activity activity) {
        if (activity == null) {
            return new int[] { 0, 0 };
        }
        WindowManager wm = activity.getWindowManager();
        if (wm == null) {
            return new int[] { 0, 0 };
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Rect bounds = wm.getCurrentWindowMetrics().getBounds();
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return new int[] { bounds.width(), bounds.height() };
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (!isInMultiWindow(activity)) {
            DisplayMetrics out = new DisplayMetrics();
            try {
                wm.getDefaultDisplay().getMetrics(out);
                if (out.widthPixels > 0 && out.heightPixels > 0) {
                    return new int[] { out.widthPixels, out.heightPixels };
                }
            } catch (RuntimeException ignored) {
            }
        }
        return new int[] { 0, 0 };
    }

    /**
     * Restores real/window density and exact window pixel dimensions on {@code activity}'s
     * {@link Resources}. Safe to call from {@code onCreate}, {@code onResume},
     * {@code onConfigurationChanged}, and {@code onMultiWindowModeChanged}.
     */
    public static void syncToWindow(Activity activity, @Nullable Configuration config) {
        if (activity == null) {
            return;
        }
        Resources res = activity.getResources();
        if (res == null) {
            return;
        }
        Configuration cfg = config != null ? config : res.getConfiguration();
        boolean multiWindow = isInMultiWindow(activity);
        DisplayMetrics real = Resources.getSystem().getDisplayMetrics();
        DisplayMetrics dm = res.getDisplayMetrics();

        int cfgDpi = cfg != null ? cfg.densityDpi : 0;
        float fontScale = cfg != null ? cfg.fontScale : 0f;
        float[] resolvedDensity = FreeformTouchPolicy.resolveWindowDensity(
                multiWindow, cfgDpi, fontScale, real.density, real.scaledDensity, real.densityDpi);
        dm.density = resolvedDensity[0];
        dm.scaledDensity = resolvedDensity[1];
        dm.densityDpi = Math.round(resolvedDensity[2]);

        int[] bounds = readWindowBounds(activity);
        int cfgWdp = cfg != null ? cfg.screenWidthDp : 0;
        int cfgHdp = cfg != null ? cfg.screenHeightDp : 0;
        int[] dims = FreeformTouchPolicy.resolveWindowDimensions(
                bounds[0], bounds[1], cfgWdp, cfgHdp, dm.density, dm.widthPixels, dm.heightPixels);
        if (dims[0] > 0 && dims[1] > 0) {
            dm.widthPixels = dims[0];
            dm.heightPixels = dims[1];
        }
    }
}
