package com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.google.android.exoplayer2.source.sabr.parser.exceptions.PoTokenError;
import com.google.android.exoplayer2.source.sabr.parser.parts.PoTokenStatusSabrPart.PoTokenStatus;

import java.io.IOException;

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

    @Test
    public void unwrapsDeeplyNestedSabrPoTokenErrorForRecovery() {
        PoTokenError root = new PoTokenError(PoTokenStatus.PENDING);
        Throwable wrapped = new IOException("loader", new IllegalStateException("ump", root));
        assertSame(root, ErrorFixerController.unwrapEngineError(wrapped));
        assertSame(root, ErrorFixerController.unwrapEngineError(root));

        // Non-SABR exception keeps single-level cause unwrap behavior
        IOException inner = new IOException("Response code: 403");
        RuntimeException outer = new RuntimeException("wrapper", inner);
        assertSame(inner, ErrorFixerController.unwrapEngineError(outer));
        assertSame(inner, ErrorFixerController.unwrapEngineError(inner));
    }

    @Test
    public void phonePoTokenRecoverySilentlyEscalatesPastTvAndTvSamsung() {
        // Attempt 1: silently refresh PoToken cache / switch client
        assertEquals(
                ErrorFixerController.POTOKEN_ACTION_SWITCH_CLIENT_SILENT,
                ErrorFixerController.decidePoTokenErrorAction(true, 1));
        // Attempt 2 (leaves TV -> TV_SAMSUNG) & Attempt 3 (leaves TV_SAMSUNG -> VISIONOS/TV_DOWNGRADED):
        // force immediate switchNextClientNow() silently without scary "Lỗi phát không mong muốn" toast!
        assertEquals(
                ErrorFixerController.POTOKEN_ACTION_SWITCH_CLIENT_NOW_SILENT,
                ErrorFixerController.decidePoTokenErrorAction(true, 2));
        assertEquals(
                ErrorFixerController.POTOKEN_ACTION_SWITCH_CLIENT_NOW_SILENT,
                ErrorFixerController.decidePoTokenErrorAction(true, 3));
        // Attempt 4+: fall through only after all silent fallbacks are exhausted
        assertEquals(
                ErrorFixerController.POTOKEN_ACTION_FALLTHROUGH,
                ErrorFixerController.decidePoTokenErrorAction(true, 4));

        // TV upstream keeps attempt 1 toast + attempt 2 fallthrough
        assertEquals(
                ErrorFixerController.POTOKEN_ACTION_SWITCH_CLIENT_TOAST,
                ErrorFixerController.decidePoTokenErrorAction(false, 1));
        assertEquals(
                ErrorFixerController.POTOKEN_ACTION_FALLTHROUGH,
                ErrorFixerController.decidePoTokenErrorAction(false, 2));
    }

    @Test
    public void phoneUnknownSourceErrorSilentlyRecoversBeforeShowingToast() {
        // Mid-video (playable): attempt 1 gentle silent switch, attempts 2-3 force silent switchNow
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_SILENT,
                ErrorFixerController.decideUnknownSourceErrorAction(true, true, 1));
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_NOW_SILENT,
                ErrorFixerController.decideUnknownSourceErrorAction(true, true, 2));
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_NOW_SILENT,
                ErrorFixerController.decideUnknownSourceErrorAction(true, true, 3));
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_NOW_TOAST,
                ErrorFixerController.decideUnknownSourceErrorAction(true, true, 4));

        // Unplayable (e.g. instant 403/SabrProtocolError after seek or reload): attempts 1-3 force
        // silent switchNextClientNow() instead of flashing "Lỗi nguồn không xác định" on attempt 1!
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_NOW_SILENT,
                ErrorFixerController.decideUnknownSourceErrorAction(false, true, 1));
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_NOW_SILENT,
                ErrorFixerController.decideUnknownSourceErrorAction(false, true, 2));
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_NOW_SILENT,
                ErrorFixerController.decideUnknownSourceErrorAction(false, true, 3));
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_NOW_TOAST,
                ErrorFixerController.decideUnknownSourceErrorAction(false, true, 4));

        // TV upstream keeps exact original behavior
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_NOW_TOAST,
                ErrorFixerController.decideUnknownSourceErrorAction(false, false, 1));
        assertEquals(
                ErrorFixerController.SOURCE_ACTION_SWITCH_CLIENT_SILENT,
                ErrorFixerController.decideUnknownSourceErrorAction(true, false, 1));
    }
}
