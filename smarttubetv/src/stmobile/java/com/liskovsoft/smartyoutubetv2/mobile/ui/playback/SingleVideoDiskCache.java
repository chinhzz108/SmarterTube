package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.database.ExoDatabaseProvider;
import com.google.android.exoplayer2.upstream.CancelableDataSource;
import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.upstream.DefaultHttpDataSourceFactory;
import com.google.android.exoplayer2.upstream.FileDataSourceFactory;
import com.google.android.exoplayer2.upstream.TransferListener;
import com.google.android.exoplayer2.upstream.cache.Cache;
import com.google.android.exoplayer2.upstream.cache.CacheDataSinkFactory;
import com.google.android.exoplayer2.upstream.cache.CacheDataSource;
import com.google.android.exoplayer2.upstream.cache.CacheDataSourceFactory;
import com.google.android.exoplayer2.upstream.cache.CacheEvictor;
import com.google.android.exoplayer2.upstream.cache.CacheKeyFactory;
import com.google.android.exoplayer2.upstream.cache.CacheSpan;
import com.google.android.exoplayer2.upstream.cache.CacheUtil;
import com.google.android.exoplayer2.upstream.cache.LeastRecentlyUsedCacheEvictor;
import com.google.android.exoplayer2.upstream.cache.SimpleCache;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.other.PlaybackBufferHooks;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tier-2 Flash Disk Ring Cache & Foreground-Only Single-Video Forward Prefetcher.
 *
 * Works together with {@link MobileLowRamLoadControl} (Tier-1 RAM <= 16 MB) and Rust's off-heap
 * {@code stream_cache.rs} interval index to deliver:
 * <ul>
 *   <li>Multi-minute forward buffering for 1080p60/1440p60 VODs directly on internal Flash
 *       (360 MB Wi-Fi / 96 MB cellular) while holding < 2 MB extra RAM.</li>
 *   <li>Instant cancellation (< 50 ms) on leaving the app, screen off, or entering background MP3.</li>
 *   <li>Single-video isolation: switching videos or closing the player immediately wipes old
 *       video segments from {@code cacheDir/tubetube_stream_buf/}.</li>
 *   <li>Accurate combined timeline progress ({@link #getDiskBufferedPositionMs}) so the SeekBar
 *       grey buffer line shows the full RAM + Flash preloaded horizon.</li>
 * </ul>
 */
public final class SingleVideoDiskCache {
    private static final String TAG = "TubeTubeDiskBuf";
    private static final String CACHE_DIR_NAME = "tubetube_stream_buf";
    private static final long CACHE_FRAGMENT_SIZE_BYTES = 2L * 1024L * 1024L;
    private static final int SIDX_CAPTURE_MAX_BYTES = 64 * 1024;
    private static final int PREFETCH_SCRATCH_BYTES = 64 * 1024;
    private static final int MAX_CONSECUTIVE_PREFETCH_ERRORS = 3;
    private static final long SEEK_JUMP_THRESHOLD_BYTES = 2L * 1024L * 1024L;
    private static final long AUDIO_SEEK_JUMP_THRESHOLD_BYTES = 256L * 1024L;
    private static final long SEEK_QUIET_WINDOW_MS = 1_500L;
    private static final long LOG_MILESTONE_STEP_BYTES = 20L * 1024L * 1024L;

    private static final Object sCacheLock = new Object();
    private static Context sAppContext;
    private static SimpleCache sSimpleCache;
    private static boolean sCacheInitFailed;
    private static boolean sHasAtLeast4GbRam;

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static final ExecutorService sPrefetchExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable ignored) {
            }
            r.run();
        }, "TubeTube-DiskPrefetch");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService sCleanupExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "TubeTube-DiskClean");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicLong sGeneration = new AtomicLong(0L);
    private static volatile AtomicBoolean sActiveCancelToken = new AtomicBoolean(true);
    @Nullable
    private static volatile CancelableDataSource sActivePrefetchDataSource;
    private static final AtomicBoolean sWorkerRunning = new AtomicBoolean(false);
    private static final AtomicBoolean sRestartRequested = new AtomicBoolean(false);
    private static final AtomicBoolean sKickScheduled = new AtomicBoolean(false);

    private static volatile String sActiveVideoId = "";
    private static volatile boolean sDiskCacheActiveForSource;
    private static volatile boolean sCurrentSourceLive;
    private static volatile boolean sFullyCachedOnFlash;
    private static volatile boolean sForegroundVisible;
    private static volatile boolean sBackgroundAudioOnly;
    private static volatile long sVideoOpenedElapsedMs;
    private static volatile long sSeekQuietUntilElapsedMs;
    @Nullable
    private static volatile DataSource.Factory sUpstreamFactory;

    private static final Object sTrackLock = new Object();
    private static TrackCursor sVideoTrack = new TrackCursor();
    private static TrackCursor sAudioTrack = new TrackCursor();
    private static long sLastLoggedMilestoneBytes;
    private static long sTotalCacheHitBytes;

    private static final class TrackCursor {
        int itag;
        String trackKey;
        String uri;
        long clen;
        long durMs;
        long exoReadEndByte;
        long cachedHorizonByte;
        long exoTotalBytesRead;
        boolean sidxIngested;

        void reset() {
            itag = 0;
            trackKey = null;
            uri = null;
            clen = 0L;
            durMs = 0L;
            exoReadEndByte = 0L;
            cachedHorizonByte = 0L;
            exoTotalBytesRead = 0L;
            sidxIngested = false;
        }
    }

    private static final Runnable sDelayedKick = () -> {
        sKickScheduled.set(false);
        maybeStartPrefetchWorker();
    };

    private static CacheKeyFactory newBoundKeyFactory(final String boundVideoId) {
        return new CacheKeyFactory() {
            @Override
            public String buildCacheKey(DataSpec dataSpec) {
                if (dataSpec == null || dataSpec.uri == null) {
                    return "empty";
                }
                if (dataSpec.key != null && dataSpec.key.startsWith("v_")) {
                    return dataSpec.key;
                }
                return TubeTubeRustBridge.canonicalStreamCacheKey(boundVideoId, dataSpec.uri.toString());
            }

            @Override
            public int maxDownloadParallelSegments() {
                return 1;
            }
        };
    }

    private static final class SpanTrackingCacheEvictor implements CacheEvictor {
        private final LeastRecentlyUsedCacheEvictor mDelegate;

        SpanTrackingCacheEvictor(long maxBytes) {
            mDelegate = new LeastRecentlyUsedCacheEvictor(maxBytes);
        }

        @Override
        public boolean requiresCacheSpanTouches() {
            return mDelegate.requiresCacheSpanTouches();
        }

        @Override
        public void onCacheInitialized() {
            mDelegate.onCacheInitialized();
        }

        @Override
        public void onStartFile(Cache cache, String key, long position, long length) {
            mDelegate.onStartFile(cache, key, position, length);
        }

        @Override
        public void onSpanAdded(Cache cache, CacheSpan span) {
            mDelegate.onSpanAdded(cache, span);
        }

        @Override
        public void onSpanRemoved(Cache cache, CacheSpan span) {
            mDelegate.onSpanRemoved(cache, span);
            onSimpleCacheSpanRemoved(span);
        }

        @Override
        public void onSpanTouched(Cache cache, CacheSpan oldSpan, CacheSpan newSpan) {
            mDelegate.onSpanTouched(cache, oldSpan, newSpan);
        }
    }

    private static void onSimpleCacheSpanRemoved(@Nullable CacheSpan span) {
        if (span == null || span.key == null || span.length <= 0L) {
            return;
        }
        long gen = sGeneration.get();
        boolean matched = false;
        boolean isAudio = false;
        int itag = 0;
        synchronized (sTrackLock) {
            if (span.key.equals(sVideoTrack.trackKey) && sVideoTrack.itag > 0) {
                matched = true;
                isAudio = false;
                itag = sVideoTrack.itag;
            } else if (span.key.equals(sAudioTrack.trackKey) && sAudioTrack.itag > 0) {
                matched = true;
                isAudio = true;
                itag = sAudioTrack.itag;
                if (span.position >= sAudioTrack.exoReadEndByte && span.position < sAudioTrack.cachedHorizonByte) {
                    sAudioTrack.cachedHorizonByte = span.position;
                }
            }
        }
        if (matched) {
            sFullyCachedOnFlash = false;
            TubeTubeRustBridge.streamCacheRemoveSpan(
                    gen, isAudio, itag, span.position, span.position + span.length);
        }
    }

    private SingleVideoDiskCache() {}

    /**
     * Installs TubeTube's 2-tier RAM + Flash disk hooks once during {@code MobileApplication.onCreate()}
     * and asynchronously purges any stale leftover cache files from prior sessions.
     */
    public static void install(Context context, boolean hasAtLeast4GbRam) {
        if (context == null) {
            return;
        }
        sAppContext = context.getApplicationContext();
        sHasAtLeast4GbRam = hasAtLeast4GbRam;

        PlaybackBufferHooks.sLoadControlFactory = (ctx, bufferType) ->
                MobileLowRamLoadControl.create(bufferType, sHasAtLeast4GbRam);

        PlaybackBufferHooks.sMediaDataSourceDecorator = (ctx, upstream) -> {
            sUpstreamFactory = upstream;
            return new ObservingCacheDataSourceFactory(
                    ctx.getApplicationContext(), upstream, sActiveVideoId, sGeneration.get());
        };

        PlaybackBufferHooks.sMediaSourceListener = new PlaybackBufferHooks.MediaSourceListener() {
            @Override
            public void onDashOpened(@Nullable MediaItemFormatInfo formatInfo) {
                handleDashOpened(formatInfo);
            }

            @Override
            public void onSabrOpened(@Nullable MediaItemFormatInfo formatInfo) {
                handleSabrOpened(formatInfo);
            }

            @Override
            public void onOtherOpened(@Nullable String sourceTag) {
                handleNonDashOpened(sourceTag != null ? sourceTag : "other", null);
            }

            @Override
            public void onPlayerReleased() {
                handlePlayerReleased();
            }
        };

        // Install SABR VOD Flash disk ring cache hook alongside DASH SimpleCache.
        SabrVodDiskCache.install(sAppContext);
        // Clean any leftover disk cache files from a previous crash/kill so cold start begins at 0 B.
        sCleanupExecutor.execute(SingleVideoDiskCache::purgeAllDiskKeysSafe);
        Log.i(TAG, "Installed 2-tier RAM+Disk buffer hooks (DASH + SABR, ram4g=" + hasAtLeast4GbRam
                + ", wifiCap=" + (SingleVideoDiskCachePolicy.WIFI_BUDGET_BYTES / SingleVideoDiskCachePolicy.MB)
                + "MB, cellCap=" + (SingleVideoDiskCachePolicy.CELLULAR_BUDGET_BYTES / SingleVideoDiskCachePolicy.MB) + "MB)");
    }

    /** True when the currently open source is a non-live VOD (DASH or SABR) backed by Flash disk cache. */
    public static boolean isDiskCacheActiveForCurrentSource() {
        return (sDiskCacheActiveForSource && !sCurrentSourceLive) || SabrVodDiskCache.isActiveForCurrentSource();
    }

    /** Shared foreground-only gate used by both DASH and SABR Flash prefetch workers. */
    static boolean isForegroundPrefetchAllowed() {
        return sForegroundVisible && !sBackgroundAudioOnly && !sCurrentSourceLive;
    }

    /** Shared network + free-storage disk budget helper used by both DASH and SABR Flash prefetchers. */
    static long computeCurrentDiskBudgetBytes(Context app) {
        return readNetworkAndStorageBudget(app).budgetBytes;
    }

    /** Updates player UI foreground visibility; leaving foreground cancels prefetch immediately. */
    public static void onPlayerForegroundChanged(boolean visible, String reason) {
        boolean prev = sForegroundVisible;
        sForegroundVisible = visible;
        SabrVodDiskCache.onForegroundOrAudioGateChanged(visible && !sBackgroundAudioOnly, reason);
        if (!visible) {
            cancelPrefetchImmediate("fg_false:" + reason);
        } else if (!prev) {
            Log.d(TAG, "Foreground active (" + reason + ") -> resume prefetch if eligible");
            schedulePrefetchKick(250L);
        }
    }

    /** Updates background audio-only (MP3) state; entering MP3 cancels video prefetch immediately. */
    public static void onBackgroundAudioOnlyChanged(boolean audioOnly, String reason) {
        sBackgroundAudioOnly = audioOnly;
        SabrVodDiskCache.onForegroundOrAudioGateChanged(!audioOnly && sForegroundVisible, reason);
        if (audioOnly) {
            cancelPrefetchImmediate("bg_audio:" + reason);
        } else if (sForegroundVisible) {
            schedulePrefetchKick(400L);
        }
    }

    /** Called by {@code MobileApplication} when every activity has stopped (user left the app). */
    public static void onAppBackgrounded() {
        sForegroundVisible = false;
        SabrVodDiskCache.cancelImmediate("app_backgrounded");
        cancelPrefetchImmediate("app_backgrounded");
    }

    /**
     * Called immediately before ExoPlayer executes a user seek (SeekBar, horizontal swipe,
     * double-tap ±10s, chapters) so any in-flight Flash prefetch yields 100% network + Flash I/O
     * to the seek request instantaneously.
     */
    public static void onUserSeek(long positionMs) {
        sSeekQuietUntilElapsedMs = SystemClock.elapsedRealtime() + SEEK_QUIET_WINDOW_MS;
        SabrVodDiskCache.onUserSeek(positionMs);
        cancelPrefetchImmediate("user_seek");
        // Ensure DASH Flash prefetch resumes automatically after the quiet window even when
        // ExoPlayer satisfies the seek strictly from its in-RAM buffer (no new chunk opened).
        schedulePrefetchKick(SEEK_QUIET_WINDOW_MS + 50L);
    }

    /** Called when player screen is explicitly closed/destroyed (not merely paused for bg MP3). */
    public static void onPlayerDestroyed() {
        sForegroundVisible = false;
        sBackgroundAudioOnly = false;
        SabrVodDiskCache.resetAndWipe("player_destroyed");
        cancelPrefetchImmediate("player_destroyed");
        sDiskCacheActiveForSource = false;
        sFullyCachedOnFlash = false;
        sActiveVideoId = "";
        sGeneration.set(TubeTubeRustBridge.streamCacheClear());
        synchronized (sTrackLock) {
            sVideoTrack.reset();
            sAudioTrack.reset();
        }
        sCleanupExecutor.execute(SingleVideoDiskCache::purgeAllDiskKeysSafe);
    }

    /**
     * Returns the combined timeline buffered position (max of ExoPlayer RAM buffer and contiguous
     * Flash disk buffer across DASH or SABR) clamped to {@code [0..durationMs]}.
     */
    public static long getDiskBufferedPositionMs(long exoPosMs, long exoBufferedMs, long durationMs) {
        long base = Math.max(0L, Math.max(exoBufferedMs, exoPosMs));
        if (sCurrentSourceLive || sBackgroundAudioOnly) {
            return durationMs > 0L ? Math.min(base, durationMs) : base;
        }
        if (SabrVodDiskCache.isActiveForCurrentSource()) {
            return SabrVodDiskCache.getDiskBufferedPositionMs(exoPosMs, exoBufferedMs, durationMs);
        }
        if (!sDiskCacheActiveForSource) {
            return durationMs > 0L ? Math.min(base, durationMs) : base;
        }
        long gen = sGeneration.get();
        long exoByteEnd;
        long audioHorizonMs = -1L;
        synchronized (sTrackLock) {
            if (sVideoTrack.itag <= 0 || sVideoTrack.exoReadEndByte <= 0L) {
                return durationMs > 0L ? Math.min(base, durationMs) : base;
            }
            exoByteEnd = sVideoTrack.exoReadEndByte;
            if (sAudioTrack.itag > 0 && sAudioTrack.clen > 0L && sAudioTrack.durMs > 0L) {
                long aEnd = Math.max(sAudioTrack.exoReadEndByte, sAudioTrack.cachedHorizonByte);
                if (aEnd < sAudioTrack.clen) {
                    audioHorizonMs = Math.max(base, (long) (((double) aEnd / (double) sAudioTrack.clen) * sAudioTrack.durMs));
                }
            }
        }
        long videoHorizonMs = TubeTubeRustBridge.streamCacheDiskBufferedMs(gen, exoPosMs, exoBufferedMs, durationMs, exoByteEnd);
        long honest = audioHorizonMs > 0L ? Math.min(videoHorizonMs, audioHorizonMs) : videoHorizonMs;
        honest = Math.max(base, honest);
        return durationMs > 0L ? Math.min(honest, durationMs) : honest;
    }

    /** Returns live diagnostics snapshot for logging/tests: {@code [gen, totalBytes, videoBytes, audioBytes, contigByte, sidxCount]}. */
    public static long[] getDiagnosticsSnapshot() {
        long exoByteEnd;
        synchronized (sTrackLock) {
            exoByteEnd = sVideoTrack.exoReadEndByte;
        }
        return TubeTubeRustBridge.streamCacheStats(sGeneration.get(), exoByteEnd);
    }

    // ---- MediaSource lifecycle hooks -------------------------------------------------------

    private static void handleDashOpened(@Nullable MediaItemFormatInfo formatInfo) {
        SabrVodDiskCache.resetAndWipe("switched_to_dash");
        String videoId = formatInfo != null && formatInfo.getVideoId() != null ? formatInfo.getVideoId() : "";
        boolean isLive = formatInfo != null && formatInfo.isLive();

        if (isLive || videoId.isEmpty()) {
            handleNonDashOpened(isLive ? "dash_live" : "dash_unknown", videoId);
            return;
        }

        if (videoId.equals(sActiveVideoId) && sDiskCacheActiveForSource && !sCurrentSourceLive) {
            // Same VOD re-prepared (e.g. surface/track reset): keep cached spans & resume cleanly.
            sVideoOpenedElapsedMs = SystemClock.elapsedRealtime();
            schedulePrefetchKick(500L);
            return;
        }

        cancelPrefetchImmediate("video_switch");
        sActiveVideoId = videoId;
        sCurrentSourceLive = false;
        sDiskCacheActiveForSource = true;
        sFullyCachedOnFlash = false;
        sVideoOpenedElapsedMs = SystemClock.elapsedRealtime();
        sLastLoggedMilestoneBytes = 0L;
        sTotalCacheHitBytes = 0L;
        long gen = TubeTubeRustBridge.streamCacheBeginVideo(videoId);
        sGeneration.set(gen);
        synchronized (sTrackLock) {
            sVideoTrack.reset();
            sAudioTrack.reset();
        }

        final String keepPrefix = "v_" + videoId + "_";
        sCleanupExecutor.execute(() -> purgeKeysNotStartingWithSafe(keepPrefix));
        Log.i(TAG, "DASH VOD opened videoId=" + videoId + " gen=" + gen + " -> single-video disk cache active");
        schedulePrefetchKick(SingleVideoDiskCachePolicy.WARMUP_DELAY_MS);
    }

    private static void handleSabrOpened(@Nullable MediaItemFormatInfo formatInfo) {
        String videoId = formatInfo != null && formatInfo.getVideoId() != null ? formatInfo.getVideoId() : "";
        boolean isLive = formatInfo != null && formatInfo.isLive();
        // Clear DASH SimpleCache cleanly whenever playing a SABR source.
        cancelPrefetchImmediate("switched_to_sabr");
        sDiskCacheActiveForSource = false;
        sFullyCachedOnFlash = false;
        sCurrentSourceLive = isLive;
        sActiveVideoId = videoId;
        sLastLoggedMilestoneBytes = 0L;
        sGeneration.set(TubeTubeRustBridge.streamCacheClear());
        synchronized (sTrackLock) {
            sVideoTrack.reset();
            sAudioTrack.reset();
        }
        sCleanupExecutor.execute(SingleVideoDiskCache::purgeAllDiskKeysSafe);
        if (isLive || videoId.isEmpty()) {
            SabrVodDiskCache.resetAndWipe(isLive ? "sabr_live" : "sabr_no_id");
        } else {
            SabrVodDiskCache.onSabrVodOpened(videoId);
        }
    }

    private static void handleNonDashOpened(String sourceTag, @Nullable String videoId) {
        SabrVodDiskCache.resetAndWipe("non_sabr:" + sourceTag);
        cancelPrefetchImmediate("non_dash:" + sourceTag);
        sDiskCacheActiveForSource = false;
        sFullyCachedOnFlash = false;
        sCurrentSourceLive = "dash_live".equals(sourceTag) || "hls".equals(sourceTag);
        sActiveVideoId = videoId != null ? videoId : "";
        sLastLoggedMilestoneBytes = 0L;
        long gen = TubeTubeRustBridge.streamCacheClear();
        sGeneration.set(gen);
        synchronized (sTrackLock) {
            sVideoTrack.reset();
            sAudioTrack.reset();
        }
        sCleanupExecutor.execute(SingleVideoDiskCache::purgeAllDiskKeysSafe);
        Log.i(TAG, "Non-DASH source (" + sourceTag + ") -> disk prefetcher disabled & cache wiped");
    }

    private static void handlePlayerReleased() {
        sBackgroundAudioOnly = false;
        SabrVodDiskCache.resetAndWipe("player_released");
        cancelPrefetchImmediate("player_released");
        // Keep cached spans only if background audio-only isn't tearing down the app;
        // on full player release, ExoPlayer itself is gone so wipe disk cache to 0 B.
        sDiskCacheActiveForSource = false;
        sFullyCachedOnFlash = false;
        sActiveVideoId = "";
        sGeneration.set(TubeTubeRustBridge.streamCacheClear());
        synchronized (sTrackLock) {
            sVideoTrack.reset();
            sAudioTrack.reset();
        }
        sCleanupExecutor.execute(SingleVideoDiskCache::purgeAllDiskKeysSafe);
        Log.i(TAG, "Player released -> disk cache wiped to 0 B");
    }

    private static void cancelPrefetchImmediate(String reason) {
        sRestartRequested.set(false);
        boolean wasActive = !sActiveCancelToken.getAndSet(true);
        sMainHandler.removeCallbacks(sDelayedKick);
        sKickScheduled.set(false);
        CancelableDataSource activeDs = sActivePrefetchDataSource;
        if (activeDs != null) {
            try {
                activeDs.cancel();
            } catch (Throwable ignored) {
            }
        }
        if (wasActive) {
            Log.i(TAG, "Prefetch CANCELED immediately (" + reason + ")");
        }
    }

    private static void schedulePrefetchKick(long delayMs) {
        if (!sForegroundVisible || sBackgroundAudioOnly || !sDiskCacheActiveForSource || sCurrentSourceLive) {
            return;
        }
        if (delayMs <= 0L) {
            maybeStartPrefetchWorker();
            return;
        }
        if (sKickScheduled.compareAndSet(false, true)) {
            sMainHandler.postDelayed(sDelayedKick, delayMs);
        }
    }

    // ---- Singleton SimpleCache management --------------------------------------------------

    @Nullable
    private static SimpleCache getOrCreateSimpleCache(Context ctx) {
        if (sCacheInitFailed) {
            return null;
        }
        synchronized (sCacheLock) {
            if (sSimpleCache != null) {
                return sSimpleCache;
            }
            Context app = sAppContext != null ? sAppContext : ctx.getApplicationContext();
            File dir = new File(app.getCacheDir(), CACHE_DIR_NAME);
            try {
                if (!dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                sSimpleCache = new SimpleCache(
                        dir,
                        new SpanTrackingCacheEvictor(SingleVideoDiskCachePolicy.SIMPLE_CACHE_EVICTOR_MAX_BYTES),
                        new ExoDatabaseProvider(app));
                return sSimpleCache;
            } catch (Throwable firstErr) {
                Log.w(TAG, "SimpleCache init failed, resetting folder once: " + firstErr.getMessage());
                SimpleCache.delete(dir, new ExoDatabaseProvider(app));
                try {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    sSimpleCache = new SimpleCache(
                            dir,
                            new SpanTrackingCacheEvictor(SingleVideoDiskCachePolicy.SIMPLE_CACHE_EVICTOR_MAX_BYTES),
                            new ExoDatabaseProvider(app));
                    return sSimpleCache;
                } catch (Throwable secondErr) {
                    Log.e(TAG, "SimpleCache disabled after retry failure: " + secondErr.getMessage());
                    sCacheInitFailed = true;
                    return null;
                }
            }
        }
    }

    private static void purgeAllDiskKeysSafe() {
        purgeKeysNotStartingWithSafe(null);
    }

    private static void purgeKeysNotStartingWithSafe(@Nullable String keepPrefix) {
        SimpleCache cache;
        synchronized (sCacheLock) {
            cache = sSimpleCache;
            if (cache == null) {
                // Cold-start cleanup inside sCacheLock so it never races getOrCreateSimpleCache()
                // and properly drops ExoDatabaseProvider SQLite metadata tables.
                if (keepPrefix == null && sAppContext != null) {
                    File dir = new File(sAppContext.getCacheDir(), CACHE_DIR_NAME);
                    if (dir.exists()) {
                        SimpleCache.delete(dir, new ExoDatabaseProvider(sAppContext));
                    }
                }
                return;
            }
        }
        try {
            Set<String> keys = cache.getKeys();
            if (keys == null || keys.isEmpty()) {
                return;
            }
            List<String> toRemove = new ArrayList<>();
            for (String key : keys) {
                if (keepPrefix == null || !key.startsWith(keepPrefix)) {
                    toRemove.add(key);
                }
            }
            for (String key : toRemove) {
                try {
                    CacheUtil.remove(cache, key);
                } catch (Throwable ignored) {
                }
            }
            if (!toRemove.isEmpty()) {
                Log.i(TAG, "Wiped " + toRemove.size() + " old cache key(s), remainingDisk="
                        + (cache.getCacheSpace() / SingleVideoDiskCachePolicy.MB) + "MB");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Cache purge skipped: " + t.getMessage());
        }
    }

    private static void evictSingleKeyAsync(String oldKey) {
        if (oldKey == null || oldKey.isEmpty()) {
            return;
        }
        sCleanupExecutor.execute(() -> {
            SimpleCache cache;
            synchronized (sCacheLock) {
                cache = sSimpleCache;
            }
            if (cache != null) {
                try {
                    CacheUtil.remove(cache, oldKey);
                    Log.i(TAG, "Evicted previous quality track key=" + oldKey);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    // ---- Observing DataSource wrapper (ExoPlayer playback reads + writes) ------------------

    private static final class ObservingCacheDataSourceFactory implements DataSource.Factory {
        private final Context mContext;
        private final DataSource.Factory mUpstreamFactory;
        private final String mBoundVideoId;
        private final long mBoundGen;

        ObservingCacheDataSourceFactory(
                Context context, DataSource.Factory upstreamFactory, String boundVideoId, long boundGen) {
            mContext = context;
            mUpstreamFactory = upstreamFactory;
            mBoundVideoId = boundVideoId != null ? boundVideoId : "";
            mBoundGen = boundGen;
        }

        @Override
        public DataSource createDataSource() {
            return new ObservingCacheDataSource(
                    mContext, mUpstreamFactory.createDataSource(), mBoundVideoId, mBoundGen);
        }
    }

    private static final class ObservingCacheDataSource implements DataSource, CancelableDataSource {
        private final Context mContext;
        private final DataSource mUpstream;
        private final String mBoundVideoId;
        private final long mBoundGen;
        private final CacheKeyFactory mBoundKeyFactory;
        private CacheDataSource mCacheDataSource;
        private volatile DataSource mActiveDelegate;

        private boolean mTracking;
        private long mOpenGen;
        private boolean mOpenIsAudio;
        private int mOpenItag;
        private String mOpenTrackKey;
        private long mOpenClen;
        private long mOpenDurMs;
        private long mOpenStartByte;
        private long mBytesRead;
        private long mLastRecordedEndByte;
        private ByteArrayOutputStream mSidxCapture;

        ObservingCacheDataSource(Context context, DataSource upstream, String boundVideoId, long boundGen) {
            mContext = context;
            mUpstream = upstream;
            mBoundVideoId = boundVideoId != null ? boundVideoId : "";
            mBoundGen = boundGen;
            mBoundKeyFactory = !mBoundVideoId.isEmpty() ? newBoundKeyFactory(mBoundVideoId) : null;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            if (transferListener != null) {
                // Attach only to the network upstream (NOT mCacheDataSource, which would both
                // double-register on mUpstream and feed 500 MB/s FileDataSource reads into BW stats).
                mUpstream.addTransferListener(transferListener);
            }
        }

        private CacheDataSource getOrCreateCacheDataSource(SimpleCache cache) {
            if (mCacheDataSource == null) {
                // Never pass FLAG_BLOCK_ON_CACHE on ExoPlayer's playback reader so seeking never
                // stalls waiting on a concurrent prefetcher write lock.
                CacheDataSourceFactory factory = new CacheDataSourceFactory(
                        cache,
                        () -> mUpstream,
                        new FileDataSourceFactory(),
                        new CacheDataSinkFactory(cache, CACHE_FRAGMENT_SIZE_BYTES),
                        CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR,
                        new CacheDataSource.EventListener() {
                            @Override
                            public void onCachedBytesRead(long cacheSizeBytes, long cachedBytesRead) {
                                sTotalCacheHitBytes += cachedBytesRead;
                            }

                            @Override
                            public void onCacheIgnored(int reason) {
                            }
                        },
                        mBoundKeyFactory);
                mCacheDataSource = factory.createDataSource();
            }
            return mCacheDataSource;
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            resetTracking();
            boolean sourceMatchesActive = mBoundGen > 0L
                    && mBoundGen == sGeneration.get()
                    && !mBoundVideoId.isEmpty()
                    && mBoundVideoId.equals(sActiveVideoId);
            SimpleCache cache = (sourceMatchesActive && sDiskCacheActiveForSource && !sCurrentSourceLive
                    && dataSpec != null && dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET
                    && dataSpec.uri != null)
                    ? getOrCreateSimpleCache(mContext)
                    : null;

            if (cache != null) {
                String uriStr = dataSpec.uri.toString();
                long[] parsed = TubeTubeRustBridge.parseStreamUrl(uriStr);
                boolean isCacheable = parsed[0] == 1L;
                int itag = (int) parsed[1];
                long clen = parsed[2];
                long durMs = parsed[3];
                boolean isAudio = parsed[4] == 1L;

                if (isCacheable && itag > 0 && mBoundGen == sGeneration.get()) {
                    String trackKey = TubeTubeRustBridge.canonicalStreamCacheKey(mBoundVideoId, uriStr);
                    onExoStreamChunkOpened(mBoundGen, trackKey, uriStr, isAudio, itag, clen, durMs, dataSpec.position, dataSpec.length);

                    mTracking = true;
                    mOpenGen = mBoundGen;
                    mOpenIsAudio = isAudio;
                    mOpenItag = itag;
                    mOpenTrackKey = trackKey;
                    mOpenClen = clen;
                    mOpenDurMs = durMs;
                    mOpenStartByte = Math.max(0L, dataSpec.position);
                    mLastRecordedEndByte = mOpenStartByte;

                    // Capture tiny init/index chunk (<= 64 KB) once per track for Rust ISO BMFF `sidx` parsing.
                    if (!isAudio && mOpenStartByte <= SIDX_CAPTURE_MAX_BYTES
                            && dataSpec.length > 0L && dataSpec.length <= SIDX_CAPTURE_MAX_BYTES) {
                        boolean needSidx;
                        synchronized (sTrackLock) {
                            needSidx = trackKey.equals(sVideoTrack.trackKey) && !sVideoTrack.sidxIngested;
                        }
                        if (needSidx) {
                            mSidxCapture = new ByteArrayOutputStream((int) Math.min(dataSpec.length, SIDX_CAPTURE_MAX_BYTES));
                        }
                    }

                    mActiveDelegate = getOrCreateCacheDataSource(cache);
                    return mActiveDelegate.open(dataSpec);
                }
            }

            mActiveDelegate = mUpstream;
            return mActiveDelegate.open(dataSpec);
        }

        @Override
        public int read(byte[] buffer, int offset, int readLength) throws IOException {
            int n = mActiveDelegate.read(buffer, offset, readLength);
            if (n > 0 && mTracking) {
                mBytesRead += n;
                if (mSidxCapture != null) {
                    int remaining = SIDX_CAPTURE_MAX_BYTES - mSidxCapture.size();
                    if (remaining > 0) {
                        mSidxCapture.write(buffer, offset, Math.min(n, remaining));
                    } else {
                        mSidxCapture = null;
                    }
                }
                long curEnd = mOpenStartByte + mBytesRead;
                if (curEnd - mLastRecordedEndByte >= 512L * 1024L) {
                    recordProgress(curEnd);
                }
            }
            return n;
        }

        @Override
        @Nullable
        public Uri getUri() {
            return mActiveDelegate != null ? mActiveDelegate.getUri() : mUpstream.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return mActiveDelegate != null ? mActiveDelegate.getResponseHeaders() : mUpstream.getResponseHeaders();
        }

        @Override
        public void cancel() {
            DataSource delegate = mActiveDelegate;
            if (delegate instanceof CancelableDataSource) {
                ((CancelableDataSource) delegate).cancel();
            } else if (mUpstream instanceof CancelableDataSource) {
                ((CancelableDataSource) mUpstream).cancel();
            }
        }

        @Override
        public void close() throws IOException {
            try {
                if (mActiveDelegate != null) {
                    mActiveDelegate.close();
                }
            } finally {
                if (mTracking && mBytesRead > 0L) {
                    recordProgress(mOpenStartByte + mBytesRead);
                    if (mSidxCapture != null && mSidxCapture.size() >= 32) {
                        int entries = TubeTubeRustBridge.streamCacheIngestSidx(
                                mOpenGen, mOpenIsAudio, mOpenItag, mOpenStartByte, mSidxCapture.toByteArray());
                        if (entries > 0) {
                            synchronized (sTrackLock) {
                                if (!mOpenIsAudio && sVideoTrack.itag == mOpenItag) {
                                    sVideoTrack.sidxIngested = true;
                                }
                            }
                            Log.i(TAG, "Rust parsed MP4 sidx table: itag=" + mOpenItag + " entries=" + entries);
                        }
                    }
                    // Kick prefetcher after ExoPlayer completes a read (unless entire video is already on Flash).
                    if (!sFullyCachedOnFlash) {
                        schedulePrefetchKick(0L);
                    }
                }
                resetTracking();
                mActiveDelegate = null;
            }
        }

        private void recordProgress(long endByte) {
            if (endByte <= mLastRecordedEndByte) {
                return;
            }
            long delta = endByte - mLastRecordedEndByte;
            TubeTubeRustBridge.streamCacheRecordSpan(
                    mOpenGen, mOpenIsAudio, mOpenItag, mOpenStartByte, endByte, mOpenClen, mOpenDurMs);
            mLastRecordedEndByte = endByte;
            synchronized (sTrackLock) {
                TrackCursor tc = mOpenIsAudio ? sAudioTrack : sVideoTrack;
                if (mOpenTrackKey != null && mOpenTrackKey.equals(tc.trackKey)) {
                    if (endByte > tc.exoReadEndByte) {
                        tc.exoReadEndByte = endByte;
                    }
                    if (endByte > tc.cachedHorizonByte) {
                        tc.cachedHorizonByte = endByte;
                    }
                    tc.exoTotalBytesRead += delta;
                }
            }
        }

        private void resetTracking() {
            mTracking = false;
            mOpenTrackKey = null;
            mBytesRead = 0L;
            mLastRecordedEndByte = 0L;
            mSidxCapture = null;
        }
    }

    private static void onExoStreamChunkOpened(
            long gen, String trackKey, String uriStr, boolean isAudio, int itag, long clen, long durMs, long pos, long len) {
        if (gen != sGeneration.get()) {
            return;
        }
        String evictedKey = null;
        int evictedItag = 0;
        boolean jumped = false;
        synchronized (sTrackLock) {
            TrackCursor tc = isAudio ? sAudioTrack : sVideoTrack;
            if (tc.trackKey != null && !tc.trackKey.equals(trackKey)) {
                // Quality or audio language/DRC xtags switched: drop old track key & reset cursor cleanly.
                evictedKey = tc.trackKey;
                evictedItag = tc.itag;
                tc.reset();
                sLastLoggedMilestoneBytes = 0L;
            }
            long expectedEnd = len > 0L ? pos + len : pos;
            long jumpThreshold = isAudio ? AUDIO_SEEK_JUMP_THRESHOLD_BYTES : SEEK_JUMP_THRESHOLD_BYTES;
            if (tc.exoReadEndByte > 0L && Math.abs(pos - tc.exoReadEndByte) > jumpThreshold) {
                jumped = true;
            }
            tc.itag = itag;
            tc.trackKey = trackKey;
            tc.uri = uriStr;
            if (clen > 0L) {
                tc.clen = clen;
            }
            if (durMs > 0L) {
                tc.durMs = durMs;
            }
            // On seek or forward advance, update ExoPlayer's active read cursor.
            if (jumped || expectedEnd > tc.exoReadEndByte) {
                tc.exoReadEndByte = expectedEnd;
                if (isAudio && jumped) {
                    // Reset audio Flash horizon on backward/forward jump so audio prefetching and
                    // SeekBar reporting immediately track the new seek position.
                    tc.cachedHorizonByte = expectedEnd;
                }
            }
        }
        if (evictedKey != null) {
            sFullyCachedOnFlash = false;
            if (evictedItag > 0) {
                // Wipe old track spans in Rust immediately (essential when xtags changed on the
                // same itag, e.g. English -> Vietnamese dubbed audio, where Rust itag != itag won't fire).
                TubeTubeRustBridge.streamCacheRemoveSpan(gen, isAudio, evictedItag, 0L, Long.MAX_VALUE);
            }
            cancelPrefetchImmediate("quality_switch:" + evictedKey + "->i_" + itag);
            evictSingleKeyAsync(evictedKey);
            schedulePrefetchKick(300L);
        } else if (jumped) {
            // User seeked: interrupt any stale prefetch chunk immediately so ExoPlayer gets priority,
            // then resume prefetching ahead of the new seek target!
            cancelPrefetchImmediate("seek_jump");
            schedulePrefetchKick(250L);
        }
    }

    // ---- Foreground-only Single-Video Forward Prefetch Worker ------------------------------

    private static void maybeStartPrefetchWorker() {
        if (!sForegroundVisible || sBackgroundAudioOnly || !sDiskCacheActiveForSource || sCurrentSourceLive) {
            return;
        }
        Context app = sAppContext;
        if (app == null) {
            return;
        }
        if (!sWorkerRunning.compareAndSet(false, true)) {
            // Previous worker is still winding down from a cancel/seek; restart cleanly once it exits.
            sRestartRequested.set(true);
            return;
        }
        final AtomicBoolean myCancelToken = new AtomicBoolean(false);
        sActiveCancelToken = myCancelToken;
        sPrefetchExecutor.execute(() -> {
            try {
                runPrefetchLoop(app, myCancelToken);
            } catch (Throwable t) {
                Log.w(TAG, "Prefetch worker stopped unexpectedly: " + t.getMessage());
            } finally {
                sWorkerRunning.set(false);
                if (sRestartRequested.getAndSet(false)
                        && sForegroundVisible && !sBackgroundAudioOnly
                        && sDiskCacheActiveForSource && !sCurrentSourceLive) {
                    maybeStartPrefetchWorker();
                }
            }
        });
    }

    private static void runPrefetchLoop(Context app, AtomicBoolean cancelToken) {
        final String loopVideoId = sActiveVideoId;
        final long gen = sGeneration.get();
        if (loopVideoId == null || loopVideoId.isEmpty() || !loopVideoId.equals(sActiveVideoId)) {
            return;
        }
        SimpleCache cache = getOrCreateSimpleCache(app);
        if (cache == null) {
            return;
        }

        // Reuse ONE 64 KB scratch buffer for the entire prefetch session -> near-zero Java heap!
        byte[] scratch = new byte[PREFETCH_SCRATCH_BYTES];
        DataSource.Factory upstreamFactory = sUpstreamFactory;
        if (upstreamFactory == null) {
            upstreamFactory = new DefaultHttpDataSourceFactory("TubeTube");
        }
        final CacheKeyFactory loopKeyFactory = newBoundKeyFactory(loopVideoId);
        CacheDataSourceFactory cacheDsFactory = new CacheDataSourceFactory(
                cache,
                upstreamFactory,
                new FileDataSourceFactory(),
                new CacheDataSinkFactory(cache, CACHE_FRAGMENT_SIZE_BYTES),
                CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR,
                null,
                loopKeyFactory);
        CacheDataSource cacheDs = cacheDsFactory.createDataSource();

        int consecutiveErrors = 0;

        while (!cancelToken.get() && gen == sGeneration.get()) {
            long seekQuietRem = sSeekQuietUntilElapsedMs - SystemClock.elapsedRealtime();
            if (seekQuietRem > 0L) {
                schedulePrefetchKick(seekQuietRem);
                return;
            }
            NetBudget net = readNetworkAndStorageBudget(app);
            long elapsed = SystemClock.elapsedRealtime() - sVideoOpenedElapsedMs;
            long exoReadBytes;
            int videoItag, audioItag;
            String videoUri, audioUri;
            long videoClen, audioClen, videoCursor, audioCursor, videoDurMs, audioDurMs;

            synchronized (sTrackLock) {
                exoReadBytes = sVideoTrack.exoTotalBytesRead;
                videoItag = sVideoTrack.itag;
                videoUri = sVideoTrack.uri;
                videoClen = sVideoTrack.clen;
                videoDurMs = sVideoTrack.durMs;
                videoCursor = sVideoTrack.exoReadEndByte;

                audioItag = sAudioTrack.itag;
                audioUri = sAudioTrack.uri;
                audioClen = sAudioTrack.clen;
                audioDurMs = sAudioTrack.durMs;
                audioCursor = sAudioTrack.exoReadEndByte;
            }

            boolean warmupDone = SingleVideoDiskCachePolicy.isWarmupSatisfied(elapsed, exoReadBytes);
            if (!warmupDone) {
                long remainMs = Math.max(250L, SingleVideoDiskCachePolicy.WARMUP_DELAY_MS - elapsed);
                schedulePrefetchKick(remainMs);
                return;
            }

            if (!SingleVideoDiskCachePolicy.shouldRunPrefetch(
                    sForegroundVisible,
                    sBackgroundAudioOnly,
                    sDiskCacheActiveForSource,
                    sCurrentSourceLive,
                    true,
                    net.budgetBytes)) {
                return;
            }

            if (videoItag <= 0 || videoUri == null || videoClen <= 0L) {
                return;
            }

            // Yield politely whenever ExoPlayer's live RAM buffer dips below 8s so active playback
            // always gets 100% of network bandwidth & SimpleCache monitor locks.
            if (!MobileLowRamLoadControl.hasHealthyRamBufferForPrefetch()) {
                try {
                    Thread.sleep(300L);
                } catch (InterruptedException ie) {
                    return;
                }
                continue;
            }

            // Decide whether companion audio needs a tiny catch-up chunk first so forward seeks have audio ready.
            long[] stats = TubeTubeRustBridge.streamCacheStats(gen, videoCursor);
            long videoContigEnd = stats[4];
            long audioContigEnd = audioCursor;
            if (audioItag > 0 && audioClen > 0L) {
                String audioKey = TubeTubeRustBridge.canonicalStreamCacheKey(loopVideoId, audioUri);
                long cachedAudioAhead = cache.getCachedLength(audioKey, audioCursor, Math.max(0L, audioClen - audioCursor));
                if (cachedAudioAhead > 0L) {
                    audioContigEnd = audioCursor + cachedAudioAhead;
                }
            }
            boolean pickAudio = audioItag > 0 && audioUri != null && audioClen > 0L
                    && SingleVideoDiskCachePolicy.shouldPrefetchAudioFirst(
                    videoContigEnd, videoClen, audioContigEnd, audioClen);

            long[] plan = null;
            boolean fetchAudio = false;
            if (pickAudio) {
                long[] audioPlan = TubeTubeRustBridge.streamCachePlanPrefetch(
                        gen, true, audioItag, audioCursor,
                        net.budgetBytes, SingleVideoDiskCachePolicy.AUDIO_CHUNK_BYTES, net.budgetBytes);
                if (audioPlan[0] >= 0L && audioPlan[1] > 0L) {
                    plan = audioPlan;
                    fetchAudio = true;
                }
            }
            if (plan == null) {
                long[] videoPlan = TubeTubeRustBridge.streamCachePlanPrefetch(
                        gen, false, videoItag, videoCursor,
                        net.budgetBytes, net.chunkBytes, net.budgetBytes);
                if (videoPlan[0] >= 0L && videoPlan[1] > 0L) {
                    plan = videoPlan;
                    fetchAudio = false;
                }
            }

            if (plan == null) {
                // Reached target disk budget or 100% end of video cleanly!
                if (videoClen > 0L && videoContigEnd >= videoClen
                        && (audioClen <= 0L || audioContigEnd >= audioClen)) {
                    sFullyCachedOnFlash = true;
                }
                long totalMb = stats[1] / SingleVideoDiskCachePolicy.MB;
                if (totalMb > 0 && stats[1] != sLastLoggedMilestoneBytes) {
                    sLastLoggedMilestoneBytes = stats[1];
                    long projMs = TubeTubeRustBridge.streamCacheDiskBufferedMs(
                            gen, 0L, 0L, videoDurMs, videoCursor);
                    Log.i(TAG, "Prefetch COMPLETE videoId=" + loopVideoId + " itag=" + videoItag
                            + " diskCached=" + totalMb + "MB/" + (net.budgetBytes / SingleVideoDiskCachePolicy.MB)
                            + "MB (~" + (projMs / 1000L) + "s) cacheHits="
                            + (sTotalCacheHitBytes / SingleVideoDiskCachePolicy.MB) + "MB");
                }
                return;
            }

            if (cancelToken.get() || gen != sGeneration.get()) {
                return;
            }

            long gapStart = plan[0];
            long gapLen = plan[1];
            int targetItag = fetchAudio ? audioItag : videoItag;
            String targetUri = fetchAudio ? audioUri : videoUri;
            long targetClen = fetchAudio ? audioClen : videoClen;
            long targetDurMs = fetchAudio ? audioDurMs : videoDurMs;
            String cacheKey = TubeTubeRustBridge.canonicalStreamCacheKey(loopVideoId, targetUri);

            DataSpec spec = new DataSpec(Uri.parse(targetUri), gapStart, gapLen, cacheKey);
            sActivePrefetchDataSource = cacheDs;
            try {
                if (cancelToken.get() || gen != sGeneration.get()) {
                    return;
                }
                CacheUtil.cache(
                        spec,
                        cache,
                        loopKeyFactory,
                        cacheDs,
                        scratch,
                        /* priorityTaskManager= */ null,
                        /* priority= */ 0,
                        /* progressListener= */ null,
                        cancelToken,
                        /* enableEOFException= */ false);

                if (gen != sGeneration.get()) {
                    return;
                }
                long actuallyCached = cache.getCachedLength(cacheKey, gapStart, gapLen);
                if (actuallyCached > 0L) {
                    long totalBytes = TubeTubeRustBridge.streamCacheRecordSpan(
                            gen, fetchAudio, targetItag, gapStart, gapStart + actuallyCached, targetClen, targetDurMs);
                    if (fetchAudio) {
                        long newEnd = gapStart + actuallyCached;
                        synchronized (sTrackLock) {
                            if (sAudioTrack.itag == targetItag && newEnd > sAudioTrack.cachedHorizonByte) {
                                sAudioTrack.cachedHorizonByte = newEnd;
                            }
                        }
                    }
                    consecutiveErrors = 0;
                    if (totalBytes > 0L && totalBytes - sLastLoggedMilestoneBytes >= LOG_MILESTONE_STEP_BYTES) {
                        sLastLoggedMilestoneBytes = totalBytes;
                        long projMs = TubeTubeRustBridge.streamCacheDiskBufferedMs(
                                gen, 0L, 0L, videoDurMs, videoCursor);
                        Log.i(TAG, "Prefetched videoId=" + loopVideoId + " itag=" + videoItag
                                + " disk=" + (totalBytes / SingleVideoDiskCachePolicy.MB) + "MB/"
                                + (net.budgetBytes / SingleVideoDiskCachePolicy.MB) + "MB"
                                + " horizon=~" + (projMs / 1000L) + "s");
                    }
                } else {
                    consecutiveErrors++;
                }
            } catch (InterruptedException ie) {
                // Canceled immediately due to app leave / seek / video switch -> exit cleanly!
                return;
            } catch (IOException ioe) {
                if (cancelToken.get() || gen != sGeneration.get()) {
                    return;
                }
                consecutiveErrors++;
                Log.w(TAG, "Prefetch chunk error (" + consecutiveErrors + "/"
                        + MAX_CONSECUTIVE_PREFETCH_ERRORS + "): " + ioe.getMessage());
                if (consecutiveErrors >= MAX_CONSECUTIVE_PREFETCH_ERRORS) {
                    return;
                }
                try {
                    Thread.sleep(600L);
                } catch (InterruptedException ie) {
                    return;
                }
            } finally {
                if (sActivePrefetchDataSource == cacheDs) {
                    sActivePrefetchDataSource = null;
                }
            }

            // Cooperative yield so ExoPlayer playback & UI always win CPU/IO scheduling.
            if (!cancelToken.get()) {
                try {
                    Thread.sleep(60L);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private static final class NetBudget {
        final long budgetBytes;
        final long chunkBytes;

        NetBudget(long budgetBytes, long chunkBytes) {
            this.budgetBytes = budgetBytes;
            this.chunkBytes = chunkBytes;
        }
    }

    private static NetBudget readNetworkAndStorageBudget(Context app) {
        boolean isWifi = false;
        boolean isMetered = true;
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                isMetered = cm.isActiveNetworkMetered();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Network active = cm.getActiveNetwork();
                    NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
                    if (caps != null) {
                        isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
                            isMetered = false;
                        }
                    }
                } else {
                    NetworkInfo ni = cm.getActiveNetworkInfo();
                    if (ni != null && ni.isConnected()) {
                        isWifi = ni.getType() == ConnectivityManager.TYPE_WIFI
                                || ni.getType() == ConnectivityManager.TYPE_ETHERNET;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        long availableBytes = 0L;
        try {
            StatFs stat = new StatFs(app.getCacheDir().getAbsolutePath());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
                availableBytes = stat.getAvailableBytes();
            } else {
                //noinspection deprecation
                availableBytes = (long) stat.getAvailableBlocks() * (long) stat.getBlockSize();
            }
        } catch (Throwable ignored) {
        }

        long budget = SingleVideoDiskCachePolicy.computeDiskBudgetBytes(isWifi, isMetered, availableBytes);
        long chunk = SingleVideoDiskCachePolicy.computeVideoChunkBytes(isWifi, isMetered);
        return new NetBudget(budget, chunk);
    }
}
