package com.liskovsoft.smartyoutubetv2.mobile.ui.prefs;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Map;

/** stmobile-only prefs for channel avatars on feed cards: on/off switch (default on) and the channel-id to avatar-url cache. */
public final class MobileCardAvatarPrefs {
    private static final String PREFS_NAME = "mobile_card_avatar_prefs";
    private static final String KEY_ENABLED = "enabled";
    private static final String URL_PREFIX = "u_";
    private static final int MAX_CACHED_ENTRIES = 600;
    private static final int PRUNE_TARGET_REMOVALS = 150;
    private static volatile Boolean sEnabled;
    private static int sApproximateCount = -1;

    private MobileCardAvatarPrefs() {}

    public static boolean isEnabled(Context context) {
        Boolean cached = sEnabled;
        if (cached != null) {
            return cached;
        }
        boolean val = prefs(context).getBoolean(KEY_ENABLED, true);
        sEnabled = val;
        return val;
    }

    public static void setEnabled(Context context, boolean enabled) {
        sEnabled = enabled;
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static String getUrl(Context context, String channelId) {
        return prefs(context).getString(URL_PREFIX + channelId, null);
    }

    public static void putUrl(Context context, String channelId, String url) {
        SharedPreferences p = prefs(context);
        SharedPreferences.Editor editor = p.edit();
        if (sApproximateCount < 0 || sApproximateCount >= MAX_CACHED_ENTRIES) {
            Map<String, ?> all = p.getAll();
            int size = all != null ? all.size() : 0;
            if (size >= MAX_CACHED_ENTRIES) {
                int removed = 0;
                for (String key : all.keySet()) {
                    if (key != null && key.startsWith(URL_PREFIX)) {
                        editor.remove(key);
                        if (++removed >= PRUNE_TARGET_REMOVALS) {
                            break;
                        }
                    }
                }
                size = Math.max(0, size - removed);
            }
            sApproximateCount = size;
        }
        sApproximateCount++;
        editor.putString(URL_PREFIX + channelId, url).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
