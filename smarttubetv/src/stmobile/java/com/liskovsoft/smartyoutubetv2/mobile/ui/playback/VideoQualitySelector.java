package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.track.MediaTrack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure (Android-free) YouTube-style video quality tier deduplicator & formatter.
 *
 * ExoPlayer exposes 15–30 raw DASH tracks per video (separate AVC/VP9/AV1 codecs per resolution).
 * This selector collapses them into clean phone-friendly choices (4K, 1440p, 1080p60, 1080p, 720p,
 * 480p, 360p, 240p, 144p), preferring the active codec or reliable hardware codecs (VP9/AVC) per tier.
 */
public final class VideoQualitySelector {

    public static final class Choice {
        public final FormatItem format;
        public final int bucketHeight;
        public final boolean highFps;
        public final boolean hdr;
        public final String label;

        Choice(FormatItem format, int bucketHeight, boolean highFps, boolean hdr, String label) {
            this.format = format;
            this.bucketHeight = bucketHeight;
            this.highFps = highFps;
            this.hdr = hdr;
            this.label = label;
        }
    }

    private VideoQualitySelector() {}

    /** Deduplicates and sorts available video tracks from highest resolution to lowest. */
    public static List<Choice> buildChoices(List<FormatItem> formats, FormatItem currentActive) {
        if (formats == null || formats.isEmpty()) {
            return Collections.emptyList();
        }
        String activeId = currentActive != null ? currentActive.getFormatId() : null;
        Map<String, Choice> bestByTier = new LinkedHashMap<>();

        for (FormatItem fmt : formats) {
            if (fmt == null || fmt.getFormatId() == null || fmt.getHeight() <= 0) {
                continue;
            }
            int bucket = resolutionBucket(fmt.getWidth(), fmt.getHeight());
            if (bucket <= 0) {
                continue;
            }
            boolean highFps = fmt.getFrameRate() >= 45f;
            boolean hdr = isHdr(fmt);
            String tierKey = bucket + "|" + (highFps ? "60" : "30") + "|" + (hdr ? "hdr" : "sdr");
            Choice existing = bestByTier.get(tierKey);
            if (existing == null || preferenceRank(fmt, activeId) > preferenceRank(existing.format, activeId)) {
                bestByTier.put(tierKey, new Choice(fmt, bucket, highFps, hdr, formatTierLabel(bucket, highFps, hdr)));
            }
        }

        List<Choice> out = new ArrayList<>(bestByTier.values());
        Collections.sort(out, (a, b) -> {
            if (a.bucketHeight != b.bucketHeight) {
                return Integer.compare(b.bucketHeight, a.bucketHeight);
            }
            if (a.highFps != b.highFps) {
                return a.highFps ? -1 : 1;
            }
            if (a.hdr != b.hdr) {
                return a.hdr ? -1 : 1;
            }
            return 0;
        });
        return out;
    }

    /** Maps raw width/height (including 21:9 cinema and vertical videos) to a standard YouTube tier. */
    public static int resolutionBucket(int width, int height) {
        if (height <= 0 && width <= 0) {
            return 0;
        }
        int effective;
        if (width > 0 && height > 0) {
            if (height > width) {
                effective = width; // vertical video (e.g. 1080x1920 -> 1080p)
            } else {
                effective = Math.max(height, (width * 9 + 8) / 16); // cinema 1920x800 -> 1080p
            }
        } else {
            effective = Math.max(width, height);
        }
        int[] tiers = {4320, 2160, 1440, 1080, 720, 480, 360, 240, 144};
        for (int t : tiers) {
            if (effective >= t * 92 / 100) {
                return t;
            }
        }
        return effective;
    }

    public static String formatTierLabel(int bucket, boolean highFps, boolean hdr) {
        StringBuilder sb = new StringBuilder();
        sb.append(bucket).append('p');
        if (highFps) {
            sb.append("60");
        }
        if (bucket >= 4320) {
            sb.append(" 8K");
        } else if (bucket >= 2160) {
            sb.append(" 4K");
        }
        if (hdr) {
            sb.append(" HDR");
        }
        return sb.toString();
    }

    /** Short badge text for currently active playback format (e.g. "1080p60", "720p", "2160p 4K"). */
    public static String shortLabel(FormatItem format) {
        if (format == null || format.getHeight() <= 0) {
            return null;
        }
        int bucket = resolutionBucket(format.getWidth(), format.getHeight());
        if (bucket <= 0) {
            return null;
        }
        return formatTierLabel(bucket, format.getFrameRate() >= 45f, isHdr(format));
    }

    /** True when the saved video preference is Auto / default adaptive selection. */
    public static boolean isAutoMode(FormatItem savedPref) {
        return savedPref == null || savedPref.isDefault() || savedPref.getHeight() <= 0;
    }

    /**
     * True when a video {@link FormatItem} would disable ExoPlayer's video renderer (pitch-black
     * screen with audio only) either immediately or after {@code ExoFormatItem.from(String)}
     * reloads it from SharedPreferences.
     *
     * Catches {@code null}, {@link FormatItem#NO_VIDEO} ({@code isDefault() == true}), and
     * {@link FormatItem#VIDEO_AUTO} (whose {@code id} and {@code codecs} are both empty, causing
     * upstream {@code ExoFormatItem.from(spec)} to deserialize it as {@link FormatItem#NO_VIDEO}).
     */
    public static boolean isVideoDisabledOrCorrupted(FormatItem format) {
        if (format == null || format.isDefault()) {
            return true;
        }
        MediaTrack track = format.getTrack();
        if (track != null) {
            if (track.format == null) {
                return true;
            }
            boolean emptyId = track.format.id == null || track.format.id.isEmpty();
            boolean emptyCodecs = track.format.codecs == null || track.format.codecs.isEmpty();
            if (emptyId && emptyCodecs) {
                return true;
            }
            return track.format.width <= 0 && track.format.height <= 0;
        }
        boolean emptyFormatId = format.getFormatId() == null || format.getFormatId().isEmpty();
        return (format.getHeight() <= 0 && format.getWidth() <= 0) || emptyFormatId;
    }

    /** Inverse of {@link #isVideoDisabledOrCorrupted(FormatItem)}: safe to pass to PlayerData. */
    public static boolean isSafeToPersist(FormatItem format) {
        return !isVideoDisabledOrCorrupted(format);
    }

    /** True if {@code choice} matches the currently playing format tier. */
    public static boolean matchesActive(Choice choice, FormatItem active) {
        if (choice == null || active == null || active.getHeight() <= 0) {
            return false;
        }
        if (choice.format != null && choice.format.getFormatId() != null
                && choice.format.getFormatId().equals(active.getFormatId())) {
            return true;
        }
        return choice.bucketHeight == resolutionBucket(active.getWidth(), active.getHeight())
                && choice.highFps == (active.getFrameRate() >= 45f)
                && choice.hdr == isHdr(active);
    }

    static boolean isHdr(FormatItem fmt) {
        CharSequence title = fmt != null ? fmt.getTitle() : null;
        return title != null && title.toString().toUpperCase(Locale.ROOT).contains("HDR");
    }

    private static int preferenceRank(FormatItem fmt, String activeId) {
        if (fmt == null) {
            return 0;
        }
        if (activeId != null && activeId.equals(fmt.getFormatId())) {
            return 100;
        }
        if (fmt.isSelected()) {
            return 90;
        }
        String title = fmt.getTitle() != null ? fmt.getTitle().toString().toLowerCase(Locale.ROOT) : "";
        if (title.contains("vp9") || title.contains("vp09")) {
            return 30;
        }
        if (title.contains("avc") || title.contains("h264")) {
            return 25;
        }
        if (title.contains("av01") || title.contains("av1")) {
            return 15;
        }
        return 10;
    }
}
