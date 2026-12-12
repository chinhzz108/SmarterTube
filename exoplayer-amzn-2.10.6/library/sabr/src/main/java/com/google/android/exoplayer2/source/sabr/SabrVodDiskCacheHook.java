package com.google.android.exoplayer2.source.sabr;

import androidx.annotation.Nullable;

import com.google.android.exoplayer2.source.sabr.manifest.SabrManifest;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.MediaHeader;
import com.google.android.exoplayer2.upstream.DataSource;

import java.util.Map;

/**
 * Optional static hook allowing flavor-specific clients (such as TubeTube mobile) to plug in
 * a single-video Flash disk prefetcher & cache for non-live SABR VOD streams without modifying
 * upstream TV playback behavior (defaults to {@code null}).
 */
public interface SabrVodDiskCacheHook {
    /**
     * Attempts to serve the requested SABR VOD media chunk directly from internal Flash disk cache.
     *
     * @return a Flash-backed {@link DataSource} on cache hit, or {@code null} on cache miss.
     */
    @Nullable
    DataSource openCachedDataSource(
            String videoId,
            int trackType,
            int itag,
            @Nullable String xtags,
            long targetTimeMs,
            int wantedSeq,
            boolean isSeek,
            int sessionId,
            DataSource upstream);

    /**
     * Notifies the disk cache whenever a non-live SABR VOD media chunk completes (either from
     * network or Flash cache), supplying the latest manifest state so foreground forward
     * prefetching can stream upcoming segments directly to Flash.
     */
    void onVodChunkCompleted(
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
            int sessionId);

    /**
     * Notifies the disk cache when a Flash-cached chunk threw an error or yielded zero segment
     * progress so the offending file is immediately evicted and ExoPlayer retries cleanly over the
     * network instead of looping on a broken cached file.
     */
    default void onCachedChunkFailed(
            String videoId,
            int trackType,
            int itag,
            @Nullable String xtags,
            long targetTimeMs,
            int wantedSeq,
            String reason) {
    }

    final class Holder {
        @Nullable
        public static volatile SabrVodDiskCacheHook sInstance;

        private Holder() {}
    }
}
