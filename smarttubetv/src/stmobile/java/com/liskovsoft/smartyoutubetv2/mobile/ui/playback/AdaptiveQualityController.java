package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.TrafficStats;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobilePlayerStylePrefs;

import java.util.List;

/**
 * Runtime network-adaptive video quality controller for {@link MobilePlaybackFragment}.
 *
 * Samples real UID receive throughput ({@link TrafficStats#getUidRxBytes(int)}), network
 * transport capabilities ({@link ConnectivityManager} / {@link NetworkCapabilities}), buffer
 * ahead time, and stall state every 1 second while foreground video plays in Auto mode, then
 * switches DASH/SABR quality tracks in-place without interrupting audio or mutating {@link PlayerData}.
 */
final class AdaptiveQualityController {
    private static final String TAG = "TubeTubeABR";
    private static final long TICK_MS = 1_000L;
    private static final long SESSION_EWMA_TTL_MS = 10 * 60 * 1_000L;

    /** Shared session throughput memory so consecutive videos start at the right quality immediately. */
    private static volatile int sSessionEwmaKbps;
    private static volatile long sSessionEwmaUpdatedMs;

    interface Host {
        Context getContext();
        boolean isEngineInitialized();
        boolean containsMedia();
        boolean isBackgroundAudioOnly();
        boolean getPlayWhenReady();
        boolean isPlaying();
        boolean isLoading();
        long getPositionMs();
        long getDurationMs();
        long getBufferedPositionMs();
        long getRamBufferedPositionMs();
        float getSpeed();
        Video getVideo();
        List<FormatItem> getVideoFormats();
        FormatItem getVideoFormat();
        void applyAdaptiveVideoFormat(FormatItem target);
        void onAdaptiveQualityChanged(String tierLabel);
    }

    private final Host mHost;
    private final AdaptiveQualityPolicy mPolicy = new AdaptiveQualityPolicy();
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private boolean mRunning;
    private String mActiveVideoId;
    private boolean mInitialAppliedForVideo;
    private long mLastSampleMs;
    private long mLastRxBytes = -1L;
    private boolean mHasLastNet;
    private boolean mLastIsWifi;
    // Cached per-video deduplicated tiers so the 1 Hz tick allocates 0 HashMaps/Strings during playback.
    private List<AdaptiveQualityPolicy.Tier> mCachedTiers;
    private String mCachedTiersVideoId;
    private int mCachedRawFormatsSize = -1;

    private final Runnable mTick = new Runnable() {
        @Override
        public void run() {
            if (!mRunning) {
                return;
            }
            step();
            if (mRunning) {
                mHandler.postDelayed(this, TICK_MS);
            }
        }
    };

    AdaptiveQualityController(Host host) {
        mHost = host;
        seedFromSessionMemory();
    }

    /** Starts periodic 1 Hz monitoring (call on foreground resume or when leaving audio-only mode). */
    void start() {
        if (mRunning) {
            return;
        }
        mRunning = true;
        mLastSampleMs = SystemClock.elapsedRealtime();
        mLastRxBytes = readUidRxBytes();
        seedFromSessionMemory();
        mHandler.removeCallbacks(mTick);
        // Wait 2.5s before first ABR check so initial video/audio startup never gets disrupted.
        mHandler.postDelayed(mTick, 2_500L);
    }

    /** Pauses monitoring (call on pause, background audio-only mode, or destroy). */
    void stop() {
        mRunning = false;
        mHandler.removeCallbacks(mTick);
        mCachedTiers = null;
        mCachedTiersVideoId = null;
        mCachedRawFormatsSize = -1;
    }

    /** Resets per-video hysteresis state whenever a new video starts playing. */
    void onVideoChanged(String videoId) {
        if (videoId == null || !videoId.equals(mActiveVideoId)) {
            mActiveVideoId = videoId;
            mInitialAppliedForVideo = false;
            mCachedTiers = null;
            mCachedTiersVideoId = null;
            mCachedRawFormatsSize = -1;
            mPolicy.resetForNewVideo();
            seedFromSessionMemory();
            mLastSampleMs = SystemClock.elapsedRealtime();
            mLastRxBytes = readUidRxBytes();
        }
    }

    /** Called when the user switches between Auto and a manual resolution in the Quality sheet. */
    void onQualityModeChanged(boolean autoMode) {
        mPolicy.resetForNewVideo();
        mInitialAppliedForVideo = !autoMode;
        if (autoMode && mRunning) {
            mHandler.removeCallbacks(mTick);
            mHandler.postDelayed(mTick, 250L);
        }
    }

    /**
     * Picks a network-appropriate safe Auto ceiling preset before ExoPlayer fetches initial chunks
     * on slow/metered connections. Returns null when not in Auto mode or fast Wi-Fi can keep the
     * full 1080p60 ceiling.
     */
    FormatItem resolveInitialAutoPreset(Context ctx) {
        if (ctx == null || !isAutoModeActive(ctx)) {
            return null;
        }
        NetSnapshot net = readNetwork(ctx);
        seedFromSessionMemory();
        int maxH = AdaptiveQualityPolicy.recommendedInitialMaxHeight(
                net.isWifi, net.isMetered, net.linkDownKbps, mPolicy.getEwmaKbps());
        if (maxH <= 360) {
            return FormatItem.VIDEO_SD_AVC_30;
        }
        if (maxH <= 720) {
            return FormatItem.VIDEO_HD_AVC_30;
        }
        return null;
    }

    private void step() {
        Context ctx = mHost.getContext();
        if (ctx == null || mHost.isBackgroundAudioOnly()
                || !mHost.isEngineInitialized() || !mHost.containsMedia()) {
            return;
        }
        if (!isAutoModeActive(ctx)) {
            return;
        }

        Video video = mHost.getVideo();
        String videoId = video != null ? video.videoId : null;
        if (videoId != null && !videoId.equals(mActiveVideoId)) {
            onVideoChanged(videoId);
        }

        long nowMs = SystemClock.elapsedRealtime();
        long positionMs = Math.max(0L, mHost.getPositionMs());
        long durationMs = mHost.getDurationMs();
        long bufferedMs = mHost.getBufferedPositionMs();
        long ramBufferedMs = mHost.getRamBufferedPositionMs();
        long bufferAheadMs = Math.max(0L, bufferedMs - positionMs);
        long ramBufferAheadMs = Math.max(0L, ramBufferedMs - positionMs);
        boolean playWhenReady = mHost.getPlayWhenReady();
        boolean isPlaying = mHost.isPlaying();
        boolean isLoading = mHost.isLoading();
        // Never treat pre-first-frame connection/handshake setup as a mid-video rebuffer stall,
        // and evaluate actual starvation against ExoPlayer's live RAM buffer.
        boolean isStalling = mInitialAppliedForVideo && playWhenReady && !isPlaying && ramBufferAheadMs < 4_500L;

        // 1. Sample network transport state (detect Wi-Fi <-> Cellular transitions immediately).
        NetSnapshot net = readNetwork(ctx);
        if (mHasLastNet && mLastIsWifi != net.isWifi) {
            mPolicy.onNetworkChanged(net.isWifi, net.isMetered, net.linkDownKbps);
            Log.d(TAG, "Network changed: wifi=" + net.isWifi + " metered=" + net.isMetered
                    + " linkKbps=" + net.linkDownKbps + " ewmaKbps=" + mPolicy.getEwmaKbps());
        }
        mHasLastNet = true;
        mLastIsWifi = net.isWifi;

        // 2. Build/reuse cached video tiers (avoid rebuilding HashMaps/Lists every 1s).
        List<FormatItem> rawFormats = mHost.getVideoFormats();
        FormatItem active = mHost.getVideoFormat();
        if (rawFormats == null || rawFormats.size() <= 1 || active == null || active.isDefault()) {
            return;
        }
        List<AdaptiveQualityPolicy.Tier> tiers = mCachedTiers;
        boolean cacheHit = tiers != null
                && mCachedRawFormatsSize == rawFormats.size()
                && ((videoId == null && mCachedTiersVideoId == null)
                        || (videoId != null && videoId.equals(mCachedTiersVideoId)));
        if (!cacheHit) {
            tiers = AdaptiveQualityPolicy.buildTiers(rawFormats, active);
            mCachedTiers = tiers;
            mCachedTiersVideoId = videoId;
            mCachedRawFormatsSize = rawFormats.size();
        }
        if (tiers.size() <= 1) {
            return;
        }
        int currentIdx = AdaptiveQualityPolicy.findTierIndex(tiers, active);
        if (currentIdx < 0) {
            return;
        }

        // 3. First-time initial tier check BEFORE sampling UID bytes (avoids mistaking a small
        //    RTT-bound DASH manifest / /player JSON response for slow video chunk bandwidth).
        if (!mInitialAppliedForVideo) {
            mInitialAppliedForVideo = true;
            mLastRxBytes = readUidRxBytes();
            mLastSampleMs = nowMs;
            AdaptiveQualityPolicy.Tier currentTier = tiers.get(currentIdx);
            AdaptiveQualityPolicy.Decision initDecision = mPolicy.decideInitialTier(
                    nowMs, tiers, currentIdx, net.isWifi, net.isMetered, net.linkDownKbps);
            if (AdaptiveQualityPolicy.shouldApplyInitialSwitch(
                    currentTier, initDecision, isPlaying, ramBufferAheadMs)) {
                applyDecision(initDecision, currentTier, ramBufferAheadMs, net);
                return;
            }
            Log.i(TAG, "INIT keep " + currentTier.label
                    + " (ramBuf=" + ramBufferAheadMs + "ms, totalBuf=" + bufferAheadMs
                    + "ms, ewma=" + mPolicy.getEwmaKbps()
                    + "kbps, wifi=" + net.isWifi + ", link=" + net.linkDownKbps + "kbps)");
            return;
        }

        // 4. Sample real media-chunk receive throughput ONLY while actively loading/playing.
        long rxNow = readUidRxBytes();
        if (playWhenReady && (isLoading || isStalling)
                && mLastRxBytes >= 0L && rxNow >= mLastRxBytes && mLastSampleMs > 0L) {
            int updatedKbps = mPolicy.recordBytesSample(
                    rxNow - mLastRxBytes, nowMs - mLastSampleMs, isStalling, bufferAheadMs);
            if (updatedKbps > 0) {
                sSessionEwmaKbps = updatedKbps;
                sSessionEwmaUpdatedMs = nowMs;
            }
        }
        mLastRxBytes = rxNow;
        mLastSampleMs = nowMs;

        // 5. Continuous anti-rebuffer & step-up evaluation.
        //    Pass real RAM headroom when stalling so ABR can still rescue a genuine stall,
        //    while passing combined RAM+Flash headroom during smooth playback so preloaded Flash
        //    minutes aren't wasted by unnecessary quality switches.
        long effectiveAheadMs = isStalling ? ramBufferAheadMs : bufferAheadMs;
        boolean isLive = video != null && video.isLive;
        AdaptiveQualityPolicy.Decision decision = mPolicy.evaluate(
                nowMs, tiers, currentIdx,
                positionMs, durationMs, effectiveAheadMs,
                playWhenReady, isPlaying, isLoading,
                mHost.getSpeed(), net.isWifi, net.isMetered, net.linkDownKbps, isLive);
        if (decision.action != AdaptiveQualityPolicy.Action.KEEP && decision.target != null) {
            applyDecision(decision, tiers.get(currentIdx), effectiveAheadMs, net);
        }
    }

    private void applyDecision(AdaptiveQualityPolicy.Decision decision,
                               AdaptiveQualityPolicy.Tier fromTier,
                               long bufferAheadMs, NetSnapshot net) {
        FormatItem targetFmt = decision.target.format;
        if (!VideoQualitySelector.isSafeToPersist(targetFmt)) {
            return;
        }
        Log.i(TAG, decision.action + " " + fromTier.label + " -> " + decision.target.label
                + " (" + decision.reason + ", buf=" + bufferAheadMs + "ms, ewma="
                + mPolicy.getEwmaKbps() + "kbps, wifi=" + net.isWifi + ")");
        mHost.applyAdaptiveVideoFormat(targetFmt);
        mHost.onAdaptiveQualityChanged(decision.target.label);
    }

    static boolean isAutoModeActive(Context ctx) {
        if (ctx == null) {
            return false;
        }
        PlayerData pd = PlayerData.instance(ctx);
        FormatItem temp = pd.getTempVideoFormat();
        if (temp != null && VideoQualitySelector.isSafeToPersist(temp)) {
            return false; // explicit per-video manual resolution override
        }
        FormatItem saved = pd.getFormat(FormatItem.TYPE_VIDEO);
        if (VideoQualitySelector.isVideoDisabledOrCorrupted(saved)) {
            return true;
        }
        return MobilePlayerStylePrefs.isAutoVideoQuality(ctx);
    }

    private void seedFromSessionMemory() {
        long now = SystemClock.elapsedRealtime();
        int cached = sSessionEwmaKbps;
        if (cached > 0 && (now - sSessionEwmaUpdatedMs) <= SESSION_EWMA_TTL_MS && mPolicy.getEwmaKbps() <= 0) {
            mPolicy.seedThroughputKbps(cached);
        }
    }

    private static long readUidRxBytes() {
        try {
            long bytes = TrafficStats.getUidRxBytes(Process.myUid());
            return bytes == TrafficStats.UNSUPPORTED ? -1L : bytes;
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static final class NetSnapshot {
        final boolean isWifi;
        final boolean isMetered;
        final int linkDownKbps;

        NetSnapshot(boolean isWifi, boolean isMetered, int linkDownKbps) {
            this.isWifi = isWifi;
            this.isMetered = isMetered;
            this.linkDownKbps = linkDownKbps;
        }
    }

    @SuppressWarnings("deprecation")
    private static NetSnapshot readNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return new NetSnapshot(true, false, 0);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
                if (caps != null) {
                    boolean wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                    boolean metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                    int downKbps = caps.getLinkDownstreamBandwidthKbps();
                    return new NetSnapshot(wifi, metered, Math.max(0, downKbps));
                }
            } else {
                NetworkInfo info = cm.getActiveNetworkInfo();
                if (info != null && info.isConnected()) {
                    boolean wifi = info.getType() == ConnectivityManager.TYPE_WIFI
                            || info.getType() == ConnectivityManager.TYPE_ETHERNET;
                    boolean metered = cm.isActiveNetworkMetered();
                    return new NetSnapshot(wifi, metered, 0);
                }
            }
        } catch (Throwable ignored) {
            // Fall back safely on ROMs restricting ConnectivityManager access.
        }
        return new NetSnapshot(true, false, 0);
    }
}
