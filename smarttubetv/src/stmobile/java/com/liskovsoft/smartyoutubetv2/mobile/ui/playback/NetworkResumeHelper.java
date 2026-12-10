package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Build.VERSION;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.RequiresApi;

import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.liskovsoft.smartyoutubetv2.mobile.ui.playback.NetworkResumePolicy.Action;

/**
 * Resumes playback from the same position once the network returns after a drop (wifi lost,
 * tunnel, airplane toggle). Owned by the playback fragment: started in onStart, stopped in
 * onDestroy (NOT onStop, so background audio and the mini-player keep recovering while the
 * activity is stopped; every decision re-checks that the engine is alive and wants to play).
 * Decisions live in {@link NetworkResumePolicy}.
 *
 * Does not touch upstream's error handling: it observes connectivity only, so non-network errors
 * can never start a retry loop. Everything runs on the main thread.
 */
final class NetworkResumeHelper {
    private static final String TAG = NetworkResumeHelper.class.getSimpleName();
    /** Ignore sub-second drops, e.g. a wifi to cellular handover. */
    private static final long LOSS_DEBOUNCE_MS = 1_500;
    private static final long REPAUSE_TICK_MS = 300;
    private static final int REPAUSE_MAX_TICKS = 50;

    interface Host {
        Context getContext();
        boolean isEngineActive();
        boolean getPlayWhenReady();
        boolean isPlaying();
        /** An error fix was skipped while offline (common/ErrorFixerController) and is still pending. */
        boolean isErrorSkipped();
        void pause();
        /** Restart the engine; position is preserved by the engine restart. */
        void restartEngine();
        void showHint(int stringResId);
    }

    private final Host mHost;
    private final NetworkResumePolicy mPolicy = new NetworkResumePolicy();
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private Context mAppContext;
    private ConnectivityManager mManager;
    private Object mCallback; // ConnectivityManager.NetworkCallback on API 21+ (Object avoids Dalvik VerifyError on API 17-19)
    private BroadcastReceiver mReceiver; // API < 21
    private boolean mNetworkUp = true;
    private boolean mStarted;

    private final Runnable mLossRunnable = this::handleLoss;
    private final Runnable mCheckRunnable = this::handleCheck;
    private final Runnable mRepauseRunnable = this::handleRepause;
    private int mRepauseTicks;

    NetworkResumeHelper(Host host) {
        mHost = host;
    }

    void start() {
        if (mStarted) {
            return;
        }
        Context context = mHost.getContext();
        if (context == null) {
            return;
        }
        try {
            mAppContext = context.getApplicationContext();
            mManager = (ConnectivityManager) mAppContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (mManager == null) {
                return;
            }
            mNetworkUp = isOnline();
            if (VERSION.SDK_INT >= 21) {
                mCallback = Api21.register(mManager, this);
            } else {
                mReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, Intent intent) {
                        onConnectivityChanged(isOnline());
                    }
                };
                mAppContext.registerReceiver(mReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
            }
            mStarted = true;
        } catch (RuntimeException e) { // missing permission / OEM quirks: feature simply stays off
            Log.e(TAG, "Network resume disabled: %s", e.getMessage());
            mCallback = null;
            mReceiver = null;
        }
    }

    void stop() {
        mHandler.removeCallbacksAndMessages(null);
        mPolicy.reset();
        mPolicy.clearPauseAfterRestart();
        if (!mStarted) {
            return;
        }
        mStarted = false;
        try {
            if (mCallback != null && mManager != null && VERSION.SDK_INT >= 21) {
                Api21.unregister(mManager, mCallback);
            }
            if (mReceiver != null && mAppContext != null) {
                mAppContext.unregisterReceiver(mReceiver);
            }
        } catch (RuntimeException e) {
            // already unregistered
        }
        mCallback = null;
        mReceiver = null;
    }

    private boolean isOnline() {
        NetworkInfo info = mManager != null ? mManager.getActiveNetworkInfo() : null;
        return info != null && info.isConnected();
    }

    /** Any thread. */
    private void onConnectivityChanged(boolean up) {
        mHandler.post(() -> {
            if (!mStarted || up == mNetworkUp) {
                return;
            }
            mNetworkUp = up;
            if (up) {
                mHandler.removeCallbacks(mLossRunnable); // blip: never became an outage
                if (mPolicy.onNetworkAvailable(mHost.isEngineActive(), mHost.isErrorSkipped()) == Action.SCHEDULE_CHECK) {
                    schedule(NetworkResumePolicy.GRACE_MS);
                }
            } else {
                mHandler.removeCallbacks(mCheckRunnable);
                mHandler.postDelayed(mLossRunnable, LOSS_DEBOUNCE_MS);
            }
        });
    }

    private void handleLoss() {
        if (mNetworkUp) {
            return;
        }
        if (mPolicy.onNetworkLost(mHost.isEngineActive(), engineWantsPlay(), mHost.isErrorSkipped()) == Action.SHOW_WAITING) {
            mHost.showHint(R.string.mobile_net_waiting);
        }
    }

    private void handleCheck() {
        boolean active = mHost.isEngineActive();
        Action action = mPolicy.onCheck(active, active && mHost.getPlayWhenReady(), active && mHost.isPlaying(), mNetworkUp,
                active && mHost.isErrorSkipped());
        switch (action) {
            case SHOW_RECONNECTED:
                mHost.showHint(R.string.mobile_net_reconnected);
                break;
            case RESTART:
                Log.d(TAG, "Network is back, restarting the engine (attempt %s)", mPolicy.getAttempts());
                mHost.restartEngine();
                schedule(NetworkResumePolicy.backoffMs(mPolicy.getAttempts() - 1));
                if (mPolicy.shouldPauseAfterRestart()) {
                    mRepauseTicks = 0;
                    mHandler.removeCallbacks(mRepauseRunnable);
                    mHandler.postDelayed(mRepauseRunnable, REPAUSE_TICK_MS);
                }
                break;
            case GIVE_UP:
                mHost.showHint(R.string.mobile_net_gave_up);
                break;
            default:
                break;
        }
    }

    /**
     * The user had paused when the player died. The reloaded video autoplays, so pause it again
     * as soon as the new engine is up (bounded; stays paused and playable).
     */
    private void handleRepause() {
        if (mHost.isEngineActive() && mHost.getPlayWhenReady()) {
            mHost.pause();
            mPolicy.clearPauseAfterRestart();
            return;
        }
        if (++mRepauseTicks < REPAUSE_MAX_TICKS) {
            mHandler.postDelayed(mRepauseRunnable, REPAUSE_TICK_MS);
        } else {
            mPolicy.clearPauseAfterRestart();
        }
    }

    /** The user pressed play. Shows the waiting hint offline, or recovers a dead player at once. */
    void onPlayRequested() {
        mHandler.removeCallbacks(mRepauseRunnable);
        mPolicy.clearPauseAfterRestart();
        if (!mStarted) {
            return;
        }
        boolean errorSkipped = mHost.isErrorSkipped();
        if (!mNetworkUp) {
            mHost.showHint(R.string.mobile_net_waiting);
            return;
        }
        if (mPolicy.onPlayRequested(mHost.isEngineActive(), errorSkipped, true) == Action.SCHEDULE_CHECK) {
            schedule(0);
        }
    }

    private boolean engineWantsPlay() {
        return mHost.isEngineActive() && mHost.getPlayWhenReady();
    }

    private void schedule(long delayMs) {
        mHandler.removeCallbacks(mCheckRunnable);
        mHandler.postDelayed(mCheckRunnable, delayMs);
    }

    /** Isolated API 21+ helper so Dalvik (API 17-19) never verifies NetworkCallback at class-load time. */
    @RequiresApi(21)
    private static final class Api21 {
        static Object register(ConnectivityManager manager, NetworkResumeHelper helper) {
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(android.net.Network network) {
                    helper.onConnectivityChanged(true);
                }

                @Override
                public void onLost(android.net.Network network) {
                    // API 24+: default-network callback, so a loss means no connectivity (a handover is
                    // followed by onAvailable and absorbed by the debounce). API 21-23: any network
                    // may drop while another stays up, so ask the manager.
                    helper.onConnectivityChanged(VERSION.SDK_INT >= 24 ? false : helper.isOnline());
                }
            };
            if (VERSION.SDK_INT >= 24) {
                manager.registerDefaultNetworkCallback(cb);
            } else {
                manager.registerNetworkCallback(new android.net.NetworkRequest.Builder()
                        .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb);
            }
            return cb;
        }

        static void unregister(ConnectivityManager manager, Object callback) {
            manager.unregisterNetworkCallback((ConnectivityManager.NetworkCallback) callback);
        }
    }
}
