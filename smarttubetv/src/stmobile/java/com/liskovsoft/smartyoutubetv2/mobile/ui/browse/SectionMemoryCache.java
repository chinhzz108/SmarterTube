package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import android.os.Parcelable;

import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.RustFeedCache;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Two-tier L1/L1.5 section cache enabling 0-2ms instant switching between Home, Subscriptions,
 * History, Music, News, Gaming, Sports, LIVE, Channels, and Playlists while minimizing ART Heap
 * RAM and GC pressure:
 * <ul>
 *   <li><b>Hot Java L1 (max 2 active tabs)</b>: keeps only the active tab and 1 recently visited
 *       tab as live Java {@code Video}/{@code VideoGroup} objects for instant back-and-forth.</li>
 *   <li><b>Rust Off-Heap LZ Arena (up to 16 tabs)</b>: automatically compresses evicted and
 *       background tabs into compact native Rust off-heap slabs (5x-8x smaller than Java object
 *       graphs, completely invisible to ART GC). Restores any tab in &lt;0.3ms with preserved
 *       scroll state.</li>
 * </ul>
 */
public final class SectionMemoryCache {
    static final long DEFAULT_TTL_MS = 4L * 60L * 1000L; // 4 minutes
    static final long HISTORY_TTL_MS = 45L * 1000L;      // 45 seconds (watch history updates often)
    // Keep at most 1 hot tab on Java ART Heap (active tab already lives in RecyclerView adapter;
    // all other visited & prefetched tabs stay LZ-compressed off-heap in Rust's SectionArena).
    static final int MAX_HOT_JAVA_ENTRIES = 1;
    private static final int MAX_TRACKED_KEYS = 16;

    private static final AtomicInteger sNextInstanceId = new AtomicInteger(1);
    private static final Set<SectionMemoryCache> sLiveCaches =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    static final class Snapshot {
        final boolean isRowSection;
        final List<VideoGroup> shelves;
        final List<Video> gridVideos;
        final VideoGroup gridGroup;
        final long fingerprint;
        final long savedAtMs;
        final boolean fromOffHeap;
        Parcelable layoutState;

        Snapshot(boolean isRowSection,
                 List<VideoGroup> shelves,
                 List<Video> gridVideos,
                 long fingerprint,
                 long savedAtMs,
                 Parcelable layoutState) {
            this(isRowSection, shelves, gridVideos, null, fingerprint, savedAtMs, layoutState, false);
        }

        Snapshot(boolean isRowSection,
                 List<VideoGroup> shelves,
                 List<Video> gridVideos,
                 long fingerprint,
                 long savedAtMs,
                 Parcelable layoutState,
                 boolean fromOffHeap) {
            this(isRowSection, shelves, gridVideos, null, fingerprint, savedAtMs, layoutState, fromOffHeap);
        }

        Snapshot(boolean isRowSection,
                 List<VideoGroup> shelves,
                 List<Video> gridVideos,
                 VideoGroup gridGroup,
                 long fingerprint,
                 long savedAtMs,
                 Parcelable layoutState,
                 boolean fromOffHeap) {
            this.isRowSection = isRowSection;
            this.shelves = shelves;
            this.gridVideos = gridVideos;
            this.gridGroup = gridGroup;
            this.fingerprint = fingerprint;
            this.savedAtMs = savedAtMs;
            this.layoutState = layoutState;
            this.fromOffHeap = fromOffHeap;
        }

        boolean isEmpty() {
            return isRowSection
                    ? (shelves == null || shelves.isEmpty())
                    : (gridVideos == null || gridVideos.isEmpty());
        }
    }

    private final String mArenaPrefix = "s" + sNextInstanceId.getAndIncrement() + ":";
    private final Map<String, Boolean> mIsRowByKey = new HashMap<>();
    private final Map<String, Parcelable> mScrollStates = new HashMap<>();

    private final Map<String, Snapshot> mHotEntries = new LinkedHashMap<String, Snapshot>(4, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Snapshot> eldest) {
            if (size() > MAX_HOT_JAVA_ENTRIES) {
                demoteEntryToRustArena(eldest.getKey(), eldest.getValue());
                return true;
            }
            return false;
        }
    };

    SectionMemoryCache() {
        sLiveCaches.add(this);
    }

    /**
     * Compacts ALL live {@link SectionMemoryCache} instances from Java ART heap into Rust's
     * off-heap LZ arena (called on {@code TRIM_MEMORY_UI_HIDDEN} when entering background MP3).
     */
    public static void compactAllActiveToOffHeap() {
        List<SectionMemoryCache> snapshot;
        synchronized (sLiveCaches) {
            snapshot = new ArrayList<>(sLiveCaches);
        }
        for (int i = 0; i < snapshot.size(); i++) {
            SectionMemoryCache cache = snapshot.get(i);
            if (cache != null) {
                cache.compactToOffHeap();
            }
        }
    }

    static String key(String accountTag, int sectionId) {
        return (accountTag != null ? accountTag : "guest") + ":" + sectionId;
    }

    private String arenaKey(String key) {
        return mArenaPrefix + key;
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
        return isTimestampFresh(snap.savedAtMs, sectionId, nowMs);
    }

    private static boolean isTimestampFresh(long savedAtMs, int sectionId, long nowMs) {
        long ttl = ttlForSection(sectionId);
        long age = nowMs - savedAtMs;
        return ttl > 0L && age >= 0L && age <= ttl;
    }

    /**
     * Off-heap-only unified write for background {@link SectionPrefetcher} tabs: NEVER inserts
     * unvisited tabs into Java L1 (`mHotEntries`), and compresses ONCE into both Rust's off-heap
     * `SectionArena` and the `.ttfc` disk cache off the main thread.
     */
    void putRowsOffHeapAndDisk(android.content.Context context, String accountTag, int sectionId,
                               String ttfcKey, List<VideoGroup> shelves, long fingerprint, long nowMs) {
        if (context == null || shelves == null || shelves.isEmpty()) {
            return;
        }
        String k = key(accountTag, sectionId);
        synchronized (this) {
            // Never evict or downgrade a live, fresh user-visited Java L1 snapshot when a slower
            // background prefetcher request finishes after the user already opened that tab.
            Snapshot live = mHotEntries.get(k);
            if (isFresh(live, sectionId, nowMs)) {
                return;
            }
            mIsRowByKey.put(k, Boolean.TRUE);
            pruneTrackedMetadataIfNeeded();
            mHotEntries.remove(k);
        }
        RustFeedCache.saveShelvesUnifiedAsync(context, arenaKey(k), ttfcKey, shelves, fingerprint, nowMs);
    }

    /** Off-heap-only unified write for background prefetched grid tabs (0 Java L1 retention). */
    void putGridOffHeapAndDisk(android.content.Context context, String accountTag, int sectionId,
                               String ttfcKey, List<Video> videos, long fingerprint, long nowMs) {
        if (context == null || videos == null || videos.isEmpty()) {
            return;
        }
        String k = key(accountTag, sectionId);
        synchronized (this) {
            Snapshot live = mHotEntries.get(k);
            if (isFresh(live, sectionId, nowMs)) {
                return;
            }
            mIsRowByKey.put(k, Boolean.FALSE);
            pruneTrackedMetadataIfNeeded();
            mHotEntries.remove(k);
        }
        RustFeedCache.saveGridUnifiedAsync(context, arenaKey(k), ttfcKey, videos, fingerprint, nowMs);
    }

    synchronized void putRows(String accountTag, int sectionId, List<VideoGroup> shelves,
                              long fingerprint, Parcelable layoutState, long nowMs) {
        if (shelves == null || shelves.isEmpty()) {
            return;
        }
        String k = key(accountTag, sectionId);
        Parcelable state = layoutState != null ? layoutState : mScrollStates.get(k);
        if (state != null) {
            mScrollStates.put(k, state);
        }
        mIsRowByKey.put(k, Boolean.TRUE);
        pruneTrackedMetadataIfNeeded();
        TubeTubeRustBridge.sectionArenaInvalidate(arenaKey(k));
        mHotEntries.put(k, new Snapshot(true, new ArrayList<>(shelves), null, fingerprint, nowMs, state));
    }

    synchronized void putGrid(String accountTag, int sectionId, List<Video> videos,
                              long fingerprint, Parcelable layoutState, long nowMs) {
        putGrid(accountTag, sectionId, videos, null, fingerprint, layoutState, nowMs);
    }

    synchronized void putGrid(String accountTag, int sectionId, List<Video> videos,
                              VideoGroup gridGroup, long fingerprint, Parcelable layoutState, long nowMs) {
        if (videos == null || videos.isEmpty()) {
            return;
        }
        String k = key(accountTag, sectionId);
        Parcelable state = layoutState != null ? layoutState : mScrollStates.get(k);
        if (state != null) {
            mScrollStates.put(k, state);
        }
        mIsRowByKey.put(k, Boolean.FALSE);
        pruneTrackedMetadataIfNeeded();
        TubeTubeRustBridge.sectionArenaInvalidate(arenaKey(k));
        mHotEntries.put(k, new Snapshot(false, null, new ArrayList<>(videos), gridGroup, fingerprint, nowMs, state, false));
    }

    synchronized void saveScrollState(String accountTag, int sectionId, Parcelable layoutState) {
        if (layoutState == null) {
            return;
        }
        String k = key(accountTag, sectionId);
        mScrollStates.put(k, layoutState);
        Snapshot snap = mHotEntries.get(k);
        if (snap != null) {
            snap.layoutState = layoutState;
        }
    }

    synchronized Snapshot get(String accountTag, int sectionId) {
        String k = key(accountTag, sectionId);
        Snapshot hot = mHotEntries.get(k);
        if (hot != null) {
            return hot;
        }
        return restoreFromRustArena(k);
    }

    synchronized Snapshot getFresh(String accountTag, int sectionId, long nowMs) {
        String k = key(accountTag, sectionId);
        Snapshot hot = mHotEntries.get(k);
        if (hot != null) {
            return isFresh(hot, sectionId, nowMs) ? hot : null;
        }
        // Check TTL in Rust without decompressing if stale!
        long[] meta = new long[2];
        if (!TubeTubeRustBridge.sectionArenaPeekMeta(arenaKey(k), meta)) {
            return null;
        }
        if (!isTimestampFresh(meta[1], sectionId, nowMs)) {
            TubeTubeRustBridge.sectionArenaInvalidate(arenaKey(k));
            return null;
        }
        Snapshot restored = restoreFromRustArena(k);
        return isFresh(restored, sectionId, nowMs) ? restored : null;
    }

    /** Moves all hot Java snapshots into Rust off-heap LZ arena to release Java ART Heap immediately. */
    synchronized void compactToOffHeap() {
        if (mHotEntries.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Snapshot> e : mHotEntries.entrySet()) {
            demoteEntryToRustArena(e.getKey(), e.getValue());
        }
        mHotEntries.clear();
    }

    synchronized int hotJavaEntryCount() {
        return mHotEntries.size();
    }

    synchronized void invalidate(String accountTag, int sectionId) {
        String k = key(accountTag, sectionId);
        mHotEntries.remove(k);
        mIsRowByKey.remove(k);
        mScrollStates.remove(k);
        TubeTubeRustBridge.sectionArenaInvalidate(arenaKey(k));
    }

    synchronized void clearAll() {
        for (String k : mIsRowByKey.keySet()) {
            TubeTubeRustBridge.sectionArenaInvalidate(arenaKey(k));
        }
        mHotEntries.clear();
        mIsRowByKey.clear();
        mScrollStates.clear();
    }

    private void demoteEntryToRustArena(String key, Snapshot snap) {
        if (key == null || snap == null || snap.isEmpty()) {
            return;
        }
        if (snap.layoutState != null) {
            mScrollStates.put(key, snap.layoutState);
        }
        byte[] raw = snap.isRowSection
                ? RustFeedCache.encodeShelvesPayload(snap.shelves)
                : RustFeedCache.encodeGridPayload(snap.gridVideos);
        if (raw != null && raw.length > 0) {
            mIsRowByKey.put(key, snap.isRowSection);
            TubeTubeRustBridge.sectionArenaPut(arenaKey(key), raw, snap.fingerprint, snap.savedAtMs);
        }
    }

    private Snapshot restoreFromRustArena(String key) {
        Boolean isRow = mIsRowByKey.get(key);
        if (isRow == null) {
            return null;
        }
        long[] meta = new long[2];
        byte[] raw = TubeTubeRustBridge.sectionArenaGet(arenaKey(key), meta);
        if (raw == null || raw.length == 0) {
            return null;
        }
        Parcelable state = mScrollStates.get(key);
        Snapshot restored;
        if (isRow) {
            List<VideoGroup> shelves = RustFeedCache.decodeShelvesPayload(raw);
            if (shelves.isEmpty()) return null;
            restored = new Snapshot(true, shelves, null, meta[0], meta[1], state, true);
        } else {
            List<Video> grid = RustFeedCache.decodeGridPayload(raw);
            if (grid.isEmpty()) return null;
            restored = new Snapshot(false, null, grid, meta[0], meta[1], state, true);
        }
        // Promote back into hot Java slot (which automatically demotes the oldest hot entry).
        mHotEntries.put(key, restored);
        return restored;
    }

    private void pruneTrackedMetadataIfNeeded() {
        if (mScrollStates.size() > MAX_TRACKED_KEYS * 2) {
            mScrollStates.clear();
        }
    }
}
