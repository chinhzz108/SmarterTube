package com.google.android.exoplayer2.audio;

/**
 * Pure audio-focus coexistence policy for watching videos during active phone or VoIP calls
 * (e.g. cellular calls, Zalo, Messenger, Discord, WhatsApp, Telegram).
 *
 * Kept framework-free so both ExoPlayer's {@link AudioFocusManager} and fast JVM unit tests
 * exercise the exact same decision rules.
 */
public final class CallAudioFocusPolicy {
  // Mirror android.media.AudioManager constants so pure JVM unit tests need no Android runtime.
  public static final int MODE_NORMAL = 0;
  public static final int MODE_RINGTONE = 1;
  public static final int MODE_IN_CALL = 2;
  public static final int MODE_IN_COMMUNICATION = 3;
  public static final int MODE_CALL_SCREENING = 4;
  public static final int MODE_CALL_REDIRECT = 5;
  public static final int MODE_COMMUNICATION_REDIRECT = 6;

  public static final int AUDIOFOCUS_REQUEST_FAILED = 0;
  public static final int AUDIOFOCUS_REQUEST_GRANTED = 1;
  public static final int AUDIOFOCUS_REQUEST_DELAYED = 2;

  private CallAudioFocusPolicy() {}

  /** Returns true when Android's AudioManager is actively routing a voice or video call. */
  public static boolean isCallAudioMode(int audioMode) {
    return audioMode == MODE_IN_CALL
        || audioMode == MODE_IN_COMMUNICATION
        || audioMode == MODE_CALL_SCREENING
        || audioMode == MODE_CALL_REDIRECT
        || audioMode == MODE_COMMUNICATION_REDIRECT;
  }

  /**
   * When an active call is already holding communication audio, skip requesting media audio focus
   * so we never interrupt or fight the call app's voice stream and can play alongside it cleanly.
   */
  public static boolean shouldSkipFocusRequestInCall(
      boolean allowPlaybackDuringCall, int audioMode) {
    return allowPlaybackDuringCall && isCallAudioMode(audioMode);
  }

  /**
   * If Android denies or delays media audio focus (which occurs during exclusive call/Telecom
   * focus locks even on OEMs where AudioManager.getMode() briefly reports MODE_NORMAL), allow
   * playback to proceed instead of locking the player in PLAYER_COMMAND_DO_NOT_PLAY.
   */
  public static boolean shouldAllowPlaybackWithoutFocus(
      boolean allowPlaybackDuringCall, int audioMode, int focusRequestResult) {
    if (!allowPlaybackDuringCall) {
      return false;
    }
    return isCallAudioMode(audioMode) || focusRequestResult != AUDIOFOCUS_REQUEST_GRANTED;
  }

  /**
   * When the user explicitly presses Play after a transient/permanent audio-focus loss (for example
   * right after answering a call), clear the stale loss lock so ExoPlayer re-evaluates playback
   * instead of staying frozen in PLAYER_COMMAND_WAIT_FOR_CALLBACK.
   */
  public static boolean shouldResetFocusLossOnUserPlay(
      boolean allowPlaybackDuringCall, boolean inTransientOrPermanentLoss) {
    return allowPlaybackDuringCall && inTransientOrPermanentLoss;
  }
}
