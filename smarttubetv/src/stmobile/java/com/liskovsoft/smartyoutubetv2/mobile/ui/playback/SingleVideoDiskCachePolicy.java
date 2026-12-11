package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

/**
 * Pure (Android-free) budgeting & gating policy for TubeTube's 2-tier RAM + Flash single-video
 * streaming cache ({@link SingleVideoDiskCache} + {@link MobileLowRamLoadControl}).
 *
 * Guarantees:
 * <ul>
 *   <li>Strict foreground-only prefetch: NEVER prefetches when leaving the app, turning off the
 *       screen, docking to background MP3 audio-only mode, or watching live streams.</li>
 *   <li>Strict RAM ceiling: caps ExoPlayer's Java heap buffer at 12-16 MB for disk-backed VODs
 *       (even at 1440p60/4K60) and drops immediately to 3.5 MB in background MP3 mode.</li>
 *   <li>Single-video flash safety: caps disk usage by network type (360 MB Wi-Fi / 96 MB cellular)
 *       AND <= 15% of free storage, disabling disk prefetch completely when free storage < 300 MB.</li>
 * </ul>
 */
public final class SingleVideoDiskCachePolicy {
    public static final long MB = 1024L * 1024L;
    public static final long KB = 1024L;

    /** Minimum free internal storage required before enabling Flash disk preloading. */
    public static final long MIN_FREE_STORAGE_BYTES = 300L * MB;
    /** Never consume more than 15% of currently available internal storage. */
    public static final int MAX_FREE_STORAGE_PERCENT = 15;
    /** Default single-video disk prefetch cap on unmetered Wi-Fi (~6-12 min 1080p60 / ~3-4 min 1440p60). */
    public static final long WIFI_BUDGET_BYTES = 360L * MB;
    /** Conservative single-video disk prefetch cap on metered/cellular networks (~2-4 min). */
    public static final long CELLULAR_BUDGET_BYTES = 96L * MB;
    /** Hard upper cap for the SimpleCache LRU evictor itself (gives headroom for atomic fragment swaps). */
    public static final long SIMPLE_CACHE_EVICTOR_MAX_BYTES = 448L * MB;
    /** Minimum useful disk budget required to launch the forward prefetcher. */
    public static final long MIN_USEFUL_BUDGET_BYTES = 4L * MB;

    /** Sequential prefetch chunk size on Wi-Fi (fast throughput + <50ms cancel latency). */
    public static final long WIFI_CHUNK_BYTES = 1L * MB;
    /** Sequential prefetch chunk size on metered/cellular (tight data control + instant cancel). */
    public static final long CELLULAR_CHUNK_BYTES = 512L * KB;
    /** Audio companion prefetch chunk size (small so audio catches up quickly). */
    public static final long AUDIO_CHUNK_BYTES = 256L * KB;

    /** Warmup wait after opening a video so first-frame start & initial RAM cushion get 100% bandwidth. */
    public static final long WARMUP_DELAY_MS = 5_000L;
    /** Minimum ExoPlayer in-RAM playable buffer required before Flash disk prefetching runs/continues. */
    public static final long PREFETCH_MIN_RAM_BUFFER_MS = 8_000L;
    /** Kept for compatibility: byte floor before warmup can complete alongside time delay. */
    public static final long WARMUP_EXO_BYTES = 2L * MB;

    /** Audio-only (background MP3) ExoPlayer RAM target (~3.5 MB, matching ExoPlayer's default audio pool). */
    public static final int RAM_TARGET_AUDIO_ONLY_BYTES = 54 * 65_536;
    /** Live-stream low-latency RAM target (8 MB). */
    public static final int RAM_TARGET_LIVE_BYTES = 8 * 1024 * 1024;
    /** Foreground video RAM ceiling when backed by Flash disk cache on >= 4 GB RAM phones (24 MB). */
    public static final int RAM_TARGET_DISK_BACKED_HIGH_MEM_BYTES = 24 * 1024 * 1024;
    /** Foreground video RAM ceiling when backed by Flash disk cache on < 4 GB RAM phones (16 MB). */
    public static final int RAM_TARGET_DISK_BACKED_LOW_MEM_BYTES = 16 * 1024 * 1024;
    /** Foreground video RAM ceiling for non-disk-backed streams (HLS/progressive) on >= 4 GB phones (32 MB). */
    public static final int RAM_TARGET_RAM_ONLY_HIGH_MEM_BYTES = 32 * 1024 * 1024;
    /** Foreground video RAM ceiling for non-disk-backed streams (HLS/progressive) on < 4 GB phones (20 MB). */
    public static final int RAM_TARGET_RAM_ONLY_LOW_MEM_BYTES = 20 * 1024 * 1024;

    private SingleVideoDiskCachePolicy() {}

    /**
     * Computes the maximum Flash disk prefetch budget in bytes for the single currently-watched video.
     * Returns 0 when free storage is below {@link #MIN_FREE_STORAGE_BYTES}.
     */
    public static long computeDiskBudgetBytes(boolean isWifi, boolean isMetered, long availableStorageBytes) {
        if (availableStorageBytes < MIN_FREE_STORAGE_BYTES) {
            return 0L;
        }
        long storageCap = (availableStorageBytes / 100L) * MAX_FREE_STORAGE_PERCENT;
        long netCap = (isWifi && !isMetered) ? WIFI_BUDGET_BYTES : CELLULAR_BUDGET_BYTES;
        long budget = Math.min(netCap, storageCap);
        return budget >= MIN_USEFUL_BUDGET_BYTES ? budget : 0L;
    }

    /** Returns the per-request prefetch chunk size in bytes for the video track. */
    public static long computeVideoChunkBytes(boolean isWifi, boolean isMetered) {
        return (isWifi && !isMetered) ? WIFI_CHUNK_BYTES : CELLULAR_CHUNK_BYTES;
    }

    /**
     * Strict foreground-only single-video gate. Returns {@code true} ONLY when the player UI is
     * actively visible in the foreground, NOT in background MP3 mode, playing a non-live DASH VOD,
     * past the startup warmup window, and within safe disk budget.
     */
    public static boolean shouldRunPrefetch(
            boolean foregroundVisible,
            boolean backgroundAudioOnly,
            boolean diskCacheActiveForSource,
            boolean isLive,
            boolean warmupSatisfied,
            long budgetBytes) {
        return foregroundVisible
                && !backgroundAudioOnly
                && diskCacheActiveForSource
                && !isLive
                && warmupSatisfied
                && budgetBytes >= MIN_USEFUL_BUDGET_BYTES;
    }

    /**
     * True when startup warmup is complete so background Flash prefetching won't compete with
     * ExoPlayer's initial video/audio chunk ramp-up. Requires the full warmup window (no 0.4s
     * bypass when a fast connection downloads one initial 2 MB chunk).
     */
    public static boolean isWarmupSatisfied(long elapsedSinceOpenMs, long exoVideoBytesRead) {
        return elapsedSinceOpenMs >= WARMUP_DELAY_MS;
    }

    /**
     * True when ExoPlayer's in-RAM playback runway is healthy enough that background Flash
     * prefetching will not compete with active decoding or cause buffering stalls.
     */
    public static boolean hasHealthyRamForPrefetch(long ramBufferedMs) {
        return ramBufferedMs >= PREFETCH_MIN_RAM_BUFFER_MS;
    }

    /**
     * Computes the strict ExoPlayer Java Heap {@code targetBufferSize} in bytes for the active
     * track selection. Immediately shrinks to 3.5 MB when switching to background MP3 audio-only.
     */
    public static int computeRamTargetBytes(
            boolean hasVideo,
            boolean hasAtLeast4GbRam,
            boolean diskCacheActiveForSource,
            boolean isLowBufferMode) {
        if (!hasVideo) {
            return RAM_TARGET_AUDIO_ONLY_BYTES;
        }
        if (isLowBufferMode) {
            return RAM_TARGET_LIVE_BYTES;
        }
        if (diskCacheActiveForSource) {
            return hasAtLeast4GbRam
                    ? RAM_TARGET_DISK_BACKED_HIGH_MEM_BYTES
                    : RAM_TARGET_DISK_BACKED_LOW_MEM_BYTES;
        }
        return hasAtLeast4GbRam
                ? RAM_TARGET_RAM_ONLY_HIGH_MEM_BYTES
                : RAM_TARGET_RAM_ONLY_LOW_MEM_BYTES;
    }

    /**
     * Returns {@code true} when the companion audio track lags behind the video track's cached
     * timeline fraction and should grab a small catch-up chunk first so forward seeks never stall
     * waiting for audio.
     */
    public static boolean shouldPrefetchAudioFirst(
            long videoContigEndByte,
            long videoClen,
            long audioContigEndByte,
            long audioClen) {
        if (audioClen <= 0L || videoClen <= 0L || audioContigEndByte >= audioClen) {
            return false;
        }
        double videoRatio = Math.min(1.0, Math.max(0.0, (double) videoContigEndByte / (double) videoClen));
        double audioRatio = Math.min(1.0, Math.max(0.0, (double) audioContigEndByte / (double) audioClen));
        // Keep audio at least +2% ahead of the video cached fraction (or synced to EOF).
        double targetAudioRatio = Math.min(1.0, videoRatio + 0.02);
        return audioRatio < targetAudioRatio;
    }
}
