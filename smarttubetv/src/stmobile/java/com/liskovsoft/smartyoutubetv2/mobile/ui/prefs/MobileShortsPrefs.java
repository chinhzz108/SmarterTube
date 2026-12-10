package com.liskovsoft.smartyoutubetv2.mobile.ui.prefs;

import android.content.Context;
import android.content.SharedPreferences;

import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.service.SidebarService;
import com.liskovsoft.smartyoutubetv2.tv.BuildConfig;

/**
 * Controls whether Shorts are hidden across TubeTube (bottom nav, shelves, search, channel tabs).
 *
 * Defaults to {@link BuildConfig#TUBETUBE_NO_SHORTS}:
 * - Standard GitHub releases: false (Shorts enabled)
 * - Personal builds compiled with {@code -PnoShorts=true}: true (Shorts hidden)
 *
 * Persisted on first launch so a personal no-Shorts install keeps Shorts hidden even after
 * installing future OTA updates from GitHub.
 */
public final class MobileShortsPrefs {
    private static final String PREFS = "mobile_shorts_prefs";
    private static final String KEY_HIDE_SHORTS = "hide_shorts";

    private MobileShortsPrefs() {}

    /** Persists the build's default once on fresh install and returns the effective setting. */
    public static boolean initAndGet(Context context) {
        if (context == null) {
            return BuildConfig.TUBETUBE_NO_SHORTS;
        }
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.contains(KEY_HIDE_SHORTS)) {
            prefs.edit().putBoolean(KEY_HIDE_SHORTS, BuildConfig.TUBETUBE_NO_SHORTS).apply();
        }
        return prefs.getBoolean(KEY_HIDE_SHORTS, BuildConfig.TUBETUBE_NO_SHORTS);
    }

    public static boolean isHidden(Context context) {
        if (context == null) {
            return BuildConfig.TUBETUBE_NO_SHORTS;
        }
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_HIDE_SHORTS, BuildConfig.TUBETUBE_NO_SHORTS);
    }

    public static void setHidden(Context context, boolean hidden) {
        if (context == null) {
            return;
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_HIDE_SHORTS, hidden)
                .apply();
        SidebarService.instance(context).enableSection(MediaGroup.TYPE_SHORTS, !hidden);
    }
}
