package com.liskovsoft.smartyoutubetv2.mobile.ui.prefs;

import android.content.Context;
import android.content.SharedPreferences;

import com.liskovsoft.sharedutils.helpers.DeviceHelpers;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;

/**
 * Phone "Player style" setting (#46): which controls the regular (non-Shorts) player shows and
 * what a tap on the video does.
 * <ul>
 *   <li>{@link Style#CLASSIC}: upstream SmartTube's Leanback control rows; a tap shows/hides them.</li>
 *   <li>{@link Style#MODERN}: phone-style controls (ModernPlayerChrome): top bar, big centred
 *   previous / play-pause / next, time + fullscreen, seek bar, landscape action row, settings sheet.
 *   A tap shows/hides them.</li>
 *   <li>{@link Style#TAP_TO_PAUSE}: the Modern controls, but a tap on the video plays/pauses; the
 *   controls show while paused and hide on play.</li>
 * </ul>
 * Shorts keep their own tap-to-pause player regardless of this setting.
 */
public final class MobilePlayerStylePrefs {
    private static final String PREFS_NAME = "mobile_player_style_prefs";
    private static final String KEY_STYLE = "style";
    private static final String KEY_STYLE_USER_CHOSEN = "style_user_chosen";
    private static final String KEY_MODERN_MIGRATED = "kakashi_modern_migrated_v1";
    private static final String KEY_SWIPE_GESTURES = "swipe_gestures";
    private static final String KEY_SWIPE_BRIGHTNESS = "swipe_brightness";
    private static final String KEY_MINI_PLAYER = "mini_player";
    private static final String KEY_HOLD_SPEED = "hold_speed";
    private static final String KEY_AUTO_VIDEO_QUALITY = "auto_video_quality";

    public enum Style {
        CLASSIC, MODERN, TAP_TO_PAUSE;

        /** Phone-style controls replace the Leanback control rows. */
        public boolean isModern() {
            return this != CLASSIC;
        }

        /** A tap on the video plays/pauses instead of showing/hiding the controls. */
        public boolean tapTogglesPlayback() {
            return this == TAP_TO_PAUSE;
        }
    }

    private MobilePlayerStylePrefs() {}

    /** Whether a style has been chosen yet (by the user, or by the one-time install default). */
    public static boolean isSet(Context context) {
        return prefs(context).contains(KEY_STYLE);
    }

    public static Style getStyle(Context context) {
        String raw = prefs(context).getString(KEY_STYLE, Style.MODERN.name());
        try {
            return Style.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return Style.MODERN;
        }
    }

    public static void setStyle(Context context, Style style) {
        prefs(context).edit()
                .putString(KEY_STYLE, style.name())
                .putBoolean(KEY_STYLE_USER_CHOSEN, true)
                .apply();
    }

    /** Persist initial install default without marking it as an explicit Settings choice. */
    public static void setDefaultStyle(Context context, Style style) {
        prefs(context).edit()
                .putString(KEY_STYLE, style.name())
                .apply();
    }

    /**
     * One-time upgrade so installs that inherited TV Classic (or disabled swipes before Kakashi
     * Edition) get phone-native Modern controls and touch swipe gestures by default, without
     * overriding anyone who explicitly picked Classic inside Settings.
     */
    public static void ensurePhoneDefaultsOnce(Context context) {
        SharedPreferences prefs = prefs(context);
        if (prefs.getBoolean(KEY_MODERN_MIGRATED, false)) {
            return;
        }
        SharedPreferences.Editor editor = prefs.edit().putBoolean(KEY_MODERN_MIGRATED, true);
        if (!prefs.getBoolean(KEY_STYLE_USER_CHOSEN, false)) {
            editor.putString(KEY_STYLE, Style.MODERN.name());
            if (!prefs.contains(KEY_SWIPE_GESTURES)) {
                editor.putBoolean(KEY_SWIPE_GESTURES, true);
            }
            if (!prefs.contains(KEY_SWIPE_BRIGHTNESS)) {
                editor.putBoolean(KEY_SWIPE_BRIGHTNESS, true);
            }
        }
        editor.apply();
    }

    /**
     * Swipe gestures in the landscape player (#48): volume on the right, brightness on the left.
     * Until the user chooses, on for the Modern styles and off for Classic (pure SmartTube).
     */
    public static boolean isSwipeGesturesEnabled(Context context) {
        SharedPreferences prefs = prefs(context);
        return prefs.contains(KEY_SWIPE_GESTURES)
                ? prefs.getBoolean(KEY_SWIPE_GESTURES, false)
                : getStyle(context).isModern();
    }

    public static void setSwipeGesturesEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_SWIPE_GESTURES, enabled).apply();
    }

    /** Whether the left-half brightness swipe is active (the right-half volume swipe is separate). */
    public static boolean isBrightnessSwipeEnabled(Context context) {
        return prefs(context).getBoolean(KEY_SWIPE_BRIGHTNESS, true);
    }

    public static void setBrightnessSwipeEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_SWIPE_BRIGHTNESS, enabled).apply();
    }

    /** Press and hold the video to play at 2x while held. On by default. */
    public static boolean isHoldSpeedEnabled(Context context) {
        return prefs(context).getBoolean(KEY_HOLD_SPEED, true);
    }

    public static void setHoldSpeedEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_HOLD_SPEED, enabled).apply();
    }

    /** Mini-player (#96): Back minimises the video to a bar instead of closing it. On by default. */
    public static boolean isMiniPlayerEnabled(Context context) {
        return prefs(context).getBoolean(KEY_MINI_PLAYER, true);
    }

    public static void setMiniPlayerEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_MINI_PLAYER, enabled).apply();
    }

    /** Whether the phone Video Quality picker is in Auto mode (as opposed to a fixed resolution). */
    public static boolean isAutoVideoQuality(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_VIDEO_QUALITY, true);
    }

    public static void setAutoVideoQuality(Context context, boolean auto) {
        prefs(context).edit().putBoolean(KEY_AUTO_VIDEO_QUALITY, auto).apply();
    }

    /**
     * Safe, persistable Auto video ceiling format (non-empty {@code codecs}) so upstream
     * {@code ExoFormatItem.from(spec)} never deserializes it as {@link FormatItem#NO_VIDEO}.
     */
    public static FormatItem resolveSafeAutoVideoFormat(Context context) {
        try {
            if (DeviceHelpers.isVP9ResolutionSupported(1080)) {
                return FormatItem.VIDEO_FHD_VP9_60;
            }
        } catch (Throwable ignored) {
            // Fall back to universal AVC if MediaCodecList probing fails on an exotic ROM.
        }
        return FormatItem.VIDEO_FHD_AVC_60;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
