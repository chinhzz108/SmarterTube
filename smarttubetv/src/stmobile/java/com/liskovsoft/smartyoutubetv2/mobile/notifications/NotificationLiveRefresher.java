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
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.reactivex.disposables.Disposable;

/**
 * Fast, non-blocking live Notifications refresher.
 *
 * Previously, the Notifications tab only updated when WorkManager's 15-minute periodic
 * {@link NotificationPollWorker} ran — so opening or pulling-to-refresh Notifications often showed
 * an empty or stale list. This helper fetches the Subscriptions uploads feed asynchronously with a
 * strict 8-second timeout, updates {@link MobileNotificationPrefs} (Rust TTFC binary cache), and
 * invokes the UI callback immediately with fresh items.
 */
public final class NotificationLiveRefresher {
    private static final String TAG = "NotifLiveRefresh";
    private static final long TIMEOUT_MS = 8_000L;
    private static final int MAX_ITEMS = 35;

    private static final Handler sMain = new Handler(Looper.getMainLooper());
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
                    sInFlight.set(false);
                    boolean updated = false;
                    List<MediaItem> items = group != null ? group.getMediaItems() : null;
                    if (items != null && !items.isEmpty()) {
                        List<Video> videos = new ArrayList<>();
                        for (MediaItem item : items) {
                            if (item != null && item.getVideoId() != null && !item.isShorts()) {
                                videos.add(Video.from(item));
                                if (videos.size() >= MAX_ITEMS) {
                                    break;
                                }
                            }
                        }
                        if (!videos.isEmpty()) {
                            MobileNotificationPrefs.addToHistory(app, videos);
                            updated = true;
                        }
                    }
                    notifyDone(cb, updated);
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
