package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.util.Log;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.DefaultLoadControl;
import com.google.android.exoplayer2.Renderer;
import com.google.android.exoplayer2.source.TrackGroupArray;
import com.google.android.exoplayer2.trackselection.TrackSelectionArray;
import com.google.android.exoplayer2.upstream.DefaultAllocator;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;

/**
 * Tier-1 Ultra-Low-RAM {@link DefaultLoadControl} paired with {@link SingleVideoDiskCache}.
 *
 * Instead of holding 50s forward + 50s back buffer in Java Heap (which consumes 150-200 MB RAM
 * on 1440p60 streams), this LoadControl strictly caps in-RAM media buffers to:
 * <ul>
 *   <li>12-16 MB Java Heap (12-20s forward, 4s back) when backed by our Flash disk cache.</li>
 *   <li>16-24 MB Java Heap when playing non-disk-cached sources (SABR/HLS).</li>
 *   <li>3.5 MB Java Heap immediately when switching to background MP3 ({@code NO_VIDEO}),
 *       trimming freed 64 KB chunks out of {@link DefaultAllocator} right away.</li>
 * </ul>
 * Multi-minute forward buffering (and backward seeking beyond 4s) is served at 500+ MB/s from
 * internal Flash via {@link SingleVideoDiskCache}.
 */
public final class MobileLowRamLoadControl extends DefaultLoadControl {
    private static final String TAG = "TubeTubeDiskBuf";

    private static final int VOD_MIN_BUFFER_AUDIO_MS = 15_000;
    private static final int VOD_MIN_BUFFER_VIDEO_MS = 12_000;
    private static final int VOD_MAX_BUFFER_MS = 20_000;
    private static final int VOD_BUFFER_FOR_PLAYBACK_MS = 1_500;
    private static final int VOD_BUFFER_AFTER_REBUFFER_MS = 3_000;
    private static final int VOD_BACK_BUFFER_MS = 4_000;

    private static final int LIVE_BUFFER_MS = 5_000;
    private static final int LIVE_BUFFER_FOR_PLAYBACK_MS = 1_500;
    private static final int LIVE_BUFFER_AFTER_REBUFFER_MS = 2_500;

    private final boolean mHasAtLeast4GbRam;
    private final boolean mIsLowBufferMode;
    private boolean mHadVideo;
    private int mLastTargetBufferBytes;

    public static MobileLowRamLoadControl create(int bufferType, boolean hasAtLeast4GbRam) {
        boolean isLow = bufferType == PlayerData.BUFFER_LOW;
        DefaultAllocator allocator = new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE);
        if (isLow) {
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
                VOD_BACK_BUFFER_MS,
                true,
                hasAtLeast4GbRam,
                false);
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
        if (bufferedDurationUs < C.msToUs(VOD_BUFFER_FOR_PLAYBACK_MS)) {
            // Prevent multi-track byte-cap deadlock: when one track fills the tight 8/12/16 MB
            // RAM cap while the peer track has < 1.5s buffered, allow loading up to a 2x safety
            // ceiling so ExoPlayer never stalls permanently in STATE_BUFFERING.
            long safetyCap = mLastTargetBufferBytes > 0
                    ? (long) mLastTargetBufferBytes * 2L
                    : 32L * 1024L * 1024L;
            if (getAllocator().getTotalBytesAllocated() < safetyCap) {
                return true;
            }
        }
        return super.shouldContinueLoading(bufferedDurationUs, playbackSpeed);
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
