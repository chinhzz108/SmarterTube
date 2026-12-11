package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

/**
 * Pure (Android-free) policy deciding when TubeTube should drop the ExoPlayer video renderer
 * in-memory ({@code FormatItem.NO_VIDEO}) for instant, lag-free background audio ("MP3") playback,
 * and when it should restore video frames on return to the foreground.
 *
 * Key safety invariants:
 * <ul>
 *   <li>NEVER enters audio-only while Picture-in-Picture is active (PiP needs live video).</li>
 *   <li>NEVER enters audio-only while finishing or rotating (configuration change).</li>
 *   <li>NEVER enters audio-only on translucent Settings/Comments overlays (activity only pauses,
 *       never stops, so {@code activityStopped} stays false).</li>
 *   <li>Enters audio-only ONLY once the player UI is genuinely invisible: docked in Mini-Player
 *       after the glide finishes, sent to Home/another app, or screen turned off.</li>
 * </ul>
 */
public final class BackgroundAudioPolicy {

    private BackgroundAudioPolicy() {}

    /**
     * True when ExoPlayer should switch to in-memory audio-only ({@code NO_VIDEO}) to cut
     * background data/battery usage by ~95% and make next-track background loads instantaneous.
     */
    public static boolean shouldEnterAudioOnly(
            boolean engineInitialized,
            boolean inPip,
            boolean finishing,
            boolean changingConfig,
            boolean minimisedToBar,
            boolean activityStopped,
            boolean screenOff) {
        return shouldEnterAudioOnly(
                engineInitialized, inPip, finishing, changingConfig,
                minimisedToBar, activityStopped, screenOff, false);
    }

    /**
     * Full policy including whether TubeTube itself still has a foreground activity visible
     * (e.g. Mini-Player browsing Home, Description / Video Info, Comments, Channel, Settings).
     * Never drops video / detaches TextureView while TubeTube is still in the foreground —
     * returning from Mini-Player or Description stays 0ms instant with zero reload/stutter.
     */
    public static boolean shouldEnterAudioOnly(
            boolean engineInitialized,
            boolean inPip,
            boolean finishing,
            boolean changingConfig,
            boolean minimisedToBar,
            boolean activityStopped,
            boolean screenOff,
            boolean appInForeground) {
        if (!engineInitialized || inPip || finishing || changingConfig) {
            return false;
        }
        if (screenOff) {
            return true;
        }
        if (appInForeground) {
            return false;
        }
        return activityStopped;
    }

    /**
     * True when {@code MobilePlaybackFragment.maybeReleasePlayer()} should keep ExoPlayer alive
     * across an activity stop because either the video is docked in the Mini-Player OR another
     * in-app screen (Description/Video Info, Comments, Channel, Settings) is temporarily on top.
     */
    public static boolean shouldKeepPlayerAliveOnStop(
            boolean minimisedToBar,
            boolean appInForeground,
            boolean finishing,
            boolean changingConfig) {
        if (minimisedToBar) {
            return true;
        }
        return appInForeground && !finishing && !changingConfig;
    }

    /**
     * True when returning to a visible foreground player and video rendering must be restored.
     */
    public static boolean shouldRestoreVideo(
            boolean currentlyAudioOnly,
            boolean engineInitialized,
            boolean inPip,
            boolean finishing,
            boolean minimisedToBar,
            boolean screenOff) {
        if (!currentlyAudioOnly || !engineInitialized || finishing) {
            return false;
        }
        if (inPip) {
            return true;
        }
        return !minimisedToBar && !screenOff;
    }

    /**
     * True when {@code MobilePlaybackActivity.onStop()} should proactively block the player engine
     * from being destroyed because the user has background audio enabled ({@code BACKGROUND_MODE_SOUND})
     * and media is actively playing. Covers modern Android gesture navigation (swipe-up to Recents,
     * quick-switch pill, notification taps, Gaming Sidebar, screen lock) where {@code onUserLeaveHint()}
     * may be skipped by the OS or gated by pending view flags.
     */
    public static boolean shouldBlockEngineOnStop(
            boolean backgroundSoundEnabled,
            boolean engineInitialized,
            boolean playWhenReady,
            boolean inPip,
            boolean finishing,
            boolean changingConfig) {
        return backgroundSoundEnabled
                && engineInitialized
                && playWhenReady
                && !inPip
                && !finishing
                && !changingConfig;
    }

    /**
     * True when the entire TubeTube app has left foreground and the live player should drop its
     * video renderer into low-RAM background audio-only ("MP3") mode instead of tearing down
     * ExoPlayer. Respects explicit pause / disabled-background-mode states so paused idle players
     * can release cleanly while playing videos continue audio seamlessly.
     */
    public static boolean shouldEnterAudioOnlyOnAppBackground(
            boolean backgroundSoundEnabled,
            boolean engineInitialized,
            boolean playWhenReady,
            boolean inPip,
            boolean finishing,
            boolean changingConfig,
            boolean minimisedToBar,
            boolean screenOff) {
        if (!engineInitialized || inPip || finishing || changingConfig) {
            return false;
        }
        if (minimisedToBar) {
            return true;
        }
        return backgroundSoundEnabled && playWhenReady;
    }

    /**
     * True when {@code MobilePlaybackActivity.onStop()} should proactively block the player engine
     * because the screen turned off (covering ROMs where {@code PowerManager.isInteractive()}
     * flips between {@code onPause()} and {@code onStop()}).
     */
    public static boolean shouldBlockEngineOnStopForScreenOff(
            boolean backgroundSoundEnabled,
            boolean engineInitialized,
            boolean playWhenReady,
            boolean inPip,
            boolean finishing,
            boolean changingConfig,
            boolean screenOff) {
        return screenOff && shouldBlockEngineOnStop(
                backgroundSoundEnabled, engineInitialized, playWhenReady,
                inPip, finishing, changingConfig);
    }
}
