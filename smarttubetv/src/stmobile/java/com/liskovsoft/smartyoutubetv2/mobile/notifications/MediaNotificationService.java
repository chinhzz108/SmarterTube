package com.liskovsoft.smartyoutubetv2.mobile.notifications;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaControllerCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.media.app.NotificationCompat.MediaStyle;

import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.mobile.ui.playback.MobilePlaybackActivity;
import com.liskovsoft.smartyoutubetv2.tv.R;

/**
 * Foreground service behind the phone's media notification (shade, lockscreen and, on
 * Android 13+, the media carousel). It also keeps the process alive for background audio.
 *
 * The notification lives exactly as long as the player's MediaSession: {@link #start} when the
 * session is created (and again on every video change), {@link #stop} when it is released.
 * A notification left behind with a dead session token renders as a plain card with no controls.
 *
 * Tapping opens the player; the prev / play-pause / next actions route back here and go through
 * the session's transport controls, the same path a headset button takes. Android 13+ draws its
 * own controls and seek bar from the session, older versions use these actions.
 */
public class MediaNotificationService extends Service {
    private static final String TAG = MediaNotificationService.class.getSimpleName();
    private static final int NOTIFICATION_ID = 10042;
    private static final String CHANNEL_ID = "com.codesculptor.smartertube_media";
    private static final String EXTRA_SESSION_TOKEN = "media_session_token";
    private static final String ACTION_UPDATE = "smartertube.media.UPDATE";
    private static final String ACTION_PREVIOUS = "smartertube.media.PREVIOUS";
    private static final String ACTION_PLAY_PAUSE = "smartertube.media.PLAY_PAUSE";
    private static final String ACTION_NEXT = "smartertube.media.NEXT";
    private static final long WAKE_LOCK_TIMEOUT_MS = 60L * 60L * 1000L; // 1h safety cap, renewed per track
    private static volatile MediaNotificationService sActiveInstance;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private MediaControllerCompat mController;
    private PowerManager.WakeLock mWakeLock;
    private WifiManager.WifiLock mWifiLock;
    private boolean mLastPlaying;
    private volatile boolean mInForeground;
    private volatile boolean mRebinding;
    private final Runnable mRebindTimeout = () -> {
        if (mRebinding) {
            mRebinding = false;
            stopSelfCompletely();
        }
    };

    private final MediaControllerCompat.Callback mCallback = new MediaControllerCompat.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackStateCompat state) {
            // Position ticks also land here; only the play/pause icon and wake locks depend on state.
            boolean playing = isPlaying();
            if (playing != mLastPlaying) {
                updatePlaybackLocks(mInForeground && playing);
                postNotification();
            }
        }

        @Override
        public void onMetadataChanged(MediaMetadataCompat metadata) {
            updatePlaybackLocks(mInForeground && isPlaying());
            postNotification();
        }

        @Override
        public void onSessionDestroyed() {
            // During restartEngine() in background, the old MediaSession is released right before
            // the replacement session binds in-place; keep the foreground service alive across swap.
            if (mRebinding) {
                return;
            }
            stopSelfCompletely();
        }
    };

    /** Post (or refresh) the notification for the player's MediaSession. */
    public static void start(Context context, MediaSessionCompat.Token token) {
        if (context == null || token == null) {
            return;
        }
        // If already running in foreground (e.g. background autoplay advancing to next track),
        // update metadata in place without calling startForegroundService() from the background.
        MediaNotificationService active = sActiveInstance;
        if (active != null && active.mInForeground) {
            active.mMain.post(() -> {
                if (active.mInForeground) {
                    active.bindController(token);
                    active.updatePlaybackLocks(active.isPlaying());
                    active.postNotification();
                }
            });
            return;
        }
        Intent intent = new Intent(context, MediaNotificationService.class)
                .setAction(ACTION_UPDATE)
                .putExtra(EXTRA_SESSION_TOKEN, token);
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (Exception e) {
            // ForegroundServiceStartNotAllowedException: app already in the background (Android 12+)
            Log.e(TAG, "Can't start media notification: %s", e.getMessage());
        }
    }

    /**
     * Marks the active foreground service as waiting for a replacement MediaSession during
     * {@code restartEngine()} so Android 12+ never drops the foreground service and fails to
     * restart it with {@code ForegroundServiceStartNotAllowedException}.
     */
    public static void prepareForRebind() {
        MediaNotificationService active = sActiveInstance;
        if (active != null && active.mInForeground) {
            active.mRebinding = true;
            active.mMain.removeCallbacks(active.mRebindTimeout);
            active.mMain.postDelayed(active.mRebindTimeout, 5_000L);
        }
    }

    /** The MediaSession is gone: remove the notification and stop the service. */
    public static void stop(Context context) {
        MediaNotificationService active = sActiveInstance;
        if (active != null) {
            active.mRebinding = false;
            active.mMain.removeCallbacks(active.mRebindTimeout);
            active.mInForeground = false;
        }
        sActiveInstance = null;
        if (context != null) {
            context.stopService(new Intent(context, MediaNotificationService.class));
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sActiveInstance = this;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;

        if (ACTION_UPDATE.equals(action)) {
            MediaSessionCompat.Token token = intent.getParcelableExtra(EXTRA_SESSION_TOKEN);
            if (token == null) {
                stopSelfCompletely();
                return START_NOT_STICKY;
            }
            bindController(token);
            try {
                Notification notification = createNotification();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIFICATION_ID, notification);
                }
                mInForeground = true;
                updatePlaybackLocks(isPlaying());
            } catch (Exception e) {
                // ForegroundServiceStartNotAllowedException (Android 12+) — stop cleanly so Android
                // never throws ForegroundServiceDidNotStartInTimeException.
                Log.e(TAG, "startForeground failed: %s", e.getMessage());
                stopSelfCompletely();
                return START_NOT_STICKY;
            }
        } else if (mController == null) {
            // Restarted without a session (process recreated) or a stale action: nothing to show.
            stopSelfCompletely();
        } else if (ACTION_PREVIOUS.equals(action)) {
            mController.getTransportControls().skipToPrevious();
        } else if (ACTION_NEXT.equals(action)) {
            mController.getTransportControls().skipToNext();
        } else if (ACTION_PLAY_PAUSE.equals(action)) {
            if (isPlaying()) {
                mController.getTransportControls().pause();
            } else {
                mController.getTransportControls().play();
            }
        }

        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        mInForeground = false;
        if (sActiveInstance == this) {
            sActiveInstance = null;
        }
        mMain.removeCallbacksAndMessages(null);
        updatePlaybackLocks(false);
        unbindController();
        // Releasing the session fires a last state change that re-posts the card with notify();
        // that copy outlives the foreground service unless it's cancelled here.
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            try {
                manager.cancel(NOTIFICATION_ID);
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }

    private void bindController(MediaSessionCompat.Token token) {
        mRebinding = false;
        mMain.removeCallbacks(mRebindTimeout);
        if (mController != null && token.equals(mController.getSessionToken())) {
            return;
        }

        unbindController();
        mController = new MediaControllerCompat(this, token);
        mController.registerCallback(mCallback);
    }

    private void unbindController() {
        if (mController != null) {
            mController.unregisterCallback(mCallback);
            mController = null;
        }
    }

    private void stopSelfCompletely() {
        mRebinding = false;
        mMain.removeCallbacks(mRebindTimeout);
        mInForeground = false;
        updatePlaybackLocks(false);
        unbindController();
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    private boolean isPlaying() {
        PlaybackStateCompat state = mController != null ? mController.getPlaybackState() : null;
        return state != null && (state.getState() == PlaybackStateCompat.STATE_PLAYING
                || state.getState() == PlaybackStateCompat.STATE_BUFFERING);
    }

    /**
     * Holds a partial CPU wake lock and low-latency Wi-Fi lock strictly while background audio is
     * actively playing or buffering so Android Doze and Wi-Fi power-save never stall next-track
     * audio streaming. Released immediately whenever playback pauses or the service stops.
     */
    @SuppressWarnings("deprecation")
    private void updatePlaybackLocks(boolean active) {
        if (active) {
            try {
                if (mWakeLock == null) {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    if (pm != null) {
                        mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TubeTube:BgAudioWake");
                        mWakeLock.setReferenceCounted(false);
                    }
                }
                if (mWakeLock != null) {
                    mWakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
                }
            } catch (Throwable e) {
                Log.w(TAG, "WakeLock acquire skipped: %s", e.getMessage());
            }
            try {
                if (mWifiLock == null) {
                    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                    if (wm != null) {
                        int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                                ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                                : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                        mWifiLock = wm.createWifiLock(mode, "TubeTube:BgAudioWifi");
                        mWifiLock.setReferenceCounted(false);
                    }
                }
                if (mWifiLock != null && !mWifiLock.isHeld()) {
                    mWifiLock.acquire();
                }
            } catch (Throwable e) {
                Log.w(TAG, "WifiLock acquire skipped: %s", e.getMessage());
            }
        } else {
            try {
                if (mWakeLock != null && mWakeLock.isHeld()) {
                    mWakeLock.release();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (mWifiLock != null && mWifiLock.isHeld()) {
                    mWifiLock.release();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void postNotification() {
        if (mController == null) {
            return;
        }

        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        try {
            manager.notify(NOTIFICATION_ID, createNotification());
        } catch (RuntimeException e) {
            Log.e(TAG, "postNotification failed: %s", e.getMessage());
        }
    }

    private Notification createNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW);
                manager.createNotificationChannel(channel);
            }
        }

        // The presenter's video is always current (its title fills in once details load); session
        // metadata is only rebuilt on player events. Then fall back to the app name.
        CharSequence title = null;
        CharSequence author = null;
        Video video = PlaybackPresenter.instance(getApplicationContext()).getVideo();
        if (video != null) {
            title = video.getTitleFull();
            author = video.getAuthor();
        }
        MediaMetadataCompat metadata = mController.getMetadata();
        if (title == null && metadata != null) {
            title = metadata.getText(MediaMetadataCompat.METADATA_KEY_TITLE);
            author = metadata.getText(MediaMetadataCompat.METADATA_KEY_ARTIST);
        }
        if (title == null) {
            title = getString(R.string.app_name);
        }

        mLastPlaying = isPlaying();

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_small)
                .setContentTitle(title)
                .setContentText(author)
                .setContentIntent(createContentIntent())
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(android.R.drawable.ic_media_previous, getString(R.string.media_notification_previous),
                        createActionIntent(ACTION_PREVIOUS))
                .addAction(mLastPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        getString(mLastPlaying ? R.string.media_notification_pause : R.string.media_notification_play),
                        createActionIntent(ACTION_PLAY_PAUSE))
                .addAction(android.R.drawable.ic_media_next, getString(R.string.media_notification_next),
                        createActionIntent(ACTION_NEXT))
                .setStyle(new MediaStyle()
                        .setMediaSession(mController.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));

        return builder.build();
    }

    /** Brings the running player to the front (singleTop, so the existing instance is reused). */
    private PendingIntent createContentIntent() {
        PendingIntent sessionActivity = mController.getSessionActivity();
        if (sessionActivity != null) {
            return sessionActivity;
        }

        return createActivityIntent(this);
    }

    /** The player activity as a tap target; also set as the MediaSession's session activity. */
    public static PendingIntent createActivityIntent(Context context) {
        Intent intent = new Intent(context, MobilePlaybackActivity.class)
                .putExtra(com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer.MiniPlayerTasks.EXTRA_EXPAND, true)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, 0, intent, pendingIntentFlags());
    }

    private PendingIntent createActionIntent(String action) {
        Intent intent = new Intent(this, MediaNotificationService.class).setAction(action);
        return PendingIntent.getService(this, action.hashCode(), intent, pendingIntentFlags());
    }

    private static int pendingIntentFlags() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return flags;
    }
}
