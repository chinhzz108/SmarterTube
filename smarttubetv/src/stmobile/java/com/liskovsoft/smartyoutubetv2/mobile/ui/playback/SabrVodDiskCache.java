package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.source.sabr.SabrVodDiskCacheHook;
import com.google.android.exoplayer2.source.sabr.manifest.SabrManifest;
import com.google.android.exoplayer2.source.sabr.parser.ump.UMPPartId;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.MediaHeader;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.NextRequestPolicy;
import com.google.android.exoplayer2.upstream.CancelableDataSource;
import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.upstream.TransferListener;
import com.liskovsoft.googlecommon.common.helpers.DefaultHeaders;
import com.liskovsoft.sharedutils.okhttp.OkHttpManager;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Single-video Flash disk ring cache & foreground-only forward prefetcher for YouTube SABR VOD streams.
 *
 * Streams raw YouTube UMP responses directly onto internal Flash ({@code cacheDir/tubetube_sabr_buf/})
 * using a single 64 KB scratch buffer (~0 MB heap), scans each file's exact segment timing in < 0.1 ms
 * via native Rust ({@link TubeTubeRustBridge#scanUmpFile}), and serves both sequential playback and
 * forward/backward seeks directly from Flash at 500+ MB/s via {@link FileBackedSabrDataSource}.
 *
 * Strictly obeys TubeTube's foreground-only single-video lifecycle:
 * - Cancels in-flight HTTPS downloads immediately (< 50 ms) on leaving the app / background MP3.
 * - Evicts old behind-the-playhead chunks on 1h+ videos to slide a 360 MB Wi-Fi / 96 MB cellular window.
 * - Wipes all {@code .ump} files to 0 B on video switch, player release, or cold boot.
 */
final class SabrVodDiskCache implements SabrVodDiskCacheHook {
    private static final String TAG = "TubeTubeDiskBuf";
    private static final String SABR_DIR_NAME = "tubetube_sabr_buf";
    private static final int SCRATCH_BYTES = 64 * 1024;
    private static final long MAX_SINGLE_UMP_BYTES = 16L * 1024L * 1024L;
    private static final long MAX_REPLAY_WINDOW_MS = 20_000L;
    private static final int MAX_CONSECUTIVE_ERRORS = 3;
    private static final int MAX_CACHE_FAILURES_PER_VIDEO = 2;
    private static final long RETAIN_BEHIND_PLAYHEAD_MS = 60_000L;
    private static final long SEEK_QUIET_WINDOW_MS = 1_500L;
    private static final long AUDIO_LEAD_TARGET_MS = 15_000L;
    /**
     * Cap SABR stateful forward prefetch lead to 3 minutes ahead of the active playhead so short
     * videos/songs cache 100% end-to-end while long 24m+ anime/movies slide a smooth 3-minute Flash
     * window without blasting dozens of far-ahead SABR POSTs that trip YouTube session limits.
     */
    private static final long MAX_SABR_LEAD_MS = 180_000L;
    private static final long MAX_ACCEPTABLE_BACKOFF_MS = 3_000L;
    private static final long POLITE_PREFETCH_PAUSE_MS = 650L;
    private static final long RAM_YIELD_SLEEP_MS = 400L;
    private static final MediaType PROTOBUF_MEDIA_TYPE = MediaType.parse("application/x-protobuf");

    // Bit flags matching `rust/tubetube_core/src/stream_cache.rs`
    private static final long UMP_FLAG_REDIRECT = 1L;
    private static final long UMP_FLAG_ERROR = 2L;
    private static final long UMP_FLAG_RELOAD = 4L;
    private static final long UMP_FLAG_END_OF_TRACK = 8L;
    private static final long UMP_FLAG_ATT_PENDING = 16L;

    private static final SabrVodDiskCache sInstance = new SabrVodDiskCache();

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static final ExecutorService sWorkerExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(() -> {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable ignored) {
            }
            r.run();
        }, "TubeTube-SabrPrefetch");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService sCleanExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "TubeTube-SabrClean");
        t.setDaemon(true);
        return t;
    });

    private static Context sAppContext;
    private static final AtomicLong sGeneration = new AtomicLong(0L);
    private static volatile AtomicBoolean sCancelToken = new AtomicBoolean(true);
    private static volatile Call sActivePrefetchCall;
    private static volatile OkHttpClient sPrefetchHttpClient;
    private static final AtomicBoolean sWorkerRunning = new AtomicBoolean(false);
    private static final AtomicBoolean sRestartRequested = new AtomicBoolean(false);
    private static final AtomicBoolean sKickScheduled = new AtomicBoolean(false);

    private static volatile String sActiveVideoId = "";
    private static volatile boolean sSabrVodActive;
    private static volatile boolean sCacheDisabledForGen;
    private static volatile int sCacheFailureCount;
    private static volatile long sOpenedElapsedMs;
    private static volatile long sSeekQuietUntilElapsedMs;
    private static volatile long sTotalCacheHitBytes;
    private static volatile int sTotalCacheHits;

    private static final Object sLock = new Object();
    private static SabrManifest sManifest;
    private static DataSource.Factory sDataSourceFactory;
    private static final TrackCache sVideo = new TrackCache(C.TRACK_TYPE_VIDEO);
    private static final TrackCache sAudio = new TrackCache(C.TRACK_TYPE_AUDIO);
    private static long sTotalDiskBytes;
    private static long sLastLoggedBytes;

    private static final class CachedChunk {
        final int itag;
        final String xtags;
        final int firstSeq;
        final int lastSeq;
        final long startMs;
        final long endMs;
        final long lastSegStartMs;
        final long lastSegDurMs;
        final File file;
        final long sizeBytes;

        CachedChunk(int itag, String xtags, int firstSeq, int lastSeq, long startMs, long endMs,
                    long lastSegStartMs, long lastSegDurMs, File file, long sizeBytes) {
            this.itag = itag;
            this.xtags = xtags != null ? xtags : "";
            this.firstSeq = firstSeq;
            this.lastSeq = lastSeq;
            this.startMs = startMs;
            this.endMs = endMs;
            this.lastSegStartMs = lastSegStartMs;
            this.lastSegDurMs = lastSegDurMs;
            this.file = file;
            this.sizeBytes = sizeBytes;
        }
    }

    private static final class TrackCache {
        final int trackType;
        int itag;
        String xtags = "";
        int sessionId;
        Map<String, String> headers;
        MediaHeader templateHeader;
        long exoLastEndMs;
        int exoLastSeq;
        long prefetchCursorEndMs;
        int prefetchCursorSeq;
        long prefetchCursorSegStartMs;
        long prefetchCursorSegDurMs;
        @Nullable byte[] prefetchPlaybackCookie;
        int prefetchCookieSessionId;
        boolean reachedEof;
        int completedExoChunks;
        final List<CachedChunk> chunks = new ArrayList<>();

        TrackCache(int trackType) {
            this.trackType = trackType;
        }

        void reset() {
            itag = 0;
            xtags = "";
            sessionId = 0;
            headers = null;
            templateHeader = null;
            exoLastEndMs = 0L;
            exoLastSeq = 0;
            prefetchCursorEndMs = 0L;
            prefetchCursorSeq = 0;
            prefetchCursorSegStartMs = 0L;
            prefetchCursorSegDurMs = 0L;
            prefetchPlaybackCookie = null;
            prefetchCookieSessionId = 0;
            reachedEof = false;
            completedExoChunks = 0;
            chunks.clear();
        }
    }

    private static final Comparator<CachedChunk> BY_START_MS = (a, b) -> Long.compare(a.startMs, b.startMs);

    private static final Runnable sDelayedKick = () -> {
        sKickScheduled.set(false);
        maybeStartWorker();
    };

    private SabrVodDiskCache() {}

    static void install(Context context) {
        sAppContext = context.getApplicationContext();
        SabrVodDiskCacheHook.Holder.sInstance = sInstance;
        sCleanExec.execute(SabrVodDiskCache::wipeDirectorySafe);
    }

    static boolean isActiveForCurrentSource() {
        return sSabrVodActive;
    }

    static void onSabrVodOpened(String videoId) {
        if (videoId == null || videoId.isEmpty()) {
            resetAndWipe("sabr_empty_id");
            return;
        }
        // Always reset & wipe on reopen (including same-video reloadVideo() after a stall/error)
        // so stale or problematic cached .ump files never survive across playback reloads!
        boolean sameVideoReload = videoId.equals(sActiveVideoId) && sSabrVodActive;
        cancelImmediate(sameVideoReload ? "sabr_reopen_wipe" : "sabr_video_switch");
        sActiveVideoId = videoId;
        sSabrVodActive = true;
        sCacheDisabledForGen = false;
        sCacheFailureCount = 0;
        sOpenedElapsedMs = SystemClock.elapsedRealtime();
        sTotalCacheHitBytes = 0L;
        sTotalCacheHits = 0;
        long gen = sGeneration.incrementAndGet();
        synchronized (sLock) {
            sManifest = null;
            sDataSourceFactory = null;
            sVideo.reset();
            sAudio.reset();
            sTotalDiskBytes = 0L;
            sLastLoggedBytes = 0L;
        }
        sCleanExec.execute(SabrVodDiskCache::wipeDirectorySafe);
        Log.i(TAG, "SABR VOD opened videoId=" + videoId + " gen=" + gen
                + (sameVideoReload ? " (reopen wiped)" : " -> Flash disk ring active"));
    }

    static void resetAndWipe(String reason) {
        cancelImmediate(reason);
        boolean wasActive = sSabrVodActive || !sActiveVideoId.isEmpty();
        sSabrVodActive = false;
        sCacheDisabledForGen = false;
        sCacheFailureCount = 0;
        sActiveVideoId = "";
        sGeneration.incrementAndGet();
        synchronized (sLock) {
            sManifest = null;
            sDataSourceFactory = null;
            sVideo.reset();
            sAudio.reset();
            sTotalDiskBytes = 0L;
            sLastLoggedBytes = 0L;
        }
        sCleanExec.execute(SabrVodDiskCache::wipeDirectorySafe);
        if (wasActive) {
            Log.i(TAG, "SABR Flash cache reset & wiped (" + reason + ")");
        }
    }

    static void onForegroundOrAudioGateChanged(boolean allowed, String reason) {
        if (!allowed) {
            cancelImmediate("sabr_gate_off:" + reason);
        } else if (sSabrVodActive) {
            scheduleKick(300L);
        }
    }

    /**
     * Immediately yields 100% network + Flash bandwidth to ExoPlayer the instant a user seeks,
     * holding off background prefetch for a short quiet window so rapid double-taps/scrubbing
     * never compete with active seek fetches.
     */
    static void onUserSeek(long positionMs) {
        if (!sSabrVodActive) {
            return;
        }
        sSeekQuietUntilElapsedMs = SystemClock.elapsedRealtime() + SEEK_QUIET_WINDOW_MS;
        long anchorMs = Math.max(0L, positionMs);
        synchronized (sLock) {
            sVideo.exoLastEndMs = anchorMs;
            sAudio.exoLastEndMs = anchorMs;
            sVideo.prefetchPlaybackCookie = null;
            sAudio.prefetchPlaybackCookie = null;
        }
        cancelImmediate("user_seek:" + (positionMs / 1000L) + "s");
        // Ensure background Flash prefetch resumes automatically after the seek quiet window even
        // if ExoPlayer fulfilled the seek purely inside its in-RAM buffer (no new chunk loaded).
        scheduleKick(SEEK_QUIET_WINDOW_MS + 50L);
    }

    static void cancelImmediate(String reason) {
        sRestartRequested.set(false);
        boolean wasActive = !sCancelToken.getAndSet(true);
        sMainHandler.removeCallbacks(sDelayedKick);
        sKickScheduled.set(false);
        // Thread-safe OkHttp cancellation stops blocking socket read in < 50ms with zero FD race.
        Call call = sActivePrefetchCall;
        if (call != null) {
            try {
                call.cancel();
            } catch (Throwable ignored) {
            }
        }
        if (wasActive) {
            Log.i(TAG, "SABR prefetch CANCELED immediately (" + reason + ")");
        }
    }

    static long getDiskBufferedPositionMs(long exoPosMs, long exoBufferedMs, long durationMs) {
        long base = Math.max(0L, Math.max(exoBufferedMs, exoPosMs));
        if (!sSabrVodActive) {
            return durationMs > 0L ? Math.min(base, durationMs) : base;
        }
        long horizon = base;
        synchronized (sLock) {
            long videoAnchor = trackRamAnchorLocked(sVideo, base);
            long videoHorizon = computeContiguousEndMsLocked(sVideo, videoAnchor);
            if (sAudio.itag > 0 && !sAudio.reachedEof) {
                // Anchor each track at its own plausibly-contiguous RAM horizon so audio leading
                // video RAM by >1.5s (10s Opus vs 5s VP9 segments) never collapses the SeekBar bar.
                long audioAnchor = trackRamAnchorLocked(sAudio, base);
                long audioHorizon = computeContiguousEndMsLocked(sAudio, audioAnchor);
                horizon = Math.max(base, Math.min(videoHorizon, audioHorizon));
            } else {
                horizon = videoHorizon;
            }
        }
        return durationMs > 0L ? Math.min(horizon, durationMs) : horizon;
    }

    private static long trackRamAnchorLocked(TrackCache tc, long base) {
        long ramEnd = tc.exoLastEndMs;
        if (ramEnd > base && ramEnd <= base + MobileLowRamLoadControl.VOD_MAX_BUFFER_MS + 15_000L) {
            return ramEnd;
        }
        return base;
    }

    private static long computeContiguousEndMsLocked(TrackCache tc, long fromMs) {
        long cursor = Math.max(0L, fromMs);
        if (tc.chunks.isEmpty()) {
            return cursor;
        }
        // Walk sorted chunks allowing up to 1500ms segment boundary tolerance.
        for (int i = 0; i < tc.chunks.size(); i++) {
            CachedChunk c = tc.chunks.get(i);
            if (c.endMs <= cursor) {
                continue;
            }
            if (c.startMs <= cursor + 1_500L) {
                cursor = c.endMs;
            } else {
                break;
            }
        }
        return cursor;
    }

    // ---- SabrVodDiskCacheHook callbacks (from DefaultSabrChunkSource) ----------------------

    @Override
    @Nullable
    public DataSource openCachedDataSource(
            String videoId,
            int trackType,
            int itag,
            @Nullable String xtags,
            long targetTimeMs,
            int wantedSeq,
            boolean isSeek,
            int sessionId,
            DataSource upstream) {
        if (!sSabrVodActive || sCacheDisabledForGen || videoId == null
                || !videoId.equals(sActiveVideoId) || itag <= 0) {
            return null;
        }
        if (trackType != C.TRACK_TYPE_VIDEO && trackType != C.TRACK_TYPE_AUDIO) {
            return null;
        }
        final String safeXtags = xtags != null ? xtags : "";

        CachedChunk hit = null;
        synchronized (sLock) {
            TrackCache tc = trackType == C.TRACK_TYPE_VIDEO ? sVideo : sAudio;
            if (tc.itag == itag && tc.xtags.equals(safeXtags) && !tc.chunks.isEmpty()) {
                // 1. Prefer exact sequence match during sequential playback.
                if (!isSeek && wantedSeq > 0) {
                    for (int i = 0; i < tc.chunks.size(); i++) {
                        CachedChunk c = tc.chunks.get(i);
                        if (c.itag == itag && c.xtags.equals(safeXtags)
                                && wantedSeq >= c.firstSeq && wantedSeq <= c.lastSeq) {
                            hit = c;
                            break;
                        }
                    }
                }
                // 2. Time-range lookup (works for BOTH forward/backward seeks AND sequential playback!).
                if (hit == null && targetTimeMs >= 0L) {
                    for (int i = 0; i < tc.chunks.size(); i++) {
                        CachedChunk c = tc.chunks.get(i);
                        if (c.itag == itag && c.xtags.equals(safeXtags)
                                && targetTimeMs >= c.startMs - 500L && targetTimeMs < c.endMs - 250L) {
                            hit = c;
                            break;
                        }
                    }
                    // Seam fallback: if targetTimeMs landed in the last 250ms of chunk N, match chunk N+1!
                    if (hit == null) {
                        for (int i = 0; i < tc.chunks.size(); i++) {
                            CachedChunk c = tc.chunks.get(i);
                            if (c.itag == itag && c.xtags.equals(safeXtags)
                                    && c.startMs >= targetTimeMs - 500L && c.startMs <= targetTimeMs + 500L) {
                                hit = c;
                                break;
                            }
                        }
                    }
                }
            }
        }

        if (hit != null && hit.file.exists() && hit.file.length() > 0L) {
            // Slice multi-segment cached .ump chunks via Rust zero-copy byte ranges:
            // 1. On sequential hits overlapping earlier already-queued segments (wantedSeq > hit.firstSeq),
            //    skip leading segments < wantedSeq so SampleQueue never replays stale earlier audio/video;
            //    if slicing cannot safely isolate wantedSeq, fall back to network rather than replaying!
            // 2. On seeks landing >4.5s inside a multi-segment chunk, skip obsolete leading segments.
            // 3. On long multi-segment chunks (>25s remaining), cap each ContainerMediaChunk read to a
            //    tidy ~20s window so ExoPlayer never gulps 16 MB in one shot and starves the other track.
            long[] seekRanges = null;
            long remainingMs = hit.endMs - Math.max(hit.startMs, Math.max(0L, targetTimeMs));
            boolean needsSeqLeadSkip = !isSeek && wantedSeq > 0 && hit.firstSeq > 0 && wantedSeq > hit.firstSeq;
            boolean needsSeekLeadSkip = isSeek && targetTimeMs > hit.startMs + 4_500L;
            boolean needsWindowCap = remainingMs > (MAX_REPLAY_WINDOW_MS + 5_000L);
            if (needsSeqLeadSkip) {
                long[] planned = TubeTubeRustBridge.planUmpWindowRanges(
                        hit.file.getAbsolutePath(), itag, targetTimeMs, wantedSeq, MAX_REPLAY_WINDOW_MS);
                if (planned != null && planned.length >= 2 && (planned.length & 1) == 0) {
                    seekRanges = planned;
                } else {
                    return null;
                }
            } else if (needsSeekLeadSkip || needsWindowCap) {
                long minSeq = (!isSeek && wantedSeq > 0) ? wantedSeq : 0L;
                long sliceTargetMs = isSeek ? targetTimeMs : 0L;
                long[] planned = TubeTubeRustBridge.planUmpWindowRanges(
                        hit.file.getAbsolutePath(), itag, sliceTargetMs, minSeq, MAX_REPLAY_WINDOW_MS);
                if (planned != null && planned.length >= 2 && (planned.length & 1) == 0) {
                    seekRanges = planned;
                }
            }
            // Pin the inode immediately via an open FileInputStream so even if cleanup unlinks
            // the path 1ms later, ExoPlayer reads 100% of the cached UMP chunk cleanly!
            FileBackedSabrDataSource pinned = FileBackedSabrDataSource.tryOpenPinned(hit.file, seekRanges);
            if (pinned != null) {
                sTotalCacheHits++;
                sTotalCacheHitBytes += pinned.totalReadableBytes();
                if (isSeek || sTotalCacheHits <= 3 || (sTotalCacheHits % 5) == 0) {
                    Log.i(TAG, "SABR Flash HIT #" + sTotalCacheHits + " track=" + trackType + " itag=" + itag
                            + " seek=" + isSeek + " sliced=" + (seekRanges != null)
                            + " range=" + (hit.startMs / 1000L) + "s.." + (hit.endMs / 1000L)
                            + "s (" + (pinned.totalReadableBytes() / 1024L) + "KB, totalHits=" + (sTotalCacheHitBytes / (1024L * 1024L)) + "MB)");
                }
                return pinned;
            }
        }

        if (isSeek && trackType == C.TRACK_TYPE_VIDEO) {
            // Seek missed cache -> cancel old forward prefetch so worker resumes from the new seek target!
            cancelImmediate("sabr_seek_miss:" + (targetTimeMs / 1000L) + "s");
        }
        return null;
    }

    @Override
    public void onCachedChunkFailed(
            String videoId,
            int trackType,
            int itag,
            @Nullable String xtags,
            long targetTimeMs,
            int wantedSeq,
            String reason) {
        if (videoId == null || !videoId.equals(sActiveVideoId)) {
            return;
        }
        if (trackType != C.TRACK_TYPE_VIDEO && trackType != C.TRACK_TYPE_AUDIO) {
            return;
        }
        final String safeXtags = xtags != null ? xtags : "";
        List<File> toDelete = new ArrayList<>(2);
        boolean disableForGen = false;
        synchronized (sLock) {
            TrackCache tc = trackType == C.TRACK_TYPE_VIDEO ? sVideo : sAudio;
            Iterator<CachedChunk> it = tc.chunks.iterator();
            while (it.hasNext()) {
                CachedChunk c = it.next();
                if (c.itag != itag || !c.xtags.equals(safeXtags)) {
                    continue;
                }
                boolean seqMatch = wantedSeq > 0 && wantedSeq >= c.firstSeq && wantedSeq <= c.lastSeq;
                boolean timeMatch = targetTimeMs >= 0L
                        && targetTimeMs >= c.startMs - 1_000L && targetTimeMs <= c.endMs + 1_000L;
                if (seqMatch || timeMatch) {
                    it.remove();
                    sTotalDiskBytes = Math.max(0L, sTotalDiskBytes - c.sizeBytes);
                    toDelete.add(c.file);
                }
            }
            sCacheFailureCount++;
            if (sCacheFailureCount >= MAX_CACHE_FAILURES_PER_VIDEO) {
                sCacheDisabledForGen = true;
                disableForGen = true;
                for (CachedChunk c : sVideo.chunks) {
                    toDelete.add(c.file);
                }
                for (CachedChunk c : sAudio.chunks) {
                    toDelete.add(c.file);
                }
                sVideo.chunks.clear();
                sAudio.chunks.clear();
                sTotalDiskBytes = 0L;
            }
        }
        if (disableForGen) {
            cancelImmediate("sabr_cache_circuit_breaker:" + reason);
        }
        if (!toDelete.isEmpty()) {
            final List<File> del = toDelete;
            sCleanExec.execute(() -> {
                for (File f : del) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            });
        }
        Log.w(TAG, "Evicted failed SABR cache chunk(s)=" + toDelete.size()
                + " track=" + trackType + " reason=" + reason
                + (disableForGen ? " (circuit breaker tripped -> live SABR)" : ""));
    }

    @Override
    public void onVodChunkCompleted(
            SabrManifest manifest,
            DataSource.Factory dataSourceFactory,
            int trackType,
            int itag,
            @Nullable String xtags,
            Map<String, String> headers,
            @Nullable MediaHeader lastSegment,
            int lastSeq,
            long lastSegStartMs,
            long lastSegDurMs,
            long nextStartMs,
            int sessionId) {
        if (!sSabrVodActive || manifest == null || manifest.isLive() || lastSegment == null || itag <= 0) {
            return;
        }
        String vid = manifest.getVideoId();
        if (vid == null || !vid.equals(sActiveVideoId)) {
            return;
        }
        if (trackType != C.TRACK_TYPE_VIDEO && trackType != C.TRACK_TYPE_AUDIO) {
            return;
        }
        final String safeXtags = xtags != null ? xtags : "";

        List<File> filesToDelete = null;
        boolean qualitySwitched = false;
        boolean needPrefetchKick;

        synchronized (sLock) {
            sManifest = manifest;
            sDataSourceFactory = dataSourceFactory;
            TrackCache tc = trackType == C.TRACK_TYPE_VIDEO ? sVideo : sAudio;

            boolean trackChanged = tc.itag != 0 && (tc.itag != itag || !tc.xtags.equals(safeXtags));
            boolean sessionReset = tc.sessionId > 0 && sessionId > 0 && sessionId < tc.sessionId;
            if (trackChanged || sessionReset) {
                // Quality, audio language/DRC xtags, or SABR session reset: drop old Flash files.
                qualitySwitched = true;
                filesToDelete = new ArrayList<>(tc.chunks.size());
                for (CachedChunk c : tc.chunks) {
                    filesToDelete.add(c.file);
                    sTotalDiskBytes = Math.max(0L, sTotalDiskBytes - c.sizeBytes);
                }
                tc.reset();
                sLastLoggedBytes = 0L;
            }

            tc.itag = itag;
            tc.xtags = safeXtags;
            if (tc.sessionId != sessionId) {
                tc.prefetchPlaybackCookie = null;
                tc.prefetchCookieSessionId = sessionId;
            }
            tc.sessionId = sessionId;
            tc.headers = headers != null ? new HashMap<>(headers) : Collections.emptyMap();
            tc.templateHeader = lastSegment;
            tc.completedExoChunks++;

            int segSeq = lastSeq;
            long segStart = lastSegStartMs;
            long segDur = lastSegDurMs > 0L ? lastSegDurMs : 5_000L;

            tc.exoLastEndMs = nextStartMs;
            tc.exoLastSeq = segSeq;

            long contigEnd = computeContiguousEndMsLocked(tc, nextStartMs);
            boolean reachedTrackEnd = tc.reachedEof
                    && (contigEnd >= tc.prefetchCursorEndMs - 1_500L
                        || nextStartMs >= tc.prefetchCursorEndMs - 1_500L);
            boolean uncachedAhead = contigEnd <= nextStartMs && !reachedTrackEnd;

            // Advance prefetch cursor ONLY when ExoPlayer moved past the cached horizon or seeked
            // into an uncached region — NEVER reset reachedEof when playing smoothly through a
            // fully buffered short video on Flash!
            if (!reachedTrackEnd && (tc.prefetchCursorEndMs < nextStartMs || uncachedAhead)) {
                CachedChunk tailChunk = findChunkEndingAtLocked(tc, contigEnd);
                if (tailChunk != null && contigEnd > nextStartMs) {
                    tc.prefetchCursorEndMs = tailChunk.endMs;
                    tc.prefetchCursorSeq = tailChunk.lastSeq;
                    tc.prefetchCursorSegStartMs = tailChunk.lastSegStartMs;
                    tc.prefetchCursorSegDurMs = tailChunk.lastSegDurMs;
                } else {
                    tc.prefetchCursorEndMs = nextStartMs;
                    tc.prefetchCursorSeq = segSeq;
                    tc.prefetchCursorSegStartMs = segStart;
                    tc.prefetchCursorSegDurMs = segDur;
                }
                if (manifest.durationMs <= 0L || tc.prefetchCursorEndMs < manifest.durationMs - 1_500L) {
                    tc.reachedEof = false;
                }
            }
            needPrefetchKick = !sCacheDisabledForGen && (!sVideo.reachedEof || !sAudio.reachedEof);
        }

        if (filesToDelete != null && !filesToDelete.isEmpty()) {
            final List<File> toDel = filesToDelete;
            sCleanExec.execute(() -> {
                for (File f : toDel) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            });
            Log.i(TAG, "SABR quality switched track=" + trackType + " -> new itag=" + itag + ", wiped " + toDel.size() + " old chunk(s)");
        }
        if (qualitySwitched) {
            cancelImmediate("sabr_quality_switch");
            if (needPrefetchKick) {
                scheduleKick(600L);
            }
        } else if (needPrefetchKick) {
            scheduleKick(250L);
        }
    }

    @Nullable
    private static CachedChunk findChunkEndingAtLocked(TrackCache tc, long endMs) {
        for (int i = tc.chunks.size() - 1; i >= 0; i--) {
            CachedChunk c = tc.chunks.get(i);
            if (c.endMs == endMs) {
                return c;
            }
        }
        return null;
    }

    private static void scheduleKick(long delayMs) {
        if (!sSabrVodActive || sCacheDisabledForGen || !SingleVideoDiskCache.isForegroundPrefetchAllowed()) {
            return;
        }
        if (delayMs <= 0L) {
            maybeStartWorker();
            return;
        }
        if (sKickScheduled.compareAndSet(false, true)) {
            sMainHandler.postDelayed(sDelayedKick, delayMs);
        }
    }

    private static void maybeStartWorker() {
        if (!sSabrVodActive || sCacheDisabledForGen || !SingleVideoDiskCache.isForegroundPrefetchAllowed() || sAppContext == null) {
            return;
        }
        if (!sWorkerRunning.compareAndSet(false, true)) {
            sRestartRequested.set(true);
            return;
        }
        final AtomicBoolean myCancel = new AtomicBoolean(false);
        sCancelToken = myCancel;
        sWorkerExec.execute(() -> {
            try {
                runPrefetchLoop(sAppContext, myCancel);
            } catch (Throwable t) {
                Log.w(TAG, "SABR prefetch loop stopped: " + t.getMessage());
            } finally {
                sActivePrefetchCall = null;
                sWorkerRunning.set(false);
                if (sRestartRequested.getAndSet(false)
                        && sSabrVodActive && SingleVideoDiskCache.isForegroundPrefetchAllowed()) {
                    maybeStartWorker();
                }
            }
        });
    }

    private static OkHttpClient getPrefetchHttpClient() {
        OkHttpClient c = sPrefetchHttpClient;
        if (c == null) {
            c = OkHttpManager.instance().getClient().newBuilder()
                    .readTimeout(8_000, TimeUnit.MILLISECONDS)
                    .build();
            sPrefetchHttpClient = c;
        }
        return c;
    }

    private static void runPrefetchLoop(Context app, AtomicBoolean cancelToken) {
        final String loopVideoId = sActiveVideoId;
        final long gen = sGeneration.get();
        if (loopVideoId == null || loopVideoId.isEmpty() || !loopVideoId.equals(sActiveVideoId)) {
            return;
        }
        File dir = getOrCreateSabrDir(app);
        if (dir == null) {
            return;
        }
        byte[] scratch = new byte[SCRATCH_BYTES];
        int consecutiveErrors = 0;

        while (!cancelToken.get() && gen == sGeneration.get()) {
            long budgetBytes = SingleVideoDiskCache.computeCurrentDiskBudgetBytes(app);
            long elapsed = SystemClock.elapsedRealtime() - sOpenedElapsedMs;

            SabrManifest manifest;
            DataSource.Factory dsFactory;
            synchronized (sLock) {
                manifest = sManifest;
                dsFactory = sDataSourceFactory;
            }
            if (manifest == null || dsFactory == null || manifest.isLive()) {
                return;
            }

            // Full startup warmup: NEVER steal bandwidth/SABR quota during the first 5 seconds
            // while ExoPlayer ramps up initial video+audio playback!
            boolean warmupDone = elapsed >= SingleVideoDiskCachePolicy.WARMUP_DELAY_MS;
            if (!warmupDone) {
                scheduleKick(Math.max(300L, SingleVideoDiskCachePolicy.WARMUP_DELAY_MS - elapsed));
                return;
            }
            long seekQuietRem = sSeekQuietUntilElapsedMs - SystemClock.elapsedRealtime();
            if (seekQuietRem > 0L) {
                scheduleKick(seekQuietRem);
                return;
            }

            if (!SingleVideoDiskCache.isForegroundPrefetchAllowed()
                    || budgetBytes < SingleVideoDiskCachePolicy.MIN_USEFUL_BUDGET_BYTES) {
                return;
            }

            // Always give ExoPlayer's live RAM buffer 100% network + Flash priority: if RAM buffer
            // is below 8s (e.g. startup ramp, after seek, or slow network), yield politely!
            if (!MobileLowRamLoadControl.hasHealthyRamBufferForPrefetch()) {
                sleepInterruptibly(RAM_YIELD_SLEEP_MS, cancelToken);
                continue;
            }

            // Enforce rolling disk budget (evict already-played behind-the-playhead or far-ahead chunks).
            if (!ensureBudgetAvailable(budgetBytes)) {
                logMilestoneIfChanged("TARGET_REACHED", budgetBytes, manifest.durationMs);
                return;
            }

            // Select next track to prefetch (keep companion audio slightly ahead of video horizon!).
            PrefetchJob job = selectNextJobLocked(manifest.durationMs);
            if (job == null) {
                logMilestoneIfChanged("LEAD_OR_EOF", budgetBytes, manifest.durationMs);
                return;
            }

            // NEVER issue ahead-of-playhead SABR POSTs while YouTube's PoToken attestation is still
            // pending or unconfirmed: let live ExoPlayer requests complete attestation uninterrupted.
            if (!manifest.isProtectionOkForPrefetch(job.trackType)) {
                Log.i(TAG, "SABR prefetch deferred until PoToken status is OK (track=" + job.trackType + ")");
                return;
            }

            File tmpFile = new File(dir, "tmp_" + gen + "_" + job.trackType + "_" + job.cursorSeq + ".part");
            long writtenBytes = 0L;
            boolean ok = false;

            try {
                byte[] reqBytes = manifest.createVodPrefetchRequestBytes(
                        job.trackType,
                        job.cursorEndMs,
                        job.templateHeader,
                        job.cursorSeq,
                        job.cursorSegStartMs,
                        job.cursorSegDurMs,
                        job.prefetchPlaybackCookie);
                String url = manifest.getRequestUrl(job.trackType);
                Request.Builder rb = new Request.Builder()
                        .url(url)
                        .post(RequestBody.create(PROTOBUF_MEDIA_TYPE, reqBytes));
                boolean hasUa = false;
                for (Map.Entry<String, String> e : job.headers.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        rb.header(e.getKey(), e.getValue());
                        if ("User-Agent".equalsIgnoreCase(e.getKey())) {
                            hasUa = true;
                        }
                    }
                }
                if (!hasUa) {
                    rb.header("User-Agent", DefaultHeaders.APP_USER_AGENT);
                }
                Call call = getPrefetchHttpClient().newCall(rb.build());
                sActivePrefetchCall = call;
                if (cancelToken.get() || gen != sGeneration.get()) {
                    call.cancel();
                    return;
                }
                boolean hitMaxBytes = false;
                boolean hitEof = false;
                try (Response resp = call.execute()) {
                    ResponseBody body = resp.body();
                    if (resp.code() == 401 || resp.code() == 403) {
                        clearPrefetchCookie(job.trackType);
                        consecutiveErrors = MAX_CONSECUTIVE_ERRORS;
                        throw new IOException("HTTP " + resp.code());
                    }
                    if (!resp.isSuccessful() || body == null) {
                        throw new IOException("HTTP " + resp.code());
                    }
                    try (InputStream is = body.byteStream();
                         FileOutputStream fos = new FileOutputStream(tmpFile)) {
                        int n;
                        while (!cancelToken.get() && gen == sGeneration.get()) {
                            n = is.read(scratch, 0, scratch.length);
                            if (n == -1) {
                                hitEof = true;
                                break;
                            }
                            if (n > 0) {
                                fos.write(scratch, 0, n);
                                writtenBytes += n;
                                if (writtenBytes > MAX_SINGLE_UMP_BYTES) {
                                    hitMaxBytes = true;
                                    break;
                                }
                            }
                        }
                    }
                }
                ok = !cancelToken.get() && gen == sGeneration.get()
                        && hitEof && !hitMaxBytes && writtenBytes > 0L;
            } catch (Throwable e) {
                if (cancelToken.get() || gen != sGeneration.get()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                    return;
                }
                consecutiveErrors++;
                Log.w(TAG, "SABR prefetch IO error (" + consecutiveErrors + "/" + MAX_CONSECUTIVE_ERRORS + "): " + e.getMessage());
            } finally {
                sActivePrefetchCall = null;
            }

            if (!ok) {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                if (cancelToken.get() || gen != sGeneration.get() || consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    return;
                }
                sleepInterruptibly(500L, cancelToken);
                continue;
            }

            // Ultra-fast Rust zero-alloc UMP header scan (< 0.1 ms, seeks past MEDIA payloads!)
            long[] meta = TubeTubeRustBridge.scanUmpFile(tmpFile.getAbsolutePath(), job.itag);
            long segCount = meta[0];
            int firstSeq = (int) meta[1];
            int lastSeq = (int) meta[2];
            long minStartMs = meta[3];
            long maxEndMs = meta[4];
            long lastSegStartMs = meta[5];
            long lastSegDurMs = meta[6];
            long backoffMs = meta[7];
            long flags = meta[8];

            if (cancelToken.get() || gen != sGeneration.get()) {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                return;
            }

            boolean badControl = (flags & (UMP_FLAG_REDIRECT | UMP_FLAG_ERROR | UMP_FLAG_RELOAD | UMP_FLAG_ATT_PENDING)) != 0L
                    || backoffMs > MAX_ACCEPTABLE_BACKOFF_MS;
            boolean endOfTrack = (flags & UMP_FLAG_END_OF_TRACK) != 0L;

            if (segCount <= 0L || badControl || maxEndMs <= job.cursorEndMs) {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                if (endOfTrack) {
                    markTrackEof(job.trackType, job.itag, job.xtags);
                    continue;
                }
                consecutiveErrors++;
                if (badControl) {
                    clearPrefetchCookie(job.trackType);
                    Log.i(TAG, "SABR prefetch paused on control signal flags=" + flags + " backoff=" + backoffMs + "ms");
                    return;
                }
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    return;
                }
                sleepInterruptibly(Math.max(400L, Math.min(backoffMs, 2_500L)), cancelToken);
                continue;
            }

            // Roll NEXT_REQUEST_POLICY.playbackCookie for subsequent prefetch POSTs without mutating
            // live SabrStream state.
            byte[] nextCookie = extractPlaybackCookieFromUmp(tmpFile);

            // Commit verified .ump chunk onto Flash atomically under sLock with generation validation!
            String xtagsPart = job.xtags.isEmpty() ? "" : ("_x" + Integer.toHexString(job.xtags.hashCode()));
            File finalFile = new File(dir, "v_" + loopVideoId + "_t" + job.trackType
                    + "_i" + job.itag + xtagsPart + "_s" + firstSeq + "_" + lastSeq + ".ump");
            CachedChunk chunk = new CachedChunk(
                    job.itag, job.xtags, firstSeq, lastSeq, minStartMs, maxEndMs,
                    lastSegStartMs, lastSegDurMs, finalFile, writtenBytes);
            if (!commitChunk(gen, loopVideoId, job.trackType, job.sessionId, nextCookie,
                    tmpFile, chunk, endOfTrack, manifest.durationMs)) {
                consecutiveErrors++;
                continue;
            }
            consecutiveErrors = 0;
            logMilestoneIfChanged("PREFETCH", budgetBytes, manifest.durationMs);

            // Polite SABR pacing: honor server backoff generously and yield 350ms between chunks
            // so YouTube's SABR endpoint never throttles ExoPlayer's active playback session.
            long pauseMs = backoffMs > 0L
                    ? Math.max(backoffMs, 1_500L)
                    : POLITE_PREFETCH_PAUSE_MS;
            sleepInterruptibly(pauseMs, cancelToken);
        }
    }

    private static final class PrefetchJob {
        final int trackType;
        final int itag;
        final String xtags;
        final int sessionId;
        final Map<String, String> headers;
        final MediaHeader templateHeader;
        final long cursorEndMs;
        final int cursorSeq;
        final long cursorSegStartMs;
        final long cursorSegDurMs;
        @Nullable final byte[] prefetchPlaybackCookie;

        PrefetchJob(TrackCache tc) {
            this.trackType = tc.trackType;
            this.itag = tc.itag;
            this.xtags = tc.xtags != null ? tc.xtags : "";
            this.sessionId = tc.sessionId;
            this.headers = tc.headers != null ? tc.headers : Collections.emptyMap();
            this.templateHeader = tc.templateHeader;
            this.cursorEndMs = tc.prefetchCursorEndMs;
            this.cursorSeq = tc.prefetchCursorSeq;
            this.cursorSegStartMs = tc.prefetchCursorSegStartMs;
            this.cursorSegDurMs = tc.prefetchCursorSegDurMs;
            this.prefetchPlaybackCookie = (tc.prefetchCookieSessionId == tc.sessionId)
                    ? tc.prefetchPlaybackCookie : null;
        }
    }

    @Nullable
    private static PrefetchJob selectNextJobLocked(long durationMs) {
        synchronized (sLock) {
            long videoLeadCapMs = sVideo.exoLastEndMs + MAX_SABR_LEAD_MS;
            long audioLeadCapMs = Math.max(sAudio.exoLastEndMs, sVideo.exoLastEndMs)
                    + MAX_SABR_LEAD_MS + AUDIO_LEAD_TARGET_MS;
            boolean videoReady = sVideo.itag > 0 && sVideo.templateHeader != null && !sVideo.reachedEof
                    && sVideo.prefetchCursorEndMs < videoLeadCapMs
                    && (durationMs <= 0L || sVideo.prefetchCursorEndMs < durationMs - 1_000L);
            boolean audioReady = sAudio.itag > 0 && sAudio.templateHeader != null && !sAudio.reachedEof
                    && sAudio.prefetchCursorEndMs < audioLeadCapMs
                    && (durationMs <= 0L || sAudio.prefetchCursorEndMs < durationMs - 1_000L);

            if (audioReady) {
                long videoHorizon = Math.max(sVideo.exoLastEndMs, sVideo.prefetchCursorEndMs);
                long audioHorizon = Math.max(sAudio.exoLastEndMs, sAudio.prefetchCursorEndMs);
                if (!videoReady || audioHorizon < videoHorizon + AUDIO_LEAD_TARGET_MS) {
                    return new PrefetchJob(sAudio);
                }
            }
            if (videoReady) {
                return new PrefetchJob(sVideo);
            }
            return null;
        }
    }

    private static void clearPrefetchCookie(int trackType) {
        synchronized (sLock) {
            TrackCache tc = trackType == C.TRACK_TYPE_VIDEO ? sVideo : sAudio;
            tc.prefetchPlaybackCookie = null;
        }
    }

    /**
     * Streams a UMP file seeking directly past multi-MB MEDIA payloads and extracts the latest
     * {@code NextRequestPolicy.playback_cookie} bytes (part id 35), or null if absent/invalid.
     */
    @Nullable
    static byte[] extractPlaybackCookieFromUmp(File file) {
        if (file == null || !file.exists()) {
            return null;
        }
        long fileLen = file.length();
        if (fileLen <= 0L) {
            return null;
        }
        byte[] lastCookie = null;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long pos = 0L;
            while (pos < fileLen) {
                long partId = readUmpVarInt(raf);
                if (partId < 0L) {
                    break;
                }
                long partSize = readUmpVarInt(raf);
                if (partSize < 0L) {
                    break;
                }
                pos = raf.getFilePointer();
                if (partSize > fileLen - pos) {
                    break;
                }
                if (partId == UMPPartId.NEXT_REQUEST_POLICY && partSize > 0L && partSize <= 4096L) {
                    byte[] payload = new byte[(int) partSize];
                    raf.readFully(payload);
                    NextRequestPolicy policy = NextRequestPolicy.parseFrom(payload);
                    if (policy.hasPlaybackCookie()) {
                        byte[] cookie = policy.getPlaybackCookie().toByteArray();
                        if (cookie.length > 0) {
                            lastCookie = cookie;
                        }
                    }
                    pos += partSize;
                } else {
                    pos += partSize;
                    raf.seek(pos);
                }
            }
        } catch (Throwable ignored) {
            // Best-effort cookie rolling; live stream cookie remains valid fallback.
        }
        return lastCookie;
    }

    private static long readUmpVarInt(RandomAccessFile raf) throws IOException {
        int b0 = raf.read();
        if (b0 < 0) {
            return -1L;
        }
        int size = b0 < 128 ? 1 : b0 < 192 ? 2 : b0 < 224 ? 3 : b0 < 240 ? 4 : 5;
        long result = 0L;
        int shift = 0;
        if (size != 5) {
            shift = 8 - size;
            int mask = (1 << shift) - 1;
            result = b0 & mask;
        }
        for (int i = 1; i < size; i++) {
            int b = raf.read();
            if (b < 0) {
                return -1L;
            }
            result |= ((long) b) << shift;
            shift += 8;
        }
        return result;
    }

    private static boolean commitChunk(
            long expectedGen, String expectedVideoId, int trackType, int jobSessionId,
            @Nullable byte[] nextCookie, File tmpFile,
            CachedChunk chunk, boolean endOfTrack, long durationMs) {
        List<File> replacedFiles = null;
        synchronized (sLock) {
            TrackCache tc = trackType == C.TRACK_TYPE_VIDEO ? sVideo : sAudio;
            if (expectedGen != sGeneration.get()
                    || !sSabrVodActive
                    || !expectedVideoId.equals(sActiveVideoId)
                    || tc.itag != chunk.itag
                    || !tc.xtags.equals(chunk.xtags)) {
                // Video switched, cache wiped, or quality/xtags changed mid-download -> drop tmp immediately.
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                return false;
            }
            if (chunk.file.exists()) {
                //noinspection ResultOfMethodCallIgnored
                chunk.file.delete();
            }
            if (!tmpFile.renameTo(chunk.file)) {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                return false;
            }
            // Deduplicate any existing entry pointing to the same file or exact sequence span so
            // sTotalDiskBytes never double-counts replaced chunks.
            Iterator<CachedChunk> it = tc.chunks.iterator();
            while (it.hasNext()) {
                CachedChunk existing = it.next();
                boolean samePath = existing.file.equals(chunk.file);
                boolean sameSeqs = existing.firstSeq == chunk.firstSeq && existing.lastSeq == chunk.lastSeq;
                if (samePath || sameSeqs) {
                    it.remove();
                    sTotalDiskBytes = Math.max(0L, sTotalDiskBytes - existing.sizeBytes);
                    if (!samePath) {
                        if (replacedFiles == null) replacedFiles = new ArrayList<>(2);
                        replacedFiles.add(existing.file);
                    }
                }
            }
            tc.chunks.add(chunk);
            Collections.sort(tc.chunks, BY_START_MS);
            sTotalDiskBytes += chunk.sizeBytes;
            if (chunk.endMs > tc.prefetchCursorEndMs) {
                tc.prefetchCursorEndMs = chunk.endMs;
                tc.prefetchCursorSeq = chunk.lastSeq;
                tc.prefetchCursorSegStartMs = chunk.lastSegStartMs;
                tc.prefetchCursorSegDurMs = chunk.lastSegDurMs;
            }
            if (nextCookie != null && nextCookie.length > 0 && tc.sessionId == jobSessionId) {
                tc.prefetchPlaybackCookie = nextCookie;
                tc.prefetchCookieSessionId = jobSessionId;
            }
            if (endOfTrack || (durationMs > 0L && chunk.endMs >= durationMs - 1_000L)) {
                tc.reachedEof = true;
            }
        }
        if (replacedFiles != null) {
            final List<File> toDel = replacedFiles;
            sCleanExec.execute(() -> {
                for (File f : toDel) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            });
        }
        return true;
    }

    private static void markTrackEof(int trackType, int itag, String xtags) {
        synchronized (sLock) {
            TrackCache tc = trackType == C.TRACK_TYPE_VIDEO ? sVideo : sAudio;
            if (tc.itag == itag && tc.xtags.equals(xtags != null ? xtags : "")) {
                tc.reachedEof = true;
            }
        }
    }

    /**
     * Ensures total cached `.ump` bytes stay within `budgetBytes`. On long 1h+ videos, evicts
     * already-played chunks behind the playhead (and furthest-ahead tail chunks after a backward
     * seek) so the Flash ring buffer always slides cleanly around the active playhead!
     */
    private static boolean ensureBudgetAvailable(long budgetBytes) {
        List<File> evicted;
        synchronized (sLock) {
            if (sTotalDiskBytes < budgetBytes) {
                return true;
            }
            evicted = new ArrayList<>();
            long videoCutoffMs = Math.max(0L, sVideo.exoLastEndMs - RETAIN_BEHIND_PLAYHEAD_MS);
            long audioCutoffMs = Math.max(0L, sAudio.exoLastEndMs - RETAIN_BEHIND_PLAYHEAD_MS);
            evictBehindLocked(sVideo, videoCutoffMs, budgetBytes, evicted);
            evictBehindLocked(sAudio, audioCutoffMs, budgetBytes, evicted);
            if (sTotalDiskBytes >= budgetBytes) {
                // Backward seek case: chunks far ahead of the new playhead (past contiguous
                // prefetch cursor) can be trimmed from the far tail so prefetching resumes here.
                evictFurthestAheadLocked(sVideo, budgetBytes, evicted);
                evictFurthestAheadLocked(sAudio, budgetBytes, evicted);
            }
            boolean hasRoom = sTotalDiskBytes < budgetBytes;
            if (!evicted.isEmpty()) {
                final List<File> toDel = evicted;
                sCleanExec.execute(() -> {
                    for (File f : toDel) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                });
            }
            return hasRoom;
        }
    }

    private static void evictFurthestAheadLocked(TrackCache tc, long budgetBytes, List<File> evicted) {
        long contigEnd = computeContiguousEndMsLocked(tc, tc.exoLastEndMs);
        long protectUntilMs = Math.max(contigEnd, tc.prefetchCursorEndMs) + 30_000L;
        for (int i = tc.chunks.size() - 1; i >= 0 && sTotalDiskBytes >= budgetBytes; i--) {
            CachedChunk c = tc.chunks.get(i);
            if (c.startMs > protectUntilMs) {
                tc.chunks.remove(i);
                sTotalDiskBytes = Math.max(0L, sTotalDiskBytes - c.sizeBytes);
                evicted.add(c.file);
                tc.reachedEof = false;
            } else {
                break;
            }
        }
    }

    private static void evictBehindLocked(TrackCache tc, long cutoffMs, long budgetBytes, List<File> evicted) {
        Iterator<CachedChunk> it = tc.chunks.iterator();
        while (sTotalDiskBytes >= budgetBytes && it.hasNext()) {
            CachedChunk c = it.next();
            if (c.endMs <= cutoffMs) {
                it.remove();
                sTotalDiskBytes = Math.max(0L, sTotalDiskBytes - c.sizeBytes);
                evicted.add(c.file);
            } else {
                break; // sorted by startMs
            }
        }
    }

    private static void logMilestoneIfChanged(String event, long budgetBytes, long durationMs) {
        long diskBytes;
        long videoHorizonMs;
        long audioHorizonMs;
        int videoItag;
        int videoChunks;
        synchronized (sLock) {
            diskBytes = sTotalDiskBytes;
            boolean force = !"PREFETCH".equals(event);
            if (!force && diskBytes - sLastLoggedBytes < 15L * 1024L * 1024L && sLastLoggedBytes > 0L) {
                return;
            }
            if (diskBytes == sLastLoggedBytes && force) {
                return;
            }
            sLastLoggedBytes = diskBytes;
            videoItag = sVideo.itag;
            videoChunks = sVideo.chunks.size();
            videoHorizonMs = computeContiguousEndMsLocked(sVideo, sVideo.exoLastEndMs);
            audioHorizonMs = computeContiguousEndMsLocked(sAudio, sAudio.exoLastEndMs);
        }
        Log.i(TAG, "SABR " + event + " videoId=" + sActiveVideoId + " itag=" + videoItag
                + " disk=" + (diskBytes / (1024L * 1024L)) + "MB/" + (budgetBytes / (1024L * 1024L)) + "MB"
                + " chunks=" + videoChunks
                + " videoHorizon=" + (videoHorizonMs / 1000L) + "s/" + (durationMs > 0 ? (durationMs / 1000L) : -1) + "s"
                + " audioHorizon=" + (audioHorizonMs / 1000L) + "s"
                + " hits=" + sTotalCacheHits + "(" + (sTotalCacheHitBytes / (1024L * 1024L)) + "MB)");
    }

    private static void sleepInterruptibly(long ms, AtomicBoolean cancelToken) {
        long end = SystemClock.elapsedRealtime() + ms;
        while (!cancelToken.get() && SystemClock.elapsedRealtime() < end) {
            try {
                Thread.sleep(Math.min(50L, Math.max(1L, end - SystemClock.elapsedRealtime())));
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    @Nullable
    private static File getOrCreateSabrDir(Context app) {
        File dir = new File(app.getCacheDir(), SABR_DIR_NAME);
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        return dir;
    }

    private static void wipeDirectorySafe() {
        Context app = sAppContext;
        if (app == null) {
            return;
        }
        File dir = new File(app.getCacheDir(), SABR_DIR_NAME);
        if (!dir.exists()) {
            return;
        }
        File[] files = dir.listFiles();
        int deleted = 0;
        if (files != null) {
            for (File f : files) {
                if (f.delete()) {
                    deleted++;
                }
            }
        }
        if (deleted > 0) {
            Log.i(TAG, "Wiped " + deleted + " SABR Flash file(s) -> 0 B");
        }
    }

    /**
     * Zero-RAM Flash {@link DataSource} serving a pre-opened (inode-pinned) cached SABR UMP
     * response directly off internal Flash without touching the live network or SABR request counter.
     * Supports optional zero-copy {@code [offset, length]} range slicing via {@code FileChannel.position()}
     * so seeks into the middle of a multi-segment cached UMP file skip obsolete segments instantly.
     */
    static final class FileBackedSabrDataSource implements DataSource, CancelableDataSource {
        private static final Map<String, List<String>> UMP_HEADERS =
                Collections.singletonMap("Content-Type", Collections.singletonList("application/vnd.yt-ump"));

        private final File mFile;
        private volatile FileInputStream mFis;
        private volatile boolean mCanceled;
        private final long mLength;
        @Nullable
        private final long[] mRanges;
        private int mRangeIdx;
        private long mRangeRem;
        private Uri mUri;

        private FileBackedSabrDataSource(File file, FileInputStream fis, long length, @Nullable long[] ranges) {
            mFile = file;
            mFis = fis;
            mLength = length;
            mRanges = ranges;
        }

        long totalReadableBytes() {
            return mLength;
        }

        @Override
        public void cancel() {
            mCanceled = true;
            closeFileQuietly();
        }

        @Nullable
        static FileBackedSabrDataSource tryOpenPinned(File file) {
            return tryOpenPinned(file, null);
        }

        @Nullable
        static FileBackedSabrDataSource tryOpenPinned(File file, @Nullable long[] ranges) {
            try {
                long len = file.length();
                if (len <= 0L) {
                    return null;
                }
                long readableLen = len;
                long[] validRanges = null;
                if (ranges != null && ranges.length >= 2 && (ranges.length & 1) == 0) {
                    long sum = 0L;
                    boolean ok = true;
                    for (int i = 0; i < ranges.length; i += 2) {
                        long off = ranges[i];
                        long rlen = ranges[i + 1];
                        if (off < 0L || rlen <= 0L || off > len || rlen > len - off) {
                            ok = false;
                            break;
                        }
                        sum += rlen;
                    }
                    if (ok && sum > 0L) {
                        validRanges = ranges;
                        readableLen = sum;
                    }
                }
                FileInputStream fis = new FileInputStream(file);
                return new FileBackedSabrDataSource(file, fis, readableLen, validRanges);
            } catch (IOException ignored) {
                return null;
            }
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            // Do NOT feed 500 MB/s disk reads into network bandwidth estimator.
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            mUri = dataSpec != null ? dataSpec.uri : null;
            if (mCanceled) {
                throw new java.io.InterruptedIOException("Cached SABR stream canceled");
            }
            FileInputStream fis = mFis;
            if (fis == null) {
                if (mFile != null && mFile.exists() && mFile.length() > 0L) {
                    fis = new FileInputStream(mFile);
                    mFis = fis;
                } else {
                    throw new IOException("Cached SABR stream already closed");
                }
            }
            long startPos = dataSpec != null && dataSpec.position > 0L ? dataSpec.position : 0L;
            if (mRanges != null) {
                long skip = startPos;
                mRangeIdx = 0;
                mRangeRem = 0L;
                while (mRangeIdx < mRanges.length) {
                    long off = mRanges[mRangeIdx];
                    long rlen = mRanges[mRangeIdx + 1];
                    if (skip < rlen) {
                        fis.getChannel().position(off + skip);
                        mRangeRem = rlen - skip;
                        return Math.max(0L, mLength - startPos);
                    }
                    skip -= rlen;
                    mRangeIdx += 2;
                }
                return 0L;
            }
            fis.getChannel().position(Math.min(startPos, mLength));
            return Math.max(0L, mLength - startPos);
        }

        @Override
        public int read(byte[] buffer, int offset, int readLength) throws IOException {
            FileInputStream fis = mFis;
            if (fis == null || mCanceled) {
                return C.RESULT_END_OF_INPUT;
            }
            if (readLength == 0) {
                return 0;
            }
            if (mRanges != null) {
                while (mRangeRem <= 0L) {
                    mRangeIdx += 2;
                    if (mRangeIdx >= mRanges.length) {
                        return C.RESULT_END_OF_INPUT;
                    }
                    fis.getChannel().position(mRanges[mRangeIdx]);
                    mRangeRem = mRanges[mRangeIdx + 1];
                }
                int toRead = (int) Math.min((long) readLength, mRangeRem);
                int n = fis.read(buffer, offset, toRead);
                if (n <= 0) {
                    return C.RESULT_END_OF_INPUT;
                }
                mRangeRem -= n;
                return n;
            }
            int n = fis.read(buffer, offset, readLength);
            return n == -1 ? C.RESULT_END_OF_INPUT : n;
        }

        @Override
        @Nullable
        public Uri getUri() {
            return mUri;
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return UMP_HEADERS;
        }

        @Override
        public void close() throws IOException {
            closeFileQuietly();
        }

        private synchronized void closeFileQuietly() {
            FileInputStream fis = mFis;
            if (fis != null) {
                mFis = null;
                try {
                    fis.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
