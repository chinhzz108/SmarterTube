package com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Regression tests for:
 * <ul>
 *   <li>Bug A ("mở video này ra video khác"): stale/mismatched format responses must never open the wrong video.</li>
 *   <li>Bug B ("Fixing stalled client..."): phone profile with network-error auto-fixing disabled must
 *       silently reload first instead of spamming "Fixing stalled client..." and thrashing YouTube clients.</li>
 * </ul>
 */
public class ErrorFixerAndVideoLoaderTest {

    @Test
    public void phoneNetworkFixDisabledNeverShowsStalledClientToast() {
        // First stall at start (0ms): silently reload format without switching client or showing toast.
        assertEquals(
                ErrorFixerController.LONG_BUFFERING_RELOAD_ONLY,
                ErrorFixerController.decideLongBufferingAction(0L, false, true, 0));

        // Second stall at start (0ms): silently fall back to next client once without scary toast.
        assertEquals(
                ErrorFixerController.LONG_BUFFERING_SWITCH_CLIENT_SILENT,
                ErrorFixerController.decideLongBufferingAction(0L, false, true, 1));

        // Third+ stall at start: stop thrashing clients, reload only.
        assertEquals(
                ErrorFixerController.LONG_BUFFERING_RELOAD_ONLY,
                ErrorFixerController.decideLongBufferingAction(0L, false, true, 2));

        // Stall mid-video (e.g. slow seek or resume from multitasking at 45s): NEVER switch client.
        assertEquals(
                ErrorFixerController.LONG_BUFFERING_RELOAD_ONLY,
                ErrorFixerController.decideLongBufferingAction(45_000L, false, true, 0));
        assertEquals(
                ErrorFixerController.LONG_BUFFERING_RELOAD_ONLY,
                ErrorFixerController.decideLongBufferingAction(45_000L, false, true, 1));
    }

    @Test
    public void tvUpstreamBehaviorUnchangedWhenNetworkFixEnabled() {
        assertEquals(
                ErrorFixerController.LONG_BUFFERING_DNS_FIX,
                ErrorFixerController.decideLongBufferingAction(0L, false, false, 0));
        assertEquals(
                ErrorFixerController.LONG_BUFFERING_SWITCH_CLIENT_TOAST,
                ErrorFixerController.decideLongBufferingAction(0L, true, false, 0));
        assertEquals(
                ErrorFixerController.LONG_BUFFERING_SWITCH_CLIENT_TOAST,
                ErrorFixerController.decideLongBufferingAction(12_000L, false, false, 0));
    }

    @Test
    public void videoLoaderDropsStaleGenerationOrMismatchedVideoId() {
        assertTrue(VideoLoaderController.isFormatInfoMatchingRequest(5L, 5L, "vidB", "vidB"));
        assertTrue(VideoLoaderController.isFormatInfoMatchingRequest(5L, 5L, "vidB", null));
        // Late response from Video A arriving after user tapped Video B (gen advanced 4 -> 5)
        assertFalse(VideoLoaderController.isFormatInfoMatchingRequest(4L, 5L, "vidA", "vidA"));
        // Corrupted/stale cache payload returning Video A for a Video B request
        assertFalse(VideoLoaderController.isFormatInfoMatchingRequest(5L, 5L, "vidB", "vidA"));
    }
}
