package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.smartyoutubetv2.common.app.models.playback.manager.PlayerConstants;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.views.PlaybackView;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;
import com.liskovsoft.smartyoutubetv2.tv.R;

/**
 * YouTube-style Sleep Timer for phone playback:
 * - Timed countdowns (15 / 30 / 45 / 60 minutes) using monotonic {@link SystemClock#elapsedRealtime()}
 * - "End of video" mode (pauses cleanly after the current video finishes)
 */
public final class SleepTimerController {
    public static final int MODE_OFF = 0;
    public static final int MODE_END_OF_VIDEO = -1;

    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static long sDeadlineElapsedMs;
    private static boolean sEndOfVideo;
    private static int sSavedPlaybackMode = -1;
    private static String sArmedVideoId;
    private static Context sAppContext;

    private static final Runnable sExpireRunnable = SleepTimerController::onTimerExpired;

    private SleepTimerController() {}

    /** Arms a countdown timer in minutes, or MODE_END_OF_VIDEO, or MODE_OFF to cancel. */
    public static void setTimer(@NonNull Context context, int minutesOrMode, @Nullable String currentVideoId) {
        sAppContext = context.getApplicationContext();
        cancelInternal(true);

        if (minutesOrMode == MODE_OFF) {
            return;
        }
        if (minutesOrMode == MODE_END_OF_VIDEO) {
            sEndOfVideo = true;
            sArmedVideoId = currentVideoId;
            PlayerData pd = PlayerData.instance(sAppContext);
            sSavedPlaybackMode = pd.getPlaybackMode();
            pd.setPlaybackMode(PlayerConstants.PLAYBACK_MODE_PAUSE);
            return;
        }
        if (minutesOrMode > 0) {
            long delayMs = minutesOrMode * 60_000L;
            sDeadlineElapsedMs = SystemClock.elapsedRealtime() + delayMs;
            sMain.postDelayed(sExpireRunnable, delayMs);
        }
    }

    public static void cancel() {
        cancelInternal(true);
    }

    private static void cancelInternal(boolean restorePlaybackMode) {
        sMain.removeCallbacks(sExpireRunnable);
        sDeadlineElapsedMs = 0L;
        if (sEndOfVideo && restorePlaybackMode && sSavedPlaybackMode >= 0 && sAppContext != null) {
            PlayerData.instance(sAppContext).setPlaybackMode(sSavedPlaybackMode);
        }
        sEndOfVideo = false;
        sArmedVideoId = null;
        sSavedPlaybackMode = -1;
    }

    /** Called when a new video starts so "End of video" restores the prior playback mode cleanly. */
    public static void onVideoChanged(@Nullable String videoId) {
        if (!sEndOfVideo) {
            return;
        }
        if (sArmedVideoId != null && videoId != null && !sArmedVideoId.equals(videoId)) {
            cancelInternal(true);
        } else if (sArmedVideoId == null && videoId != null) {
            sArmedVideoId = videoId;
        }
    }

    public static boolean isActive() {
        return sEndOfVideo || remainingMs() > 0L;
    }

    public static boolean isEndOfVideo() {
        return sEndOfVideo;
    }

    public static long remainingMs() {
        return computeRemainingMs(sDeadlineElapsedMs, SystemClock.elapsedRealtime());
    }

    static long computeRemainingMs(long deadlineElapsedMs, long nowElapsedMs) {
        if (deadlineElapsedMs <= 0L) {
            return 0L;
        }
        return Math.max(0L, deadlineElapsedMs - nowElapsedMs);
    }

    static int formatRemainingMinutes(long remainingMs) {
        if (remainingMs <= 0L) {
            return 0;
        }
        return (int) Math.max(1L, (remainingMs + 59_999L) / 60_000L);
    }

    @NonNull
    public static String statusLabel(@NonNull Context context) {
        if (sEndOfVideo) {
            return context.getString(R.string.mobile_sleep_timer_end_of_video);
        }
        long rem = remainingMs();
        if (rem > 0L) {
            return context.getString(R.string.mobile_sleep_timer_remaining, formatRemainingMinutes(rem));
        }
        return context.getString(R.string.mobile_sleep_timer_off);
    }

    private static void onTimerExpired() {
        sDeadlineElapsedMs = 0L;
        if (sAppContext == null) {
            return;
        }
        PlaybackView player = PlaybackPresenter.instance(sAppContext).getPlayer();
        if (player != null && player.isEngineInitialized() && player.getPlayWhenReady()) {
            player.setPlayWhenReady(false);
            Toast.makeText(sAppContext, R.string.mobile_sleep_timer_paused, Toast.LENGTH_LONG).show();
        }
    }
}
