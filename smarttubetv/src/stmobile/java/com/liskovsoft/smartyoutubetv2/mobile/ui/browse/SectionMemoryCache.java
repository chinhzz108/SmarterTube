package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import android.os.Parcelable;

import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L1 in-memory section cache enabling 0–2ms instant switching between Home, Subscriptions,
 * History, Music, News, Gaming, Sports, LIVE, Channels, and Playlists with preserved scroll state.
 *
 * Paired with L2 {@code RustFeedCache} (`TTFC` LZ+CRC32 disk cache) and FNV-1a change detection.
 */
final class SectionMemoryCache {
    static final long DEFAULT_TTL_MS = 4L * 60L * 1000L; // 4 minutes
    static final long HISTORY_TTL_MS = 45L * 1000L;      // 45 seconds (watch history updates often)
    private static final int MAX_ENTRIES = 14;

    static final class Snapshot {
        final boolean isRowSection;
        final List<VideoGroup> shelves;
        final List<Video> gridVideos;
        final long fingerprint;
        final long savedAtMs;
        Parcelable layoutState;

        Snapshot(boolean isRowSection,
                 List<VideoGroup> shelves,
                 List<Video> gridVideos,
                 long fingerprint,
                 long savedAtMs,
                 Parcelable layoutState) {
            this.isRowSection = isRowSection;
            this.shelves = shelves;
            this.gridVideos = gridVideos;
            this.fingerprint = fingerprint;
            this.savedAtMs = savedAtMs;
            this.layoutState = layoutState;
        }

        boolean isEmpty() {
            return isRowSection
                    ? (shelves == null || shelves.isEmpty())
                    : (gridVideos == null || gridVideos.isEmpty());
        }
    }

    private final Map<String, Snapshot> mEntries = new LinkedHashMap<String, Snapshot>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Snapshot> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    static String key(String accountTag, int sectionId) {
        return (accountTag != null ? accountTag : "guest") + ":" + sectionId;
    }

    static long ttlForSection(int sectionId) {
        if (sectionId == MediaGroup.TYPE_NOTIFICATIONS || sectionId == MediaGroup.TYPE_PLAYBACK_QUEUE) {
            return 0L; // Always instant local memory source
        }
        if (sectionId == MediaGroup.TYPE_HISTORY) {
            return HISTORY_TTL_MS;
        }
        return DEFAULT_TTL_MS;
    }

    static boolean isFresh(Snapshot snap, int sectionId, long nowMs) {
        if (snap == null || snap.isEmpty()) {
            return false;
        }
        long ttl = ttlForSection(sectionId);
        long age = nowMs - snap.savedAtMs;
        return ttl > 0L && age >= 0L && age <= ttl;
    }

    synchronized void putRows(String accountTag, int sectionId, List<VideoGroup> shelves,
                              long fingerprint, Parcelable layoutState, long nowMs) {
        if (shelves == null || shelves.isEmpty()) {
            return;
        }
        String k = key(accountTag, sectionId);
        Snapshot prev = mEntries.get(k);
        Parcelable state = layoutState != null ? layoutState : (prev != null ? prev.layoutState : null);
        mEntries.put(k, new Snapshot(true, new ArrayList<>(shelves), null, fingerprint, nowMs, state));
    }

    synchronized void putGrid(String accountTag, int sectionId, List<Video> videos,
                              long fingerprint, Parcelable layoutState, long nowMs) {
        if (videos == null || videos.isEmpty()) {
            return;
        }
        String k = key(accountTag, sectionId);
        Snapshot prev = mEntries.get(k);
        Parcelable state = layoutState != null ? layoutState : (prev != null ? prev.layoutState : null);
        mEntries.put(k, new Snapshot(false, null, new ArrayList<>(videos), fingerprint, nowMs, state));
    }

    synchronized void saveScrollState(String accountTag, int sectionId, Parcelable layoutState) {
        if (layoutState == null) {
            return;
        }
        Snapshot snap = mEntries.get(key(accountTag, sectionId));
        if (snap != null) {
            snap.layoutState = layoutState;
        }
    }

    synchronized Snapshot get(String accountTag, int sectionId) {
        return mEntries.get(key(accountTag, sectionId));
    }

    synchronized Snapshot getFresh(String accountTag, int sectionId, long nowMs) {
        Snapshot snap = mEntries.get(key(accountTag, sectionId));
        return isFresh(snap, sectionId, nowMs) ? snap : null;
    }

    synchronized void invalidate(String accountTag, int sectionId) {
        mEntries.remove(key(accountTag, sectionId));
    }

    synchronized void clearAll() {
        mEntries.clear();
    }
}
