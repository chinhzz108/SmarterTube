package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.track.MediaTrack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure (Android-free) network-adaptive bitrate (ABR) decision engine for TubeTube Auto quality.
 *
 * Upstream SmartTube disables ExoPlayer's built-in adaptive selection and pins a single format
 * override, which causes annoying mid-video rebuffering whenever Wi-Fi or 4G fluctuates. This
 * policy continuously observes real throughput (asymmetric EWMA), forward buffer headroom, buffer
 * drain velocity, playback speed, and stall duration to:
 * <ul>
 *   <li>Start on an appropriate tier for the current network without waiting for a stall.</li>
 *   <li>Step down PROACTIVELY before the buffer runs dry (and rescue immediately on stall).</li>
 *   <li>Step back up conservatively with hysteresis + cooldowns (zero ping-pong oscillation).</li>
 * </ul>
 */
public final class AdaptiveQualityPolicy {
    /** Auto quality caps at crisp 1080p60 on phones (users can still pick 1440p/4K manually). */
    public static final int AUTO_MAX_HEIGHT = 1080;

    static final long STALL_RESCUE_MS = 1_800L;
    static final long STALL_DOUBLE_DROP_MS = 3_500L;
    static final long MIN_STEP_DOWN_INTERVAL_MS = 4_000L;
    static final long PROACTIVE_STEP_DOWN_INTERVAL_MS = 5_000L;
    static final long STEP_UP_COOLDOWN_MS = 20_000L;
    static final long STEP_UP_BACKOFF_COOLDOWN_MS = 35_000L;
    static final long POST_STALL_UP_QUIET_MS = 25_000L;
    static final long STEP_UP_MIN_BUFFER_MS = 22_000L;
    static final long LIVE_STEP_UP_MIN_BUFFER_MS = 8_000L;
    static final long SEEK_GRACE_MS = 3_500L;
    static final long NEAR_END_GUARD_MS = 12_000L;

    public enum Action {
        KEEP,
        STEP_DOWN,
        STEP_UP
    }

    public static final class Tier {
        public final FormatItem format;
        public final int bucketHeight;
        public final boolean highFps;
        public final boolean hdr;
        public final int bitrateKbps;
        public final String label;

        public Tier(FormatItem format, int bucketHeight, boolean highFps, boolean hdr,
                    int bitrateKbps, String label) {
            this.format = format;
            this.bucketHeight = bucketHeight;
            this.highFps = highFps;
            this.hdr = hdr;
            this.bitrateKbps = Math.max(80, bitrateKbps);
            this.label = label;
        }
    }

    public static final class Decision {
        public static final Decision KEEP = new Decision(Action.KEEP, null, -1, "keep");

        public final Action action;
        public final Tier target;
        public final int targetIndex;
        public final String reason;

        public Decision(Action action, Tier target, int targetIndex, String reason) {
            this.action = action;
            this.target = target;
            this.targetIndex = targetIndex;
            this.reason = reason;
        }
    }

    private int mEwmaKbps;
    private long mLastSwitchMs = -60_000L;
    private long mLastStallMs = -60_000L;
    private long mStallStartMs;
    private long mSeekGraceUntilMs;
    private long mPrevPositionMs;
    private long mPrevEvalMs;
    private boolean mHasPrevPosition;
    private long mPrevBufferAheadMs;
    private boolean mHasPrevBuffer;
    private int mBufferDrainStreak;
    private int mStepDownCount;

    /** Resets per-video timeline state while retaining the learned network throughput EWMA. */
    public void resetForNewVideo() {
        mLastSwitchMs = -60_000L;
        mLastStallMs = -60_000L;
        mStallStartMs = 0L;
        mSeekGraceUntilMs = 0L;
        mPrevPositionMs = 0L;
        mPrevEvalMs = 0L;
        mHasPrevPosition = false;
        mPrevBufferAheadMs = 0L;
        mHasPrevBuffer = false;
        mBufferDrainStreak = 0;
        mStepDownCount = 0;
    }

    public void seedThroughputKbps(int kbps) {
        if (kbps > 0) {
            mEwmaKbps = clampKbps(kbps);
        }
    }

    /** Called when transport switches (e.g. Wi-Fi -> Cellular) so stale Wi-Fi speed decays fast. */
    public void onNetworkChanged(boolean isWifi, boolean isMetered, int linkDownKbps) {
        int estimate = estimateLinkKbps(isWifi, isMetered, linkDownKbps);
        if (mEwmaKbps <= 0 || (!isWifi && mEwmaKbps > estimate)) {
            mEwmaKbps = estimate;
        }
        mBufferDrainStreak = 0;
    }

    public int getEwmaKbps() {
        return mEwmaKbps;
    }

    /**
     * Feeds an observed byte/time transfer sample into the asymmetric throughput EWMA.
     * Idle ticks (small byte deltas while buffer is full), zero-byte handshakes, and tiny
     * manifest/JSON RTT bursts (&lt; 64 KB before EWMA is seeded) are ignored so metadata latency
     * never poisons initial throughput down to 144p/240p on fast connections.
     */
    public int recordBytesSample(long deltaBytes, long deltaMs, boolean isStalling) {
        return recordBytesSample(deltaBytes, deltaMs, isStalling, 0L);
    }

    /**
     * Buffer-aware throughput sampling: when forward buffer is already healthy (>= 15s) and not
     * stalling, ExoPlayer naturally idles between chunks; never let low burst deltas decay
     * {@code mEwmaKbps} downward during idle buffer-full periods.
     */
    public int recordBytesSample(long deltaBytes, long deltaMs, boolean isStalling, long bufferAheadMs) {
        if (deltaMs < 400L || deltaMs > 6_000L || deltaBytes < 0L) {
            return mEwmaKbps;
        }
        if (mEwmaKbps <= 0 && deltaBytes < 65_536L) {
            return mEwmaKbps;
        }
        if (deltaBytes < 32_768L && (!isStalling || deltaBytes == 0L)) {
            return mEwmaKbps;
        }
        int sampleKbps = clampKbps((int) Math.min(200_000L, (deltaBytes * 8L) / deltaMs));
        if (mEwmaKbps <= 0) {
            mEwmaKbps = Math.max(120, sampleKbps);
        } else {
            if (bufferAheadMs >= 15_000L && !isStalling && sampleKbps < mEwmaKbps) {
                return mEwmaKbps;
            }
            // React quickly when network degrades (alpha 0.45), conservatively when improving (0.22).
            double alpha = sampleKbps < mEwmaKbps ? 0.45 : 0.22;
            mEwmaKbps = clampKbps((int) Math.round(alpha * sampleKbps + (1.0 - alpha) * mEwmaKbps));
        }
        return mEwmaKbps;
    }

    /**
     * Builds deduplicated tiers sorted highest-to-lowest resolution, preferring actual DASH/SABR
     * manifest bitrate when present and falling back to calibrated YouTube tier estimates.
     */
    public static List<Tier> buildTiers(List<FormatItem> formats, FormatItem currentActive) {
        List<VideoQualitySelector.Choice> choices = VideoQualitySelector.buildChoices(formats, currentActive);
        if (choices.isEmpty()) {
            return Collections.emptyList();
        }
        List<Tier> out = new ArrayList<>(choices.size());
        for (VideoQualitySelector.Choice c : choices) {
            int kbps = extractBitrateKbps(c.format, c.bucketHeight, c.highFps, c.hdr);
            out.add(new Tier(c.format, c.bucketHeight, c.highFps, c.hdr, kbps, c.label));
        }
        return out;
    }

    public static int findTierIndex(List<Tier> tiers, FormatItem active) {
        if (tiers == null || tiers.isEmpty() || active == null) {
            return -1;
        }
        String activeId = active.getFormatId();
        if (activeId != null) {
            for (int i = 0; i < tiers.size(); i++) {
                FormatItem fmt = tiers.get(i).format;
                if (fmt != null && activeId.equals(fmt.getFormatId())) {
                    return i;
                }
            }
        }
        int bucket = VideoQualitySelector.resolutionBucket(active.getWidth(), active.getHeight());
        boolean highFps = active.getFrameRate() >= 45f;
        boolean hdr = VideoQualitySelector.isHdr(active);
        for (int i = 0; i < tiers.size(); i++) {
            Tier t = tiers.get(i);
            if (t.bucketHeight == bucket && t.highFps == highFps && t.hdr == hdr) {
                return i;
            }
        }
        for (int i = 0; i < tiers.size(); i++) {
            if (tiers.get(i).bucketHeight == bucket) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Recommends a fast-start maximum vertical resolution (360 / 720 / 1080) before the first media
     * segment downloads, so slow/metered connections don't stall on a giant 1080p60 init segment.
     */
    public static int recommendedInitialMaxHeight(boolean isWifi, boolean isMetered,
                                                  int linkDownKbps, int sessionEwmaKbps) {
        int effective = effectiveBandwidthKbps(sessionEwmaKbps, isWifi, isMetered, linkDownKbps);
        if (effective < 1_400) {
            return 360;
        }
        if (effective < 4_200) {
            return 720;
        }
        return AUTO_MAX_HEIGHT;
    }

    /**
     * Selects the best starting Auto tier once a video's available DASH/SABR tracks are known.
     */
    public Decision decideInitialTier(long nowMs, List<Tier> tiers, int currentIndex,
                                      boolean isWifi, boolean isMetered, int linkDownKbps) {
        if (tiers == null || tiers.isEmpty()) {
            return Decision.KEEP;
        }
        int effective = effectiveBandwidthKbps(mEwmaKbps, isWifi, isMetered, linkDownKbps);
        int budgetKbps = (int) Math.round(effective * 0.72);
        boolean allowHdr = isWifi && !isMetered && effective >= 8_000;

        int chosenIdx = -1;
        int lowestAutoIdx = -1;
        for (int i = 0; i < tiers.size(); i++) {
            Tier t = tiers.get(i);
            if (t.bucketHeight > AUTO_MAX_HEIGHT) {
                continue;
            }
            if (t.hdr && !allowHdr) {
                continue;
            }
            lowestAutoIdx = i;
            if (chosenIdx < 0 && t.bitrateKbps <= budgetKbps) {
                chosenIdx = i;
            }
        }
        if (chosenIdx < 0) {
            chosenIdx = lowestAutoIdx >= 0 ? lowestAutoIdx : tiers.size() - 1;
        }
        if (chosenIdx == currentIndex) {
            return Decision.KEEP;
        }
        mLastSwitchMs = nowMs;
        Action action = (currentIndex < 0 || chosenIdx > currentIndex) ? Action.STEP_DOWN : Action.STEP_UP;
        return new Decision(action, tiers.get(chosenIdx), chosenIdx, "init_" + effective + "kbps");
    }

    /**
     * Guards against self-inflicted startup stutter: once ExoPlayer has already begun decoding a
     * <= 1080p track (pre-selected by {@link #recommendedInitialMaxHeight} before {@code prepare()}),
     * do NOT flush the decoder & rebuffer at startup based purely on an unmeasured link-speed guess.
     * Only apply an initial mid-startup switch if:
     * <ul>
     *   <li>The active track exceeds the 1080p Auto cap (e.g. 1440p/4K slipped in), OR</li>
     *   <li>Playback is genuinely stalling with &lt; 2s RAM buffer and needs an immediate step-down.</li>
     * </ul>
     */
    public static boolean shouldApplyInitialSwitch(
            Tier currentTier, Decision initDecision, boolean isPlaying, long ramBufferAheadMs) {
        if (currentTier == null || initDecision == null
                || initDecision.action == Action.KEEP || initDecision.target == null) {
            return false;
        }
        if (currentTier.bucketHeight > AUTO_MAX_HEIGHT) {
            return true;
        }
        return initDecision.action == Action.STEP_DOWN && !isPlaying && ramBufferAheadMs < 2_000L;
    }

    /**
     * Periodic (1 Hz) evaluation while foreground video is active in Auto mode.
     */
    public Decision evaluate(long nowMs, List<Tier> tiers, int currentIndex,
                             long positionMs, long durationMs, long bufferAheadMs,
                             boolean playWhenReady, boolean isPlaying, boolean isLoading,
                             float playbackSpeed, boolean isWifi, boolean isMetered,
                             int linkDownKbps) {
        return evaluate(nowMs, tiers, currentIndex, positionMs, durationMs, bufferAheadMs,
                playWhenReady, isPlaying, isLoading, playbackSpeed, isWifi, isMetered,
                linkDownKbps, false);
    }

    /**
     * Periodic (1 Hz) evaluation with live-stream awareness: live streams stay near the live edge
     * (never suppressed by {@code nearEnd}) and use a lower 8s step-up buffer floor.
     */
    public Decision evaluate(long nowMs, List<Tier> tiers, int currentIndex,
                             long positionMs, long durationMs, long bufferAheadMs,
                             boolean playWhenReady, boolean isPlaying, boolean isLoading,
                             float playbackSpeed, boolean isWifi, boolean isMetered,
                             int linkDownKbps, boolean isLive) {
        return evaluate(nowMs, tiers, currentIndex, positionMs, durationMs, bufferAheadMs,
                bufferAheadMs, playWhenReady, isPlaying, isLoading, playbackSpeed, isWifi, isMetered,
                linkDownKbps, isLive);
    }

    /**
     * Periodic (1 Hz) evaluation separating live RAM buffer ({@code ramBufferAheadMs}, used for
     * consistent velocity/stall detection with zero unit-switch cliff) from total RAM+Flash buffer
     * ({@code totalBufferAheadMs}, used to avoid wiping a fully-buffered short video via needless
     * step-up or proactive step-down switches!).
     */
    public Decision evaluate(long nowMs, List<Tier> tiers, int currentIndex,
                             long positionMs, long durationMs,
                             long ramBufferAheadMs, long totalBufferAheadMs,
                             boolean playWhenReady, boolean isPlaying, boolean isLoading,
                             float playbackSpeed, boolean isWifi, boolean isMetered,
                             int linkDownKbps, boolean isLive) {
        if (tiers == null || tiers.size() <= 1 || currentIndex < 0 || currentIndex >= tiers.size()) {
            return Decision.KEEP;
        }
        if (!playWhenReady) {
            mStallStartMs = 0L;
            mBufferDrainStreak = 0;
            return Decision.KEEP;
        }

        float speed = Math.max(1.0f, Math.min(4.0f, playbackSpeed <= 0f ? 1.0f : playbackSpeed));

        // Detect manual user seeks (position jump far beyond normal elapsed * speed progression)
        // so scrubbing into an unbuffered section does not trigger a false quality drop.
        if (mHasPrevPosition) {
            long elapsedMs = Math.max(0L, nowMs - mPrevEvalMs);
            long expectedAdvanceMs = Math.round(elapsedMs * speed);
            long actualAdvanceMs = positionMs - mPrevPositionMs;
            if (Math.abs(actualAdvanceMs - expectedAdvanceMs) > 3_500L) {
                mSeekGraceUntilMs = nowMs + SEEK_GRACE_MS;
                mStallStartMs = 0L;
                mBufferDrainStreak = 0;
            }
        }
        mPrevPositionMs = positionMs;
        mPrevEvalMs = nowMs;
        mHasPrevPosition = true;

        boolean inSeekGrace = nowMs < mSeekGraceUntilMs;
        boolean nearEnd = !isLive && durationMs > 0L && (durationMs - positionMs) <= NEAR_END_GUARD_MS;
        long clampedRamMs = Math.max(0L, ramBufferAheadMs);
        long clampedTotalMs = Math.max(clampedRamMs, totalBufferAheadMs);
        boolean fullyBufferedToEnd = !isLive && durationMs > 0L
                && (positionMs + clampedTotalMs) >= (durationMs - 2_000L);
        boolean strongFlashCushion = !isLive && clampedTotalMs >= 30_000L && clampedTotalMs > clampedRamMs + 5_000L;

        // Track velocity strictly on consistent RAM buffer so switching between Flash and RAM never
        // synthesizes a fake -150s buffer cliff that wipes a 100% cached short video!
        long bufDeltaMs = mHasPrevBuffer ? (clampedRamMs - mPrevBufferAheadMs) : 0L;
        mPrevBufferAheadMs = clampedRamMs;
        mHasPrevBuffer = true;

        // Track genuine rebuffering stalls (wanting to play, not playing, low RAM buffer, not near end).
        boolean stalling = !isPlaying && !nearEnd && clampedRamMs < 4_500L;
        long stallDurationMs = 0L;
        if (stalling && !inSeekGrace) {
            if (mStallStartMs == 0L) {
                mStallStartMs = nowMs;
            }
            stallDurationMs = Math.max(0L, nowMs - mStallStartMs);
        } else {
            mStallStartMs = 0L;
        }

        // Track sustained RAM buffer drain while total buffer is below 13s.
        if (!inSeekGrace && !nearEnd && !fullyBufferedToEnd && !strongFlashCushion) {
            if (clampedRamMs < 13_000L && bufDeltaMs <= -400L) {
                mBufferDrainStreak++;
            } else if (bufDeltaMs >= 200L || clampedRamMs >= 15_000L) {
                mBufferDrainStreak = 0;
            }
        } else {
            mBufferDrainStreak = 0;
        }

        Tier current = tiers.get(currentIndex);
        int currentReqKbps = Math.round(current.bitrateKbps * speed);
        boolean canStepDown = currentIndex < tiers.size() - 1;

        // Rule A: Emergency rescue if actively stalled/rebuffering.
        // When Flash disk already holds the track, wait slightly longer (4s) before throwing away
        // the cached track so brief decoder/seek hiccups don't needlessly wipe Flash & reload.
        long rescueThresholdMs = (fullyBufferedToEnd || strongFlashCushion) ? 4_000L : STALL_RESCUE_MS;
        if (canStepDown && stallDurationMs >= rescueThresholdMs
                && (nowMs - mLastSwitchMs) >= MIN_STEP_DOWN_INTERVAL_MS) {
            int dropSteps = (stallDurationMs >= STALL_DOUBLE_DROP_MS && clampedRamMs < 1_000L
                    && currentIndex + 2 < tiers.size()) ? 2 : 1;
            int targetIdx = Math.min(tiers.size() - 1, currentIndex + dropSteps);
            mLastSwitchMs = nowMs;
            mLastStallMs = nowMs;
            mStepDownCount++;
            mStallStartMs = 0L;
            mBufferDrainStreak = 0;
            return new Decision(Action.STEP_DOWN, tiers.get(targetIdx), targetIdx,
                    "stall_" + stallDurationMs + "ms");
        }

        // Rule B: Proactive anti-stall step-down BEFORE buffer runs empty (disabled when video is
        // already buffered to end or backed by >=30s on local Flash at 500 MB/s).
        if (canStepDown && !nearEnd && !inSeekGrace && !fullyBufferedToEnd && !strongFlashCushion
                && (nowMs - mLastSwitchMs) >= PROACTIVE_STEP_DOWN_INTERVAL_MS) {
            boolean criticalLow = clampedRamMs < 4_500L && bufDeltaMs <= -200L;
            boolean drainingDeficit = clampedRamMs < 9_000L && mBufferDrainStreak >= 3
                    && (mEwmaKbps <= 0 || mEwmaKbps < currentReqKbps * 0.90);
            boolean severeMismatch = clampedRamMs < 12_000L && mBufferDrainStreak >= 2
                    && mEwmaKbps > 0 && mEwmaKbps < currentReqKbps * 0.65;
            if (criticalLow || drainingDeficit || severeMismatch) {
                int targetIdx = pickStepDownTarget(tiers, currentIndex, speed, mEwmaKbps);
                mLastSwitchMs = nowMs;
                mStepDownCount++;
                mBufferDrainStreak = 0;
                String reason = criticalLow ? "low_buf" : (severeMismatch ? "bw_deficit" : "buf_drain");
                return new Decision(Action.STEP_DOWN, tiers.get(targetIdx), targetIdx, reason);
            }
        }

        // Rule C: Conservative single-step upgrade when buffer & throughput have strong headroom.
        // NEVER upgrade when the remainder of the video is already 100% buffered (common on 2-5 min
        // music videos!), which would flush ExoPlayer, wipe Flash cache, and force a mid-song reload!
        long upCooldown = mStepDownCount >= 2 ? STEP_UP_BACKOFF_COOLDOWN_MS : STEP_UP_COOLDOWN_MS;
        long minUpBuf = isLive ? LIVE_STEP_UP_MIN_BUFFER_MS : STEP_UP_MIN_BUFFER_MS;
        if (isPlaying && !nearEnd && !inSeekGrace && !fullyBufferedToEnd && currentIndex > 0
                && clampedTotalMs >= minUpBuf
                && mBufferDrainStreak == 0
                && (nowMs - mLastSwitchMs) >= upCooldown
                && (nowMs - mLastStallMs) >= POST_STALL_UP_QUIET_MS) {
            int nextIdx = findNextAutoUpgradeIndex(tiers, currentIndex, isWifi, isMetered, mEwmaKbps);
            if (nextIdx >= 0) {
                Tier next = tiers.get(nextIdx);
                int nextReqKbps = Math.round(next.bitrateKbps * speed);
                double headroomFactor = isMetered ? 1.65 : 1.45;
                boolean ewmaOk = mEwmaKbps >= nextReqKbps * headroomFactor;
                boolean linkOk = linkDownKbps <= 0 || linkDownKbps >= nextReqKbps * 1.35;
                if (ewmaOk && linkOk) {
                    mLastSwitchMs = nowMs;
                    return new Decision(Action.STEP_UP, next, nextIdx, "headroom_" + mEwmaKbps + "kbps");
                }
            }
        }

        return Decision.KEEP;
    }

    private static int pickStepDownTarget(List<Tier> tiers, int currentIndex, float speed, int ewmaKbps) {
        int immediateLower = Math.min(tiers.size() - 1, currentIndex + 1);
        if (ewmaKbps <= 0) {
            return immediateLower;
        }
        int budget = (int) Math.round(ewmaKbps * 0.85);
        for (int i = immediateLower; i < tiers.size(); i++) {
            if (Math.round(tiers.get(i).bitrateKbps * speed) <= budget) {
                return i;
            }
        }
        return tiers.size() - 1;
    }

    private static int findNextAutoUpgradeIndex(List<Tier> tiers, int currentIndex,
                                                boolean isWifi, boolean isMetered, int ewmaKbps) {
        boolean allowHdr = isWifi && !isMetered && ewmaKbps >= 10_000;
        for (int i = currentIndex - 1; i >= 0; i--) {
            Tier candidate = tiers.get(i);
            if (candidate.bucketHeight > AUTO_MAX_HEIGHT) {
                return -1; // reached 1080p Auto ceiling
            }
            if (candidate.hdr && !allowHdr) {
                continue;
            }
            return i;
        }
        return -1;
    }

    private static int effectiveBandwidthKbps(int ewmaKbps, boolean isWifi, boolean isMetered, int linkDownKbps) {
        if (ewmaKbps > 0) {
            if (linkDownKbps > 0 && linkDownKbps < ewmaKbps) {
                return Math.max(200, (ewmaKbps + linkDownKbps) / 2);
            }
            return ewmaKbps;
        }
        return estimateLinkKbps(isWifi, isMetered, linkDownKbps);
    }

    private static int estimateLinkKbps(boolean isWifi, boolean isMetered, int linkDownKbps) {
        if (isWifi && !isMetered) {
            return linkDownKbps > 0 ? Math.max(1_500, Math.min(linkDownKbps / 2, 12_000)) : 8_000;
        }
        return linkDownKbps > 0 ? Math.max(600, Math.min(linkDownKbps / 3, 4_500)) : 2_600;
    }

    static int extractBitrateKbps(FormatItem format, int bucketHeight, boolean highFps, boolean hdr) {
        if (format != null) {
            MediaTrack track = format.getTrack();
            if (track != null && track.format != null && track.format.bitrate > 0) {
                return Math.max(80, track.format.bitrate / 1000);
            }
        }
        return estimateBitrateKbps(bucketHeight, highFps, hdr);
    }

    static int estimateBitrateKbps(int bucketHeight, boolean highFps, boolean hdr) {
        int base;
        if (bucketHeight >= 2160) {
            base = highFps ? 20_000 : 14_000;
        } else if (bucketHeight >= 1440) {
            base = highFps ? 12_000 : 8_000;
        } else if (bucketHeight >= 1080) {
            base = highFps ? 5_800 : 3_400;
        } else if (bucketHeight >= 720) {
            base = highFps ? 3_000 : 1_700;
        } else if (bucketHeight >= 480) {
            base = 950;
        } else if (bucketHeight >= 360) {
            base = 550;
        } else if (bucketHeight >= 240) {
            base = 300;
        } else {
            base = 150;
        }
        return hdr ? Math.round(base * 1.25f) : base;
    }

    private static int clampKbps(int kbps) {
        return Math.max(80, Math.min(200_000, kbps));
    }
}
