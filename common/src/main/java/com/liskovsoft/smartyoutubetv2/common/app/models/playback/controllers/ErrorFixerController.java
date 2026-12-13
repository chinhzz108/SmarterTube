package com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers;

import android.annotation.SuppressLint;

import com.google.android.exoplayer2.source.sabr.parser.exceptions.PoTokenError;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.SabrBackoffError;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.SabrReloadPlayerError;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.SabrStreamError;
import com.liskovsoft.sharedutils.helpers.Helpers;
import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.BasePlayerController;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.listener.PlayerEventListener;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.misc.BufferingDetector;
import com.liskovsoft.smartyoutubetv2.common.misc.BufferingDetector.OnLongBuffering;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerTweaksData;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

import java.util.List;

public class ErrorFixerController extends BasePlayerController implements OnLongBuffering {
    private static final String TAG = ErrorFixerController.class.getSimpleName();
    private static final long STREAM_END_THRESHOLD_MS = 180_000;
    private static final long VIDEO_END_THRESHOLD_MS = 3_000;
    private static final int MAX_SABR_ERROR_FIX_ATTEMPTS = 1;
    private static final int MAX_POTOKEN_SILENT_FIX_ATTEMPTS = 3;
    private static final int MAX_SILENT_SOURCE_ERROR_ATTEMPTS = 3;
    static final int LONG_BUFFERING_RELOAD_ONLY = 0;
    static final int LONG_BUFFERING_DNS_FIX = 1;
    static final int LONG_BUFFERING_SWITCH_CLIENT_SILENT = 2;
    static final int LONG_BUFFERING_SWITCH_CLIENT_TOAST = 3;
    static final int POTOKEN_ACTION_SWITCH_CLIENT_SILENT = 0;
    static final int POTOKEN_ACTION_SWITCH_CLIENT_NOW_SILENT = 1;
    static final int POTOKEN_ACTION_SWITCH_CLIENT_TOAST = 2;
    static final int POTOKEN_ACTION_FALLTHROUGH = 3;
    static final int SOURCE_ACTION_SWITCH_CLIENT_SILENT = 0;
    static final int SOURCE_ACTION_SWITCH_CLIENT_NOW_SILENT = 1;
    static final int SOURCE_ACTION_SWITCH_CLIENT_NOW_TOAST = 2;
    private final BufferingDetector mBufferingDetector = new BufferingDetector(this);
    private VideoLoaderController mVideoLoaderController;
    private String mSabrErrorFixVideoId;
    private int mSabrErrorFixAttempts;
    private String mPoTokenFixVideoId;
    private int mPoTokenFixAttempts;
    private String mSourceErrorFixVideoId;
    private int mSourceErrorFixAttempts;
    private String mStallRecoverVideoId;
    private int mStallRecoverAttempts;
    /** An error/stall fix was skipped because the device was offline; the player may be dead (ERROR state). */
    private static volatile boolean sErrorSkippedOffline;

    /** Lets the network-return handling (phone) know the player needs a restart. */
    public static boolean isErrorSkippedOffline() {
        return sErrorSkippedOffline;
    }

    @Override
    public void onInit() {
        mVideoLoaderController = getController(VideoLoaderController.class);
    }

    @Override
    public void onEngineError(int type, int rendererIndex, Throwable error) {
        if (isOfflineSkipFix("Player error occurred")) {
            return;
        }

        Log.e(TAG, "Player error occurred: %s. Trying to fix…", type);

        mBufferingDetector.reset();
        runEngineErrorAction(type, rendererIndex, error);
    }

    @Override
    public void onTickle() {
        handleTickleErrorsIfNeeded();
    }

    private void handleTickleErrorsIfNeeded() {
        // Handle only those errors that happened without a buffering
        if (getPlayer() == null || !getPlayer().getPlayWhenReady() || getPlayer().isPlaying() || mBufferingDetector.isBuffering()) {
            return;
        }

        handleUnthrownErrors();
    }

    @Override
    public void onLongBuffering() {
        if (getPlayer() == null || !getPlayer().getPlayWhenReady()) {
            return;
        }

        if (isOfflineSkipFix("Long buffering")) {
            return;
        }

        if (handleUnthrownErrors()) {
            return;
        }

        if (isStreamEnded() || isVideoNearEnd()) {
            // SABR may never deliver the tail of the last segment, so the engine never reaches STATE_ENDED.
            // Reloading here restarts the video from 0 (position near the end is treated as 'watched').
            getMainController().onPlayEnd();
        } else if (isOfflineVideo() && isSubtitlesEnabled()) {
            // Long loading subtitles cause hangs
            disableSubtitles();
            mVideoLoaderController.reloadVideo();
        } else if (isOfflineVideo() && !mBufferingDetector.isPlayable()) {
            int requiredEngine = PlayerTweaksData.PLAYER_DATA_SOURCE_OKHTTP;
            int customDns = PlayerTweaksData.DNS_TYPE_GOOGLE;
            boolean isCustomEngineEnabled = getPlayerTweaksData().getPlayerDataSource() == requiredEngine;
            boolean isCustomDnsEnabled = getPlayerTweaksData().getPreferredDnsType() == customDns;
            boolean isCustomDnsActive = isCustomEngineEnabled && isCustomDnsEnabled;
            int action = decideLongBufferingAction(
                    getPlayer().getPositionMs(),
                    isCustomDnsActive,
                    getPlayerTweaksData().isNetworkErrorFixingDisabled(),
                    mStallRecoverAttempts);
            mStallRecoverVideoId = getVideo() != null ? getVideo().videoId : null;
            mStallRecoverAttempts++;
            if (action == LONG_BUFFERING_DNS_FIX) {
                // Exclude possible PoToken errors. Upon resume there's no 60 sec PoToken attestation window, so a resumed video fails instantly.
                // Wrong DNS resolving could cause hanging at start
                // Do switch to only engine that respects custom DNS settings
                MessageHelpers.showLongMessage(getContext(), "Fixing incorrect DNS resolution. App restart needed...");
                getPlayerTweaksData().setPlayerDataSource(requiredEngine);
                getPlayerTweaksData().setPreferredDnsType(customDns);
                if (!isCustomDnsEnabled) {
                    // Restart app to reinit OkHttp internal objects
                    Utils.restartTheApp(getContext());
                } else {
                    mVideoLoaderController.restartEngine();
                }
            } else if (action == LONG_BUFFERING_SWITCH_CLIENT_TOAST) {
                // Also, some clients like ANDROID_REEL may just hang at start
                MessageHelpers.showLongMessage(getContext(), "Fixing stalled client...");
                YouTubeServiceManager.instance().switchNextClientNow();
                mVideoLoaderController.reloadVideo();
            } else if (action == LONG_BUFFERING_SWITCH_CLIENT_SILENT) {
                Log.w(TAG, "Silent client fallback after repeated start stall at position 0");
                YouTubeServiceManager.instance().invalidateFormatCache();
                YouTubeServiceManager.instance().switchNextClientNow();
                mVideoLoaderController.reloadVideo();
            } else {
                Log.w(TAG, "Silent format reload on long buffering (attempt=" + mStallRecoverAttempts + ")");
                YouTubeServiceManager.instance().invalidateFormatCache();
                mVideoLoaderController.reloadVideo();
            }
        } else {
            YouTubeServiceManager.instance().invalidateFormatCache();
            mVideoLoaderController.reloadVideo();
        }
    }

    /**
     * Decides recovery strategy when an offline/VOD video hits long buffering before playback begins.
     * When network-error auto-fixing is disabled (TubeTube phone default), never shows the scary
     * "Fixing stalled client..." toast or immediately thrashes YouTube clients on slow seeks/resumes:
     * first tries a clean format reload, and only silently switches client once if start at 0 ms
     * genuinely stalls twice in a row.
     */
    static int decideLongBufferingAction(
            long positionMs,
            boolean isCustomDnsActive,
            boolean isNetworkErrorFixingDisabled,
            int stallRecoverAttempts) {
        if (isNetworkErrorFixingDisabled) {
            if (positionMs == 0 && stallRecoverAttempts == 1) {
                return LONG_BUFFERING_SWITCH_CLIENT_SILENT;
            }
            return LONG_BUFFERING_RELOAD_ONLY;
        }
        if (positionMs == 0 && !isCustomDnsActive) {
            return LONG_BUFFERING_DNS_FIX;
        }
        return LONG_BUFFERING_SWITCH_CLIENT_TOAST;
    }

    @Override
    public void onBuffering() {
        mBufferingDetector.onStartBuffering();
    }

    @Override
    public void onSeekEnd() {
        mBufferingDetector.reset();
        // Only arm the long-buffering detector if playback is actually trying to play and isn't ready yet.
        // Never arm it while paused or after an instant in-buffer seek.
        if (getPlayer() != null && getPlayer().getPlayWhenReady() && !getPlayer().isPlaying()) {
            mBufferingDetector.onStartBuffering();
        }
    }

    @Override
    public void onPlay() {
        sErrorSkippedOffline = false;
        mBufferingDetector.onStopBuffering();
        mSabrErrorFixAttempts = 0;
        mStallRecoverAttempts = 0;
        mStallRecoverVideoId = null;
    }

    @Override
    public void onPause() {
        mBufferingDetector.onStopBuffering();
    }

    @Override
    public void onNewVideo(Video item) {
        sErrorSkippedOffline = false;
        String newVideoId = item != null ? item.videoId : null;
        // Preserve recovery counters across reloadVideo() of the same video so repeated PoToken /
        // source / stall failures escalate cleanly to a non-PoToken client instead of looping.
        if (newVideoId == null || !Helpers.equals(newVideoId, mStallRecoverVideoId)) {
            mStallRecoverAttempts = 0;
            mStallRecoverVideoId = null;
        }
        if (newVideoId == null || !Helpers.equals(newVideoId, mPoTokenFixVideoId)) {
            mPoTokenFixAttempts = 0;
            mPoTokenFixVideoId = null;
        }
        if (newVideoId == null || !Helpers.equals(newVideoId, mSourceErrorFixVideoId)) {
            mSourceErrorFixAttempts = 0;
            mSourceErrorFixVideoId = null;
        }
        mBufferingDetector.start();
    }

    @Override
    public void onFinish() {
        sErrorSkippedOffline = false;
        mStallRecoverAttempts = 0;
        mStallRecoverVideoId = null;
        mPoTokenFixAttempts = 0;
        mPoTokenFixVideoId = null;
        mSourceErrorFixAttempts = 0;
        mSourceErrorFixVideoId = null;
        mBufferingDetector.reset();
    }

    @Override
    public void onEngineReleased() {
        sErrorSkippedOffline = false;
        mStallRecoverAttempts = 0;
        mStallRecoverVideoId = null;
        mPoTokenFixAttempts = 0;
        mPoTokenFixVideoId = null;
        mSourceErrorFixAttempts = 0;
        mSourceErrorFixVideoId = null;
        mBufferingDetector.reset();
    }

    /**
     * No connectivity: every "fix" (reload loop, engine/client/DNS switching, app restart) is
     * pointless and some persist settings or restart the app. Leave the player as is; the
     * network-return handling (phone: NetworkResumeHelper) or the user restarts playback.
     */
    private boolean isOfflineSkipFix(String what) {
        if (getContext() != null && Utils.isOffline(getContext())) {
            Log.d(TAG, "%s while offline. Skipping the fix.", what);
            sErrorSkippedOffline = true;
            return true;
        }
        return false;
    }

    private void runEngineErrorAction(int type, int rendererIndex, Throwable error) {
        // Hide begin errors in embed mode (e.g. wrong date/time: unable to connect to...)
        if (isEmbedPlayer() && getPlayer() != null && getPlayer().getPositionMs() == 0) {
            getPlayer().finish();
            return;
        }

        // Url no longer works (e.g. live stream ended) or error on the last segment of a regular video.
        if (isStreamEnded() || isVideoNearEnd()) {
            getMainController().onPlayEnd();
            return;
        }

        // Unwrap ExoPlayer / Loader wrappers so deeply nested SABR errors (PoTokenError,
        // SabrReloadPlayerError, SabrBackoffError, SabrProtocolError) always reach SABR recovery.
        error = unwrapEngineError(error);

        if (applySabrErrorAction(error)) {
            return;
        }

        applyEngineErrorAction(type, rendererIndex, error);
    }

    static Throwable unwrapEngineError(Throwable error) {
        if (error == null) {
            return null;
        }
        Throwable cursor = error;
        for (int depth = 0; depth < 8 && cursor != null; depth++) {
            if (cursor instanceof SabrStreamError) {
                return cursor;
            }
            Throwable next = cursor.getCause();
            if (next == null || next == cursor) {
                break;
            }
            cursor = next;
        }
        return error.getCause() != null ? error.getCause() : error;
    }

    /**
     * Decides escalation strategy for {@link PoTokenError} (e.g. {@code PENDING} / {@code INVALID}).
     * On phone ({@code isNetworkErrorFixingDisabled == true}), silently refreshes PoToken cache on
     * attempt 1 and forces switching to subsequent clients (escaping PoToken-bound TV/TV_SAMSUNG to
     * VISIONOS/TV_DOWNGRADED) on attempts 2-3 without flashing "Lỗi phát không mong muốn".
     */
    static int decidePoTokenErrorAction(boolean isNetworkErrorFixingDisabled, int attemptNumber) {
        if (isNetworkErrorFixingDisabled) {
            if (attemptNumber <= 1) {
                return POTOKEN_ACTION_SWITCH_CLIENT_SILENT;
            }
            if (attemptNumber <= MAX_POTOKEN_SILENT_FIX_ATTEMPTS) {
                return POTOKEN_ACTION_SWITCH_CLIENT_NOW_SILENT;
            }
            return POTOKEN_ACTION_FALLTHROUGH;
        }
        return attemptNumber <= MAX_SABR_ERROR_FIX_ATTEMPTS
                ? POTOKEN_ACTION_SWITCH_CLIENT_TOAST
                : POTOKEN_ACTION_FALLTHROUGH;
    }

    /**
     * Decides recovery strategy for {@code ERROR_TYPE_SOURCE} with {@code RENDERER_INDEX_UNKNOWN}
     * (HTTP 403, SabrProtocolError, BrokenResponseError, transient CDN glitches).
     * On phone ({@code isNetworkErrorFixingDisabled == true}), silently falls back across clients
     * for up to 3 attempts instead of flashing "Lỗi nguồn không xác định" on the very first glitch.
     */
    static int decideUnknownSourceErrorAction(
            boolean isPlayable,
            boolean isNetworkErrorFixingDisabled,
            int attemptNumber) {
        if (isNetworkErrorFixingDisabled) {
            if (isPlayable && attemptNumber <= 1) {
                return SOURCE_ACTION_SWITCH_CLIENT_SILENT;
            }
            if (attemptNumber <= MAX_SILENT_SOURCE_ERROR_ATTEMPTS) {
                return SOURCE_ACTION_SWITCH_CLIENT_NOW_SILENT;
            }
            return SOURCE_ACTION_SWITCH_CLIENT_NOW_TOAST;
        }
        return !isPlayable
                ? SOURCE_ACTION_SWITCH_CLIENT_NOW_TOAST
                : SOURCE_ACTION_SWITCH_CLIENT_SILENT;
    }

    private boolean applySabrErrorAction(Throwable error) {
        Video video = getVideo();

        if (!(error instanceof SabrStreamError) || video == null) {
            return false;
        }

        boolean isMobileSilent = getPlayerTweaksData().isNetworkErrorFixingDisabled();

        if (error instanceof PoTokenError) {
            int attempt = nextPoTokenAttempt(video);
            int action = decidePoTokenErrorAction(isMobileSilent, attempt);
            if (action == POTOKEN_ACTION_FALLTHROUGH) {
                return false;
            }
            if (action == POTOKEN_ACTION_SWITCH_CLIENT_NOW_SILENT) {
                Log.w(TAG, "Silent PoToken client switchNow (attempt=%s, error=%s)", attempt, error.getMessage());
                YouTubeServiceManager.instance().invalidateFormatCache();
                YouTubeServiceManager.instance().switchNextClientNow();
            } else if (action == POTOKEN_ACTION_SWITCH_CLIENT_SILENT) {
                Log.w(TAG, "Silent PoToken cache refresh / client switch (attempt=%s, error=%s)", attempt, error.getMessage());
                YouTubeServiceManager.instance().invalidateFormatCache();
                YouTubeServiceManager.instance().switchNextClient();
            } else {
                YouTubeServiceManager.instance().switchNextClient();
                MessageHelpers.showLongMessage(getContext(), "%s. Attempt: %s", error.getMessage(), attempt);
            }
            mVideoLoaderController.reloadVideo();
            return true;
        }

        if (!(error instanceof SabrReloadPlayerError || error instanceof SabrBackoffError) || checkAttempts(video)) {
            return false;
        }

        if (error instanceof SabrReloadPlayerError) {
            // SABR server sent ReloadPlayerResponse. It won't send any media until the player response is re-fetched with the token.
            SabrReloadPlayerError reloadError = (SabrReloadPlayerError) error;
            YouTubeServiceManager.instance().reloadPlayerResponse(video.videoId, reloadError.reloadPlaybackToken);
        } else {
            // The server told us to back off, honor it instead of re-requesting
            // immediately - otherwise we burn exactly the waiting period the server asked for.
            // SABR may hang if the server issues a high backoffTime
            YouTubeServiceManager.instance().invalidateFormatCache();
        }

        if (isMobileSilent) {
            Log.w(TAG, "Silent SABR recovery (%s, attempt=%s)", error.getMessage(), mSabrErrorFixAttempts);
        } else {
            MessageHelpers.showLongMessage(getContext(), "%s. Attempt: %s", error.getMessage(), mSabrErrorFixAttempts);
        }
        mVideoLoaderController.reloadVideo();
        return true;
    }

    private int nextPoTokenAttempt(Video video) {
        if (!Helpers.equals(video.videoId, mPoTokenFixVideoId)) {
            mPoTokenFixVideoId = video.videoId;
            mPoTokenFixAttempts = 0;
        }
        return ++mPoTokenFixAttempts;
    }

    private int nextSourceErrorAttempt(Video video) {
        String videoId = video != null ? video.videoId : null;
        if (!Helpers.equals(videoId, mSourceErrorFixVideoId)) {
            mSourceErrorFixVideoId = videoId;
            mSourceErrorFixAttempts = 0;
        }
        return ++mSourceErrorFixAttempts;
    }

    private boolean checkAttempts(Video video) {
        if (!Helpers.equals(video.videoId, mSabrErrorFixVideoId)) {
            mSabrErrorFixVideoId = video.videoId;
            mSabrErrorFixAttempts = 0;
        }

        // Reload doesn't help. Fallback to the common error handling (switch the client).
        return ++mSabrErrorFixAttempts > MAX_SABR_ERROR_FIX_ATTEMPTS;
    }

    private void applyEngineErrorAction(int type, int rendererIndex, Throwable error) {
        boolean restartEngine = true;
        boolean showMessage = true;
        String errorContent = error != null ? error.getMessage() : null;
        String errorTitle = getErrorTitle(type, rendererIndex);
        String errorMessage = errorTitle + "\n" + errorContent;

        if (Helpers.startsWithAny(errorContent, "Unable to connect to")) {
            // No internet connection or WRONG DATE on the device
            // Recently this message starting to show for other unknown reasons
            if (!getPlayerTweaksData().isNetworkErrorFixingDisabled()) {
                switchNextEngine();
            }
        } else if (error instanceof OutOfMemoryError) {
            if (getPlayerTweaksData().getPlayerDataSource() == PlayerTweaksData.PLAYER_DATA_SOURCE_OKHTTP) {
                // OkHttp has memory leak problems
                enableFasterDataSource();
            } else if (getPlayerData().getVideoBufferType() == PlayerData.BUFFER_HIGH || getPlayerData().getVideoBufferType() == PlayerData.BUFFER_HIGHEST) {
                getPlayerData().setVideoBufferType(PlayerData.BUFFER_MEDIUM);
            } else {
                lowerVideoQuality(); // NOTE: restart engine required
            }
        } else if (Helpers.containsAny(errorContent, "Exception in CronetUrlRequest") && !getPlayerTweaksData().isNetworkErrorFixingDisabled()) {
            if (getVideo() != null && !getVideo().isLive) { // Finished live stream may provoke errors in Cronet
                getPlayerTweaksData().setPlayerDataSource(PlayerTweaksData.PLAYER_DATA_SOURCE_DEFAULT);
            } else {
                restartEngine = false;
            }
        } else if (type == PlayerEventListener.ERROR_TYPE_SOURCE && rendererIndex == PlayerEventListener.RENDERER_INDEX_UNKNOWN) {
            // NOTE: Starts with any (url deciphered incorrectly)
            // "Response code: 403" (poToken error, forbidden)
            // "Response code: 404" (not sure whether below helps)
            // "Response code: 503" (not sure whether below helps)
            // "Response code: 400" (not sure whether below helps)
            // "Response code: 429" (subtitle error, too many requests)
            // "Response code: 500" (subtitle error, generic server error)

            // NOTE: Fixing too many requests or network issues
            // NOTE: All these errors have unknown renderer (-1)
            // "Unable to connect to", "Invalid NAL length", "Response code: 421",
            // "Response code: 404", "Response code: 429", "Invalid integer size",
            // "Unexpected ArrayIndexOutOfBoundsException", "Unexpected IndexOutOfBoundsException"

            restartEngine = false;
            showMessage = false;

            boolean isGeneralError = Helpers.startsWithAny(errorContent, "Response code: 429", "Response code: 500");
            if (isGeneralError && isSubtitlesEnabled()) {
                disableSubtitles(); // Response code: 429
            } else if (isGeneralError && getPlayerTweaksData().isHighBitrateFormatsEnabled()) {
                getPlayerTweaksData().setHighBitrateFormatsEnabled(false); // Response code: 429
            } else {
                int sourceAttempt = nextSourceErrorAttempt(getVideo());
                int sourceAction = decideUnknownSourceErrorAction(
                        mBufferingDetector.isPlayable(),
                        getPlayerTweaksData().isNetworkErrorFixingDisabled(),
                        sourceAttempt);
                YouTubeServiceManager.instance().invalidateFormatCache();
                if (sourceAction == SOURCE_ACTION_SWITCH_CLIENT_NOW_TOAST) {
                    YouTubeServiceManager.instance().switchNextClientNow();
                    showMessage = true;
                } else if (sourceAction == SOURCE_ACTION_SWITCH_CLIENT_NOW_SILENT) {
                    Log.w(TAG, "Silent client fallback on source error (attempt=%s, error=%s)", sourceAttempt, errorContent);
                    YouTubeServiceManager.instance().switchNextClientNow();
                } else {
                    YouTubeServiceManager.instance().switchNextClient(); // Response code: 403
                }
            }
        } else if (type == PlayerEventListener.ERROR_TYPE_RENDERER && rendererIndex == PlayerEventListener.RENDERER_INDEX_SUBTITLE) {
            // "Response code: 429" (subtitle error)
            // "Response code: 500" (subtitle error)
            disableSubtitles();
            restartEngine = false;
        } else if (type == PlayerEventListener.ERROR_TYPE_RENDERER && rendererIndex == PlayerEventListener.RENDERER_INDEX_VIDEO) {
            getPlayerData().setTempVideoFormat(FormatItem.VIDEO_FHD_AVC_30);
            if (getPlayerTweaksData().isSWDecoderForced()) {
                getPlayerTweaksData().setSWDecoderForced(false);
            }
            // Keep restartEngine = true so VideoStateController.onNewVideo() does not wipe tempVideoFormat.
        } else if (type == PlayerEventListener.ERROR_TYPE_RENDERER && rendererIndex == PlayerEventListener.RENDERER_INDEX_AUDIO) {
            getPlayerData().setFormat(FormatItem.AUDIO_HQ_MP4A);
            restartEngine = false;
        } else if (type == PlayerEventListener.ERROR_TYPE_UNEXPECTED) {
            if (error instanceof PoTokenError) {
                YouTubeServiceManager.instance().invalidateFormatCache();
                YouTubeServiceManager.instance().switchNextClientNow();
                restartEngine = false;
            } else if (error instanceof NullPointerException) {
                // SABR extractor throws NPE on subtitle error
                // NOTE: the engine should be restarted
                disableSubtitles();
            } else if (Helpers.startsWithAny(errorContent,
                    "Buffer too small", "Invalid to call at Released state; only valid in executing state")) {
                // IllegalStateException: Buffer too small (5242880 < 7208383)
                // NOTE: The bug. Avoid calling reloadVideo() after lowering the quality.
                // This will change current format to 'Disabled'. Do restartEngine() instead.
                lowerVideoQuality(); // NOTE: restart engine required
            }
        }

        if (showMessage) {
            MessageHelpers.showLongMessage(getContext(), errorMessage);
            if (getPlayer() != null && !getPlayerTweaksData().isNetworkErrorFixingDisabled()) {
                getPlayer().setTitle(errorContent);
            }
        }

        if (restartEngine) {
            mVideoLoaderController.restartEngine();
        } else {
            // Need at least to reload the video because the player becomes idle after error
            mVideoLoaderController.reloadVideo();
        }
    }

    @SuppressLint("StringFormatMatches")
    private String getErrorTitle(int type, int rendererIndex) {
        String errorTitle;
        int msgResId;

        switch (type) {
            // Some ciphered data could be outdated.
            // Might happen when the app wasn't used quite a long time.
            case PlayerEventListener.ERROR_TYPE_SOURCE:
                switch (rendererIndex) {
                    case PlayerEventListener.RENDERER_INDEX_VIDEO:
                        msgResId = R.string.msg_player_error_video_source;
                        break;
                    case PlayerEventListener.RENDERER_INDEX_AUDIO:
                        msgResId = R.string.msg_player_error_audio_source;
                        break;
                    case PlayerEventListener.RENDERER_INDEX_SUBTITLE:
                        msgResId = R.string.msg_player_error_subtitle_source;
                        break;
                    default:
                        msgResId = R.string.unknown_source_error;
                }
                errorTitle = getContext().getString(msgResId);
                break;
            case PlayerEventListener.ERROR_TYPE_RENDERER:
                switch (rendererIndex) {
                    case PlayerEventListener.RENDERER_INDEX_VIDEO:
                        msgResId = R.string.msg_player_error_video_renderer;
                        break;
                    case PlayerEventListener.RENDERER_INDEX_AUDIO:
                        msgResId = R.string.msg_player_error_audio_renderer;
                        break;
                    case PlayerEventListener.RENDERER_INDEX_SUBTITLE:
                        msgResId = R.string.msg_player_error_subtitle_renderer;
                        break;
                    default:
                        msgResId = R.string.unknown_renderer_error;
                }
                errorTitle = getContext().getString(msgResId);
                break;
            case PlayerEventListener.ERROR_TYPE_UNEXPECTED:
                errorTitle = getContext().getString(R.string.player_unexpected_error);
                break;
            default:
                errorTitle = getContext().getString(R.string.msg_player_error, type);
                break;
        }

        return errorTitle;
    }

    public void runFormatErrorAction(Throwable error) {
        if (getPlayer() == null) {
            return;
        }

        if (isOfflineSkipFix("Format loading error")) {
            return;
        }

        if (isEmbedPlayer()) {
            getPlayer().finish();
            return;
        }

        String message = error.getMessage();
        String className = error.getClass().getSimpleName();
        String fullMsg = String.format("loadFormatInfo error: %s: %s", className, Utils.getStackTraceAsString(error));
        Log.e(TAG, fullMsg);

        if (!Helpers.containsAny(message, "fromNullable result is null")) {
            MessageHelpers.showLongMessage(getContext(), fullMsg);
            if (getPlayer() != null && !getPlayerTweaksData().isNetworkErrorFixingDisabled()) {
                getPlayer().setTitle(fullMsg);
            }
        }

        if (!getPlayerTweaksData().isNetworkErrorFixingDisabled()
                && Utils.fixRetrofitErrors(getContext(), error)) {
            return;
        }

        if (Helpers.containsAny(message, "Unexpected token", "Syntax error", "invalid argument") || // temporal fix
                Helpers.equalsAny(className, "PoTokenException", "BadWebViewException")) {
            YouTubeServiceManager.instance().switchNextClient();
            mVideoLoaderController.reloadVideo();
        } else if (Helpers.containsAny(message, "is not defined")) {
            YouTubeServiceManager.instance().invalidateCache();
            mVideoLoaderController.reloadVideo();
        } else {
            Log.e(TAG, "Probably no internet connection");
            mVideoLoaderController.reloadVideo();
        }
    }

    /**
     * Bad idea. Faster source is different among devices
     */
    private void enableFasterDataSource() {
        if (isFasterDataSourceEnabled()) {
            return;
        }

        getPlayerTweaksData().setPlayerDataSource(Utils.getFasterDataSource());
    }

    /**
     * Bad idea. Faster source is different among devices
     */
    private boolean isFasterDataSourceEnabled() {
        int fasterDataSource = Utils.getFasterDataSource();
        return getPlayerTweaksData().getPlayerDataSource() == fasterDataSource;
    }

    private void switchNextEngine() {
        getPlayerTweaksData().setPlayerDataSource(getNextEngine());
    }

    private int getNextEngine() {
        int currentEngine = getPlayerTweaksData().getPlayerDataSource();
        Integer[] engineList = Utils.skipCronet() ?
                new Integer[] { PlayerTweaksData.PLAYER_DATA_SOURCE_DEFAULT, PlayerTweaksData.PLAYER_DATA_SOURCE_OKHTTP } :
                new Integer[] { PlayerTweaksData.PLAYER_DATA_SOURCE_CRONET, PlayerTweaksData.PLAYER_DATA_SOURCE_DEFAULT, PlayerTweaksData.PLAYER_DATA_SOURCE_OKHTTP };
        return Helpers.getNextValue(engineList, currentEngine);
    }

    private boolean isSubtitlesEnabled() {
        return getPlayer() != null && !FormatItem.SUBTITLE_NONE.equals(getPlayer().getSubtitleFormat());
    }

    private void disableSubtitles() {
        getPlayerData().setSubtitlesPerChannelEnabled(false); // Important!
        getPlayerData().setFormat(FormatItem.SUBTITLE_NONE);
    }

    private boolean isStreamEnded() {
        if (getPlayer() == null || getVideo() == null || !getVideo().isLiveEnd) {
            return false;
        }

        long durationMs = getPlayer().getDurationMs();
        return durationMs > 0 && durationMs - getPlayer().getPositionMs() < STREAM_END_THRESHOLD_MS;
    }

    private boolean isVideoNearEnd() {
        if (getPlayer() == null || !isOfflineVideo()) {
            return false;
        }

        long durationMs = getPlayer().getDurationMs();
        return durationMs > 0 && durationMs - getPlayer().getPositionMs() < VIDEO_END_THRESHOLD_MS;
    }

    private boolean isOfflineVideo() {
        if (getPlayer() == null || getVideo() == null) {
            return false;
        }

        return !getVideo().isLive && !getVideo().isLiveEnd;
    }

    /**
     * NOTE: The bug. Avoid calling reloadVideo() after lowering the quality.<br/>
     * This will change current format to 'Disabled'. Do reloadEngine() instead.
     */
    private void lowerVideoQuality() {
        if (getPlayer() == null) {
            return;
        }

        List<FormatItem> videoFormats = getPlayer().getVideoFormats();

        if (videoFormats == null) {
            return;
        }

        FormatItem videoFormat = getPlayer().getVideoFormat();
        if (videoFormat == null) {
            return;
        }

        // Limit by 720p
        if (Math.max(videoFormat.getWidth(), videoFormat.getHeight()) <= 1280) {
            return;
        }

        int idx = videoFormats.indexOf(videoFormat);
        int nextIdx = idx + 1;

        if (videoFormats.size() > nextIdx) {
            FormatItem formatItem = videoFormats.get(nextIdx);
            // This helps to persist the format between engine restart
            getPlayerData().setTempVideoFormat(formatItem);
        }
    }

    private boolean handleUnthrownErrors() {
        if (getPlayer() == null) {
            return false;
        }

        Throwable error = getPlayer().getUnthrownError();

        if (error != null) {
            if (isOfflineSkipFix("Unthrown error")) {
                return true;
            }

            if (error instanceof PoTokenError && getPlayer().getPositionMs() < 58_000) {
                return true;
            }

            runEngineErrorAction(PlayerEventListener.ERROR_TYPE_UNEXPECTED, PlayerEventListener.RENDERER_INDEX_UNKNOWN, error);
            return true;
        }

        return false;
    }
}
