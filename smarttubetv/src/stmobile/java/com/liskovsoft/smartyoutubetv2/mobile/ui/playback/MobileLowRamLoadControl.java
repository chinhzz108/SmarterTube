package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.util.Log;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.DefaultLoadControl;
import com.google.android.exoplayer2.Renderer;
import com.google.android.exoplayer2.source.TrackGroupArray;
import com.google.android.exoplayer2.trackselection.TrackSelectionArray;
import com.google.android.exoplayer2.upstream.DefaultAllocator;
import com.google.android.exoplayer2.util.Util;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;

/**
 * Tier-1 Low-RAM {@link DefaultLoadControl} paired with {@link SingleVideoDiskCache}.
 *
 * Instead of holding 50s forward + 50s back buffer in Java Heap (which consumes 150-200 MB RAM
 * on 1440p60 streams), this LoadControl caps in-RAM media buffers to:
 * <ul>
 *   <li>16-24 MB Java Heap target (with an 8s playout safety floor so multi-segment 1080p60/1440p60
 *       SABR/DASH video chunks NEVER starve audio or drop RAM below 8s before loading the next
 *       chunk from internal Flash!).</li>
 *   <li>20-32 MB Java Heap when playing non-disk-cached sources (HLS/progressive).</li>
 *   <li>3.5 MB Java Heap immediately when switching to background MP3 ({@code NO_VIDEO}),
 *       trimming freed 64 KB chunks out of {@link DefaultAllocator} right away.</li>
 * </ul>
 * Multi-minute forward buffering (and backward seeking beyond 2s) is served at 500+ MB/s from
 * internal Flash via {@link SingleVideoDiskCache} / {@link SabrVodDiskCache}.
 */
public final class MobileLowRamLoadControl extends DefaultLoadControl {
    private static final String TAG = "TubeTubeDiskBuf";

    static final int VOD_MIN_BUFFER_AUDIO_MS = 18_000;
    static final int VOD_MIN_BUFFER_VIDEO_MS = 16_000;
    static final int VOD_MAX_BUFFER_MS = 28_000;
    static final int VOD_BUFFER_FOR_PLAYBACK_MS = 500;
    static final int VOD_BUFFER_AFTER_REBUFFER_MS = 1_500;
    // Keep RAM back-buffer lean (6s / 4s) so high-bitrate 1080p60/1440p60 streams leave ample
    // headroom inside the 16-24 MB allocator ceiling for forward buffer (Flash cache already keeps
    // 60s behind the playhead at 500+ MB/s for instant -10s rewinds!).
    static final int VOD_BACK_BUFFER_HIGH_MEM_MS = 6_000;
    static final int VOD_BACK_BUFFER_LOW_MEM_MS = 4_000;

    /**
     * Minimum playable RAM runway (in playout time, scaled by playback speed up to 14s media)
     * that ExoPlayer ALWAYS maintains before honoring the byte ceiling. Prevents the starvation
     * loop where one large video chunk hits the byte cap and blocks audio/video loading until RAM
     * drains down to 1.5s and stalls in STATE_BUFFERING despite minutes buffered on Flash disk!
     */
    static final long VOD_MIN_SAFE_RUNWAY_PLAYOUT_MS = 8_000L;
    static final long VOD_MAX_SAFE_RUNWAY_MEDIA_MS = 14_000L;
    static final long LIVE_MIN_SAFE_RUNWAY_MS = 3_000L;
    /**
     * Critical low-water runway below which loading MUST continue up to an OOM emergency cap so
     * a large video/back buffer can NEVER deadlock the companion audio/video track at 0ms!
     */
    static final long VOD_CRITICAL_RUNWAY_PLAYOUT_MS = 4_000L;
    static final long LIVE_CRITICAL_RUNWAY_MS = 1_500L;

    private static final int LIVE_BUFFER_MS = 5_000;
    private static final int LIVE_BUFFER_FOR_PLAYBACK_MS = 1_000;
    private static final int LIVE_BUFFER_AFTER_REBUFFER_MS = 1_500;

    /** Latest ExoPlayer in-RAM buffered duration ahead of playhead, observed by Flash prefetchers. */
    private static volatile long sLastRamBufferedMs;

    private final boolean mHasAtLeast4GbRam;
    private final boolean mIsLowBufferMode;
    private boolean mHadVideo;
    private int mLastTargetBufferBytes;

    public static MobileLowRamLoadControl create(int bufferType, boolean hasAtLeast4GbRam) {
        boolean isLow = bufferType == PlayerData.BUFFER_LOW;
        DefaultAllocator allocator = new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE);
        return createWithAllocator(allocator, isLow, hasAtLeast4GbRam);
    }

    static MobileLowRamLoadControl createWithAllocator(
            DefaultAllocator allocator, boolean isLowBufferMode, boolean hasAtLeast4GbRam) {
        if (isLowBufferMode) {
            return new MobileLowRamLoadControl(
                    allocator,
                    LIVE_BUFFER_MS,
                    LIVE_BUFFER_MS,
                    LIVE_BUFFER_MS,
                    LIVE_BUFFER_FOR_PLAYBACK_MS,
                    LIVE_BUFFER_AFTER_REBUFFER_MS,
                    0,
                    false,
                    hasAtLeast4GbRam,
                    true);
        }
        return new MobileLowRamLoadControl(
                allocator,
                VOD_MIN_BUFFER_AUDIO_MS,
                VOD_MIN_BUFFER_VIDEO_MS,
                VOD_MAX_BUFFER_MS,
                VOD_BUFFER_FOR_PLAYBACK_MS,
                VOD_BUFFER_AFTER_REBUFFER_MS,
                hasAtLeast4GbRam ? VOD_BACK_BUFFER_HIGH_MEM_MS : VOD_BACK_BUFFER_LOW_MEM_MS,
                true,
                hasAtLeast4GbRam,
                false);
    }

    /** Returns ExoPlayer's latest observed in-RAM forward buffer duration in milliseconds. */
    static long getLastRamBufferedMs() {
        return sLastRamBufferedMs;
    }

    /** True when ExoPlayer has enough in-RAM cushion that Flash prefetching won't compete with playback. */
    static boolean hasHealthyRamBufferForPrefetch() {
        return SingleVideoDiskCachePolicy.hasHealthyRamForPrefetch(sLastRamBufferedMs);
    }

    /** Pure helper computing the speed-adjusted minimum safe RAM runway in microseconds. */
    static long computeMinSafeRunwayUs(float playbackSpeed, boolean isLowBufferMode) {
        if (isLowBufferMode) {
            return C.msToUs(LIVE_MIN_SAFE_RUNWAY_MS);
        }
        float safeSpeed = Math.max(1.0f, Math.min(4.0f, playbackSpeed <= 0f ? 1.0f : playbackSpeed));
        long scaledUs = Util.getMediaDurationForPlayoutDuration(
                C.msToUs(VOD_MIN_SAFE_RUNWAY_PLAYOUT_MS), safeSpeed);
        return Math.min(scaledUs, C.msToUs(VOD_MAX_SAFE_RUNWAY_MEDIA_MS));
    }

    /** Pure helper computing the critical anti-deadlock runway in microseconds. */
    static long computeCriticalRunwayUs(float playbackSpeed, boolean isLowBufferMode) {
        if (isLowBufferMode) {
            return C.msToUs(LIVE_CRITICAL_RUNWAY_MS);
        }
        float safeSpeed = Math.max(1.0f, Math.min(4.0f, playbackSpeed <= 0f ? 1.0f : playbackSpeed));
        long scaledUs = Util.getMediaDurationForPlayoutDuration(
                C.msToUs(VOD_CRITICAL_RUNWAY_PLAYOUT_MS), safeSpeed);
        return Math.min(scaledUs, C.msToUs(VOD_MIN_SAFE_RUNWAY_PLAYOUT_MS));
    }

    private MobileLowRamLoadControl(
            DefaultAllocator allocator,
            int minBufferAudioMs,
            int minBufferVideoMs,
            int maxBufferMs,
            int bufferForPlaybackMs,
            int bufferForPlaybackAfterRebufferMs,
            int backBufferDurationMs,
            boolean retainBackBufferFromKeyframe,
            boolean hasAtLeast4GbRam,
            boolean isLowBufferMode) {
        super(
                allocator,
                minBufferAudioMs,
                minBufferVideoMs,
                maxBufferMs,
                bufferForPlaybackMs,
                bufferForPlaybackAfterRebufferMs,
                C.LENGTH_UNSET,
                /* prioritizeTimeOverSizeThresholds= */ false,
                backBufferDurationMs,
                retainBackBufferFromKeyframe);
        mHasAtLeast4GbRam = hasAtLeast4GbRam;
        mIsLowBufferMode = isLowBufferMode;
    }

    @Override
    public void onPrepared() {
        sLastRamBufferedMs = 0L;
        super.onPrepared();
    }

    @Override
    public void onStopped() {
        sLastRamBufferedMs = 0L;
        super.onStopped();
    }

    @Override
    public void onReleased() {
        sLastRamBufferedMs = 0L;
        super.onReleased();
    }

    @Override
    public void onTracksSelected(Renderer[] renderers, TrackGroupArray trackGroups,
                                 TrackSelectionArray trackSelections) {
        boolean hasVideoNow = hasVideoTrack(renderers, trackSelections);
        super.onTracksSelected(renderers, trackGroups, trackSelections);
        if (mHadVideo && !hasVideoNow) {
            // Switched from foreground video to background MP3 (NO_VIDEO): trim idle 64 KB blocks immediately.
            getAllocator().trim();
        }
        mHadVideo = hasVideoNow;
    }

    @Override
    public boolean shouldContinueLoading(long bufferedDurationUs, float playbackSpeed) {
        sLastRamBufferedMs = bufferedDurationUs > 0L ? C.usToMs(bufferedDurationUs) : 0L;
        long totalAllocated = getAllocator().getTotalBytesAllocated();
        long criticalRunwayUs = computeCriticalRunwayUs(playbackSpeed, mIsLowBufferMode);
        if (bufferedDurationUs < criticalRunwayUs) {
            // Below critical runway (<4s VOD / <1.5s live): NEVER deadlock audio/video waiting for
            // back-buffer eviction; allow up to the OOM emergency ceiling.
            if (totalAllocated < computeEmergencyCapBytes()) {
                return true;
            }
        }
        long minSafeRunwayUs = computeMinSafeRunwayUs(playbackSpeed, mIsLowBufferMode);
        if (bufferedDurationUs < minSafeRunwayUs) {
            // Always keep at least 8s playout runway (scaled up to 14s at 2x speed) in RAM up to a
            // 2x safety ceiling so large 1080p60/1440p60 SABR/DASH video chunks NEVER block audio
            // or drain RAM down to 0 and stall while minutes are already buffered on Flash disk!
            if (totalAllocated < computeSafetyCapBytes()) {
                return true;
            }
        }
        return super.shouldContinueLoading(bufferedDurationUs, playbackSpeed);
    }

    @Override
    public boolean shouldStartPlayback(
            long bufferedDurationUs, float playbackSpeed, boolean rebuffering) {
        long playoutBufferedUs =
                Util.getPlayoutDurationForMediaDuration(bufferedDurationUs, playbackSpeed);
        long minBufferDurationUs = C.msToUs(
                mIsLowBufferMode
                        ? (rebuffering ? LIVE_BUFFER_AFTER_REBUFFER_MS : LIVE_BUFFER_FOR_PLAYBACK_MS)
                        : (rebuffering ? VOD_BUFFER_AFTER_REBUFFER_MS : VOD_BUFFER_FOR_PLAYBACK_MS));
        if (minBufferDurationUs <= 0L || playoutBufferedUs >= minBufferDurationUs) {
            return true;
        }
        // Stock DefaultLoadControl returns true whenever allocated >= targetBufferSize even at
        // 0ms forward buffer, causing rapid STATE_BUFFERING <-> STATE_READY frame-by-frame stutter
        // whenever back-buffer + other track fill the 16-24 MB target. Only allow byte-ceiling
        // escape if we have real playable forward frames AND hit the hard emergency cap.
        return playoutBufferedUs > 0L && getAllocator().getTotalBytesAllocated() >= computeEmergencyCapBytes();
    }

    private long computeSafetyCapBytes() {
        return mLastTargetBufferBytes > 0
                ? (long) mLastTargetBufferBytes * 2L
                : (mHasAtLeast4GbRam ? 48L * 1024L * 1024L : 32L * 1024L * 1024L);
    }

    private long computeEmergencyCapBytes() {
        if (mLastTargetBufferBytes > 0) {
            return Math.max((long) mLastTargetBufferBytes * 3L,
                    mHadVideo ? (mHasAtLeast4GbRam ? 72L * 1024L * 1024L : 48L * 1024L * 1024L)
                            : 12L * 1024L * 1024L);
        }
        return mHasAtLeast4GbRam ? 72L * 1024L * 1024L : 48L * 1024L * 1024L;
    }

    @Override
    protected int calculateTargetBufferSize(Renderer[] renderers, TrackSelectionArray trackSelectionArray) {
        boolean hasVideo = hasVideoTrack(renderers, trackSelectionArray);
        boolean diskActive = SingleVideoDiskCache.isDiskCacheActiveForCurrentSource();
        int target = SingleVideoDiskCachePolicy.computeRamTargetBytes(
                hasVideo, mHasAtLeast4GbRam, diskActive, mIsLowBufferMode);
        mLastTargetBufferBytes = target;
        Log.i(TAG, "RAM targetBuffer=" + (target / (1024 * 1024)) + "MB (hasVideo=" + hasVideo
                + ", diskBacked=" + diskActive + ", ram4g=" + mHasAtLeast4GbRam + ", low=" + mIsLowBufferMode + ")");
        return target;
    }

    private static boolean hasVideoTrack(Renderer[] renderers, TrackSelectionArray trackSelections) {
        if (renderers == null || trackSelections == null) {
            return false;
        }
        for (int i = 0; i < renderers.length; i++) {
            if (renderers[i] != null
                    && renderers[i].getTrackType() == C.TRACK_TYPE_VIDEO
                    && trackSelections.get(i) != null) {
                return true;
            }
        }
        return false;
    }
}
