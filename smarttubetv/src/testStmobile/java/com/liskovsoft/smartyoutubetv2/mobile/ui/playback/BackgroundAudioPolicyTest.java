package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BackgroundAudioPolicyTest {

    @Test
    public void entersAudioOnlyWhenStoppedOrScreenOffOrMinimised() {
        // Docked in Mini-Player (activity stopped behind Home)
        assertTrue(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, false, true, true, false));
        // Home pressed (background audio mode keeps engine alive while stopped)
        assertTrue(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, false, false, true, false));
        // Screen turned off
        assertTrue(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, false, false, true, true));
    }

    @Test
    public void neverEntersAudioOnlyForPipDialogsRotationFinishOrDeadEngine() {
        // PiP needs live video!
        assertFalse(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, true, false, false, false, true, false));
        // Translucent Settings / Comments dialog (paused only, NOT stopped, screen on)
        assertFalse(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, false, false, false, false));
        // Finishing activity
        assertFalse(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, true, false, false, true, false));
        // Rotation / configuration change
        assertFalse(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, true, false, true, false));
        // Engine already released (BACKGROUND_MODE_DEFAULT)
        assertFalse(BackgroundAudioPolicy.shouldEnterAudioOnly(
                false, false, false, false, false, true, false));
    }

    @Test
    public void staysVideoReadyForInAppMiniPlayerAndDescriptionScreens() {
        // Minimised to Mini-Player while TubeTube stays in foreground (browsing Home/Search):
        // must NOT drop video track / TextureView, so expanding resumes instantly with zero reload!
        assertFalse(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, false, true, true, false, true));
        // Opening opaque Description / Video Info / Channel / Queue while TubeTube stays foreground:
        assertFalse(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, false, false, true, false, true));
        // Player engine MUST stay alive across in-app screens (Description/Channel/Mini-Player):
        assertTrue(BackgroundAudioPolicy.shouldKeepPlayerAliveOnStop(true, true, false, false));
        assertTrue(BackgroundAudioPolicy.shouldKeepPlayerAliveOnStop(false, true, false, false));
        // Finishing or leaving the app without being minimised does NOT force-keep player alive:
        assertFalse(BackgroundAudioPolicy.shouldKeepPlayerAliveOnStop(false, true, true, false));
        assertFalse(BackgroundAudioPolicy.shouldKeepPlayerAliveOnStop(false, false, false, false));

        // Leaving TubeTube completely (Home button / another app) -> enters 131 MB background MP3 mode!
        assertTrue(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, false, false, true, false, false));
        assertTrue(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, false, true, true, false, false));
        // Locking the screen while app is foreground -> enters background MP3 mode!
        assertTrue(BackgroundAudioPolicy.shouldEnterAudioOnly(
                true, false, false, false, false, true, true, true));
    }

    @Test
    public void restoresVideoOnForegroundOrPipAndStaysAudioOnlyWhileMinimisedOrScreenOff() {
        // Returning to expanded visible player -> restore video immediately!
        assertTrue(BackgroundAudioPolicy.shouldRestoreVideo(true, true, false, false, false, false));
        // Entering PiP -> restore video immediately!
        assertTrue(BackgroundAudioPolicy.shouldRestoreVideo(true, true, true, false, true, false));
        // Still minimised to Mini-Player bar -> keep audio-only!
        assertFalse(BackgroundAudioPolicy.shouldRestoreVideo(true, true, false, false, true, false));
        // Screen still off -> keep audio-only!
        assertFalse(BackgroundAudioPolicy.shouldRestoreVideo(true, true, false, false, false, true));
        // Already showing video -> no-op
        assertFalse(BackgroundAudioPolicy.shouldRestoreVideo(false, true, false, false, false, false));
    }

    @Test
    public void blocksEngineOnStopForAllAppLeavePathsInBackgroundSoundMode() {
        // Leaving app with screen ON (Home, Android gesture swipe-up, Recents, app switcher pill)
        assertTrue(BackgroundAudioPolicy.shouldBlockEngineOnStop(
                true, true, true, false, false, false));
        // Background audio mode disabled -> respect user setting
        assertFalse(BackgroundAudioPolicy.shouldBlockEngineOnStop(
                false, true, true, false, false, false));
        // Paused -> do not keep blocked unnecessarily
        assertFalse(BackgroundAudioPolicy.shouldBlockEngineOnStop(
                true, true, false, false, false, false));
        // PiP / finishing / rotation -> do not interfere
        assertFalse(BackgroundAudioPolicy.shouldBlockEngineOnStop(
                true, true, true, true, false, false));
        assertFalse(BackgroundAudioPolicy.shouldBlockEngineOnStop(
                true, true, true, false, true, false));
        assertFalse(BackgroundAudioPolicy.shouldBlockEngineOnStop(
                true, true, true, false, false, true));

        // App backgrounded transition: playing + bgSound -> enters audio-only MP3 cleanly
        assertTrue(BackgroundAudioPolicy.shouldEnterAudioOnlyOnAppBackground(
                true, true, true, false, false, false, false, false));
        // Minimised to Mini-Player -> enters audio-only when leaving app
        assertTrue(BackgroundAudioPolicy.shouldEnterAudioOnlyOnAppBackground(
                false, true, false, false, false, false, true, false));
        // Explicitly paused and not minimised -> do NOT enter audio-only (allow clean idle release)
        assertFalse(BackgroundAudioPolicy.shouldEnterAudioOnlyOnAppBackground(
                true, true, false, false, false, false, false, false));
        // Background sound disabled and not minimised -> respect setting
        assertFalse(BackgroundAudioPolicy.shouldEnterAudioOnlyOnAppBackground(
                false, true, true, false, false, false, false, false));
    }

    @Test
    public void blocksEngineOnStopOnlyForScreenOffInBackgroundSoundMode() {
        assertTrue(BackgroundAudioPolicy.shouldBlockEngineOnStopForScreenOff(
                true, true, true, false, false, false, true));
        // Screen still on -> don't interfere
        assertFalse(BackgroundAudioPolicy.shouldBlockEngineOnStopForScreenOff(
                true, true, true, false, false, false, false));
        // Background audio mode disabled -> respect user setting
        assertFalse(BackgroundAudioPolicy.shouldBlockEngineOnStopForScreenOff(
                false, true, true, false, false, false, true));
        // User paused before locking screen -> no need to force-block
        assertFalse(BackgroundAudioPolicy.shouldBlockEngineOnStopForScreenOff(
                true, true, false, false, false, false, true));
    }

    @Test
    public void computesOverflowSafeBufferedProgress() {
        assertEquals(0, ModernSeekBar.computeBufferedProgress(0L, 0L, 0L, 1000));
        assertEquals(0, ModernSeekBar.computeBufferedProgress(0L, 0L, 60_000L, 1000));
        // 15s played, 65s buffered out of 200s -> 325/1000
        assertEquals(325, ModernSeekBar.computeBufferedProgress(15_000L, 65_000L, 200_000L, 1000));
        // Buffered behind position (transient seek) clamps up to played position
        assertEquals(500, ModernSeekBar.computeBufferedProgress(50_000L, 10_000L, 100_000L, 1000));
        // Buffered beyond duration clamps to max
        assertEquals(1000, ModernSeekBar.computeBufferedProgress(90_000L, 120_000L, 100_000L, 1000));
        // 10-hour video (36,000,000 ms) must not overflow 32-bit int arithmetic!
        assertEquals(500, ModernSeekBar.computeBufferedProgress(10_000_000L, 18_000_000L, 36_000_000L, 1000));
    }
}
