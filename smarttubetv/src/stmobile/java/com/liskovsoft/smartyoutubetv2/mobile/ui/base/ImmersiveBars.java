package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import android.app.Activity;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.liskovsoft.sharedutils.helpers.Helpers;

/**
 * Controls system status and navigation bar visibility cleanly for phone screens:
 * - Non-fullscreen screens (Home, Search, Channel, Settings, Portrait Player, Shorts): always keep
 *   Android's system navigation bar & status bar visible so the user never loses phone navigation.
 * - Fullscreen video playback (Landscape or upright vertical fullscreen): hide system bars cleanly
 *   with transient swipe-to-peek behaviour.
 */
public final class ImmersiveBars {
    private ImmersiveBars() {
    }

    /** Ensures the phone's system status bar and navigation bar stay visible. */
    public static void showSystemBars(Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                    | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        }

        View decor = window.getDecorView();
        int flags = decor.getSystemUiVisibility();
        flags &= ~(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LOW_PROFILE);
        decor.setSystemUiVisibility(flags);

        if (Build.VERSION.SDK_INT >= 30) {
            WindowCompat.setDecorFitsSystemWindows(window, true);
            WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(window, decor);
            if (controller != null) {
                controller.show(WindowInsetsCompat.Type.systemBars());
            }
        }
    }

    /** Hides system bars for immersive fullscreen video playback (landscape / upright fullscreen). */
    public static void applyFullscreenPlayer(Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        Helpers.makeActivityFullscreen2(activity);

        if (Build.VERSION.SDK_INT < 30) {
            return;
        }

        Window window = activity.getWindow();
        WindowCompat.setDecorFitsSystemWindows(window, false);
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller != null) {
            controller.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsetsCompat.Type.systemBars());
        }

        if (activity.getDisplay() != null && activity.getDisplay().getCutout() != null) {
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attrs);
        }
    }

    /** Re-hides system bars if the ROM re-showed them during fullscreen playback. */
    public static void reassertFullscreenPlayer(Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        applyFullscreenPlayer(activity);

        if (Build.VERSION.SDK_INT < 30) {
            return;
        }

        Window window = activity.getWindow();
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(window.getDecorView());
        if (insets == null) {
            return;
        }

        int showing = 0;
        if (insets.isVisible(WindowInsetsCompat.Type.statusBars())) {
            showing |= WindowInsetsCompat.Type.statusBars();
        }
        if (insets.isVisible(WindowInsetsCompat.Type.navigationBars())) {
            showing |= WindowInsetsCompat.Type.navigationBars();
        }
        if (showing == 0) {
            return;
        }

        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller != null) {
            controller.show(showing);
            controller.hide(showing);
        }
    }

    /** Backwards-compatible alias: keeps normal phone screens clear of forced fullscreen hiding. */
    public static void apply(Activity activity) {
        showSystemBars(activity);
    }

    public static void reassert(Activity activity) {
        reassertFullscreenPlayer(activity);
    }
}
