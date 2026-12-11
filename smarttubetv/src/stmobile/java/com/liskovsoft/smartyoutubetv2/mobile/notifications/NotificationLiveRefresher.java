package com.liskovsoft.smartyoutubetv2.mobile.notifications;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.mediaserviceinterfaces.ContentService;
import com.liskovsoft.mediaserviceinterfaces.ServiceManager;
import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItem;
import com.liskovsoft.sharedutils.rx.RxHelper;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileNotificationPrefs;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.reactivex.disposables.Disposable;

/**
 * Fast, non-blocking live Notifications refresher.
 *
 * Fetches the Subscriptions uploads feed asynchronously with a strict 8-second timeout, updates
 * {@link MobileNotificationPrefs} off the main thread (preserving existing pickup timestamps and
 * syncing seen IDs so background polling doesn't fire duplicate alerts), and notifies the UI.
 */
public final class NotificationLiveRefresher {
    private static final String TAG = "NotifLiveRefresh";
    private static final long TIMEOUT_MS = 8_000L;
    private static final int MAX_ITEMS = 35;

    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final ExecutorService sIo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "TubeTubeNotifIo");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean sInFlight = new AtomicBoolean(false);

    public interface Callback {
        void onComplete(boolean updated);
    }

    private NotificationLiveRefresher() {}

    public static void refreshAsync(@NonNull Context context, @Nullable Callback cb) {
        final Context app = context.getApplicationContext();
        ServiceManager service = YouTubeServiceManager.instance();
        if (service.getSignInService() == null || !service.getSignInService().isSigned()) {
            notifyDone(cb, false);
            return;
        }
        ContentService content = service.getContentService();
        if (content == null) {
            notifyDone(cb, false);
            return;
        }
        if (!sInFlight.compareAndSet(false, true)) {
            notifyDone(cb, false);
            return;
        }

        final long accountEpoch = MobileNotificationPrefs.currentAccountEpoch();
        final AtomicBoolean finished = new AtomicBoolean(false);
        final Disposable[] sub = new Disposable[1];
        final Runnable timeout = () -> {
            if (finished.compareAndSet(false, true)) {
                if (sub[0] != null && !sub[0].isDisposed()) {
                    sub[0].dispose();
                }
                sInFlight.set(false);
                Log.w(TAG, "Live notification refresh timed out after " + TIMEOUT_MS + "ms");
                notifyDone(cb, false);
            }
        };
        sMain.postDelayed(timeout, TIMEOUT_MS);

        sub[0] = RxHelper.execute(
                content.getSubscriptionsObserve().take(1).timeout(TIMEOUT_MS, TimeUnit.MILLISECONDS),
                (MediaGroup group) -> {
                    if (!finished.compareAndSet(false, true)) {
                        return;
                    }
                    sMain.removeCallbacks(timeout);
                    final List<MediaItem> rawItems = group != null ? group.getMediaItems() : null;
                    final List<MediaItem> snapshot = rawItems != null ? new ArrayList<>(rawItems) : null;
                    sIo.execute(() -> {
                        boolean updated = false;
                        try {
                            if (accountEpoch != MobileNotificationPrefs.currentAccountEpoch()) {
                                Log.d(TAG, "Account switched during live notification refresh - discarding");
                            } else if (snapshot != null && !snapshot.isEmpty()) {
                                List<Video> videos = new ArrayList<>();
                                List<String> seenIds = new ArrayList<>();
                                for (MediaItem item : snapshot) {
                                    if (item == null || item.getVideoId() == null || item.isUpcoming()) {
                                        continue;
                                    }
                                    seenIds.add(item.getVideoId());
                                    if (!item.isShorts() && videos.size() < MAX_ITEMS) {
                                        videos.add(Video.from(item));
                                    }
                                }
                                if (accountEpoch == MobileNotificationPrefs.currentAccountEpoch()) {
                                    if (!videos.isEmpty()) {
                                        // Foreground refresh while viewing Notifications: preserve existing
                                        // timestamps and don't re-light the unread dot.
                                        updated = MobileNotificationPrefs.addToHistory(app, videos, false);
                                    }
                                    if (!seenIds.isEmpty()) {
                                        LinkedHashSet<String> prevSeen = MobileNotificationPrefs.getSeenIds(app);
                                        MobileNotificationPrefs.saveSeenIds(app, seenIds, prevSeen);
                                    }
                                }
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "Live notification persist error: " + e.getMessage());
                        } finally {
                            sInFlight.set(false);
                        }
                        notifyDone(cb, updated);
                    });
                },
                error -> {
                    if (finished.compareAndSet(false, true)) {
                        sMain.removeCallbacks(timeout);
                        sInFlight.set(false);
                        Log.w(TAG, "Live notification refresh error: " + (error != null ? error.getMessage() : "unknown"));
                        notifyDone(cb, false);
                    }
                });
    }

    private static void notifyDone(@Nullable Callback cb, boolean updated) {
        if (cb != null) {
            sMain.post(() -> cb.onComplete(updated));
        }
    }
}
