package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import androidx.annotation.Nullable;

import com.liskovsoft.mediaserviceinterfaces.MediaItemService;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemMetadata;
import com.liskovsoft.sharedutils.rx.RxHelper;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileCardAvatarPrefs;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.reactivex.disposables.Disposable;

/**
 * Resolves channel avatar URLs for feed cards. The feed payload has none, so each channel costs one
 * metadata call (using one of its videos). Calls use an independent {@code getMetadataObserve}
 * subscription, NOT the shared MediaServiceManager singleton (its single disposable gets cancelled
 * by the player's own loads).
 *
 * Cache: memory LRU + persisted channel-id to url map (the image bytes themselves are cached by
 * Glide), so a warm start makes no network calls. In-flight requests are de-duplicated per channel,
 * at most {@link #MAX_CONCURRENT} run at once, requests start after a short delay and are dropped if
 * every card waiting on them was recycled (fast scrolling), and failures are remembered for the
 * session so a failing channel is not retried on every bind.
 * Main-thread only.
 */
public final class ChannelAvatarLoader {
    interface Callback {
        void onAvatar(String key, String url);
    }

    /**
     * Cache/dedupe key. Standard feed items often carry no channel id (only the author name), so
     * fall back to the author; the metadata call then supplies the real channel id for taps.
     */
    static String keyOf(Video video) {
        return keyOf(video, video.getAuthor());
    }

    static String keyOf(Video video, @Nullable String precomputedAuthor) {
        if (video.channelId != null && !video.channelId.isEmpty()) {
            return video.channelId;
        }
        return precomputedAuthor != null && !precomputedAuthor.isEmpty() ? "a:" + precomputedAuthor : null;
    }

    /** Real channel id resolved for a key, or null (stored off-heap in Rust AvatarStore). */
    String channelIdFor(Context context, String key) {
        if (!key.startsWith("a:")) {
            return key;
        }
        return MobileCardAvatarPrefs.getUrl(context, "id_" + key);
    }

    private static final int MAX_CONCURRENT = 2;
    private static final int HOT_VIEWPORT_CACHE_SIZE = 32;
    private static final long START_DELAY_MS = 300;
    private static final ChannelAvatarLoader INSTANCE = new ChannelAvatarLoader();

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    // Tiny visible-viewport L1 (32 entries) so 120fps RecyclerView binds skip JNI; full 600-entry
    // URL vault, channelId map, and 512-entry failed-key ring live off-heap in Rust AvatarStore.
    private final LruCache<String, String> mUrls = new LruCache<>(HOT_VIEWPORT_CACHE_SIZE);
    private final Map<String, List<Callback>> mWaiting = new HashMap<>();
    private final ArrayDeque<Video> mQueue = new ArrayDeque<>();
    private final Set<String> mRunning = new HashSet<>();
    private final List<Disposable> mActions = new ArrayList<>();

    static ChannelAvatarLoader instance() {
        return INSTANCE;
    }

    /** Clears Java viewport LruCache under memory pressure; Rust off-heap AvatarStore retains URLs. */
    public static void trimMemory() {
        INSTANCE.mUrls.evictAll();
    }

    private ChannelAvatarLoader() {}

    /** Cached url, or null (checks tiny viewport L1 then Rust off-heap AvatarStore). */
    String peek(Context context, String channelId) {
        String url = mUrls.get(channelId);
        if (url == null) {
            url = MobileCardAvatarPrefs.getUrl(context, channelId);
            if (url != null) {
                mUrls.put(channelId, url);
            }
        }
        return url;
    }

    /** Ask for a channel's avatar; {@code cb} is called on the main thread if/when it resolves. */
    void request(Context context, Video video, Callback cb) {
        String channelId = keyOf(video);
        if (channelId == null || video.videoId == null) {
            return;
        }
        String cached = mUrls.get(channelId);
        if (cached != null) {
            cb.onAvatar(channelId, cached);
            return;
        }
        String nativeRes = MobileCardAvatarPrefs.lookupUrl(context, channelId);
        if (nativeRes != null) {
            if (!nativeRes.isEmpty()) {
                mUrls.put(channelId, nativeRes);
                cb.onAvatar(channelId, nativeRes);
            }
            // Empty string sentinel = known failed in Rust off-heap negative cache -> skip refetch.
            return;
        }
        List<Callback> list = mWaiting.get(channelId);
        if (list != null) {
            list.add(cb); // already queued or in flight
            return;
        }
        list = new ArrayList<>();
        list.add(cb);
        mWaiting.put(channelId, list);
        mQueue.add(video);
        mHandler.postDelayed(() -> pump(context.getApplicationContext()), START_DELAY_MS);
    }

    /** Card recycled: stop waiting (O(1) when key is supplied). */
    void cancel(@Nullable String key, Callback cb) {
        if (key != null) {
            List<Callback> list = mWaiting.get(key);
            if (list != null) {
                list.remove(cb);
                if (list.isEmpty() && !mRunning.contains(key)) {
                    mWaiting.remove(key);
                }
            }
            return;
        }
        cancel(cb);
    }

    /** Fallback cancel when caller does not hold the channel key. */
    void cancel(Callback cb) {
        for (List<Callback> list : mWaiting.values()) {
            list.remove(cb);
        }
    }

    private void pump(Context context) {
        while (mRunning.size() < MAX_CONCURRENT && !mQueue.isEmpty()) {
            Video video = mQueue.pollLast(); // newest first: what is on screen now
            if (video == null) {
                continue;
            }
            String channelId = keyOf(video);
            if (channelId == null || mRunning.contains(channelId)) {
                continue;
            }
            List<Callback> list = mWaiting.get(channelId);
            if (list == null || list.isEmpty()) {
                mWaiting.remove(channelId); // scrolled past; may be re-requested later
                continue;
            }
            MediaItemService service = YouTubeServiceManager.instance().getMediaItemService();
            if (service == null) {
                // Transiently unavailable service: drop waiting list without permanently poisoning negative cache.
                mWaiting.remove(channelId);
                continue;
            }
            mRunning.add(channelId);
            Disposable[] holder = new Disposable[1];
            holder[0] = RxHelper.execute(
                    video.mediaItem != null
                            ? service.getMetadataObserve(video.mediaItem)
                            : service.getMetadataObserve(video.videoId, video.getPlaylistId(),
                                    video.playlistIndex, video.playlistParams),
                    (MediaItemMetadata metadata) -> {
                        if (holder[0] != null) mActions.remove(holder[0]);
                        if (metadata != null && metadata.getChannelId() != null && channelId.startsWith("a:")) {
                            MobileCardAvatarPrefs.putUrl(context, "id_" + channelId, metadata.getChannelId());
                        }
                        finish(context, channelId, metadata != null ? metadata.getAuthorImageUrl() : null);
                    },
                    error -> {
                        if (holder[0] != null) mActions.remove(holder[0]);
                        finish(context, channelId, null);
                    });
            if (holder[0] != null && !holder[0].isDisposed()) {
                mActions.add(holder[0]);
            }
        }
    }

    private void finish(Context context, String channelId, String url) {
        mRunning.remove(channelId);
        List<Callback> list = mWaiting.remove(channelId);
        if (url == null || url.isEmpty()) {
            MobileCardAvatarPrefs.markFailed(context, channelId);
        } else {
            mUrls.put(channelId, url);
            MobileCardAvatarPrefs.putUrl(context, channelId, url);
            if (list != null) {
                for (Callback cb : new ArrayList<>(list)) {
                    cb.onAvatar(channelId, url);
                }
            }
        }
        pump(context);
    }
}
