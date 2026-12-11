package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import com.google.android.exoplayer2.audio.CallAudioFocusPolicy;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CallAudioFocusPolicyTest {

    @Test
    public void isCallAudioMode_recognizesAllCallAndVoipModes() {
        assertTrue(CallAudioFocusPolicy.isCallAudioMode(CallAudioFocusPolicy.MODE_IN_CALL));
        assertTrue(CallAudioFocusPolicy.isCallAudioMode(CallAudioFocusPolicy.MODE_IN_COMMUNICATION));
        assertTrue(CallAudioFocusPolicy.isCallAudioMode(CallAudioFocusPolicy.MODE_CALL_SCREENING));
        assertTrue(CallAudioFocusPolicy.isCallAudioMode(CallAudioFocusPolicy.MODE_CALL_REDIRECT));
        assertTrue(CallAudioFocusPolicy.isCallAudioMode(CallAudioFocusPolicy.MODE_COMMUNICATION_REDIRECT));
        assertFalse(CallAudioFocusPolicy.isCallAudioMode(CallAudioFocusPolicy.MODE_NORMAL));
        assertFalse(CallAudioFocusPolicy.isCallAudioMode(CallAudioFocusPolicy.MODE_RINGTONE));
    }

    @Test
    public void shouldSkipFocusRequestInCall_onlyWhenOptInEnabledAndInCall() {
        assertTrue(CallAudioFocusPolicy.shouldSkipFocusRequestInCall(true, CallAudioFocusPolicy.MODE_IN_CALL));
        assertTrue(CallAudioFocusPolicy.shouldSkipFocusRequestInCall(true, CallAudioFocusPolicy.MODE_IN_COMMUNICATION));
        assertFalse(CallAudioFocusPolicy.shouldSkipFocusRequestInCall(true, CallAudioFocusPolicy.MODE_NORMAL));
        assertFalse(CallAudioFocusPolicy.shouldSkipFocusRequestInCall(true, CallAudioFocusPolicy.MODE_RINGTONE));
        assertFalse(CallAudioFocusPolicy.shouldSkipFocusRequestInCall(false, CallAudioFocusPolicy.MODE_IN_CALL));
        assertFalse(CallAudioFocusPolicy.shouldSkipFocusRequestInCall(false, CallAudioFocusPolicy.MODE_IN_COMMUNICATION));
    }

    @Test
    public void shouldAllowPlaybackWithoutFocus_handlesDeniedOrDelayedFocusOnMobile() {
        // Exclusive Telecom/VoIP lock returning FAILED or DELAYED while mode still reads NORMAL
        assertTrue(CallAudioFocusPolicy.shouldAllowPlaybackWithoutFocus(
                true, CallAudioFocusPolicy.MODE_NORMAL, CallAudioFocusPolicy.AUDIOFOCUS_REQUEST_FAILED));
        assertTrue(CallAudioFocusPolicy.shouldAllowPlaybackWithoutFocus(
                true, CallAudioFocusPolicy.MODE_NORMAL, CallAudioFocusPolicy.AUDIOFOCUS_REQUEST_DELAYED));
        // Granted outside a call -> normal focus ownership
        assertFalse(CallAudioFocusPolicy.shouldAllowPlaybackWithoutFocus(
                true, CallAudioFocusPolicy.MODE_NORMAL, CallAudioFocusPolicy.AUDIOFOCUS_REQUEST_GRANTED));
        // TV default (allow=false) stays strict
        assertFalse(CallAudioFocusPolicy.shouldAllowPlaybackWithoutFocus(
                false, CallAudioFocusPolicy.MODE_IN_CALL, CallAudioFocusPolicy.AUDIOFOCUS_REQUEST_FAILED));
    }

    @Test
    public void shouldResetFocusLossOnUserPlay_unblocksUserResumingDuringCall() {
        assertTrue(CallAudioFocusPolicy.shouldResetFocusLossOnUserPlay(true, true));
        assertFalse(CallAudioFocusPolicy.shouldResetFocusLossOnUserPlay(true, false));
        assertFalse(CallAudioFocusPolicy.shouldResetFocusLossOnUserPlay(false, true));
    }
}
