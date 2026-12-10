package com.liskovsoft.smartyoutubetv2.mobile.update;

import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Pure validation and formatting helpers for in-app APK update downloads and FileProvider install.
 */
public final class UpdateInstallPolicy {
    private static final double BYTES_PER_MB = 1024.0 * 1024.0;

    private UpdateInstallPolicy() {
    }

    /** Verifies ZIP/APK local file header magic bytes ({@code PK\x03\x04}). */
    public static boolean isValidApkMagic(@Nullable byte[] header, int length) {
        return header != null
                && length >= 4
                && header.length >= 4
                && header[0] == 0x50
                && header[1] == 0x4B
                && header[2] == 0x03
                && header[3] == 0x04;
    }

    /** True when the downloaded file is non-empty and matches Content-Length (when known). */
    public static boolean isCompleteDownload(long bytesWritten, long contentLength) {
        if (bytesWritten <= 0L) {
            return false;
        }
        return contentLength <= 0L || bytesWritten == contentLength;
    }

    /** Download percentage (0..100), or -1 when total size is unknown (indeterminate bar). */
    public static int computePercent(long bytesWritten, long contentLength) {
        if (contentLength <= 0L) {
            return -1;
        }
        if (bytesWritten <= 0L) {
            return 0;
        }
        long pct = (bytesWritten * 100L) / contentLength;
        return (int) Math.max(0L, Math.min(100L, pct));
    }

    /** Human-readable download progress string, e.g. {@code "18.4 MB / 44.2 MB (42%)"}. */
    public static String formatProgress(long bytesWritten, long contentLength) {
        double doneMb = Math.max(0L, bytesWritten) / BYTES_PER_MB;
        if (contentLength > 0L) {
            double totalMb = contentLength / BYTES_PER_MB;
            int pct = computePercent(bytesWritten, contentLength);
            return String.format(Locale.US, "%.1f MB / %.1f MB (%d%%)", doneMb, totalMb, pct);
        }
        return String.format(Locale.US, "%.1f MB", doneMb);
    }

    /** Authority registered by the merged FileProvider manifest entry. */
    public static String fileProviderAuthority(String packageName) {
        return packageName + ".update_provider";
    }

    /** Safe local cache filename for the downloaded APK. */
    public static String safeApkFilename(@Nullable String versionTag) {
        if (versionTag == null || versionTag.trim().isEmpty()) {
            return "TubeTube-update.apk";
        }
        String sanitized = versionTag.trim().replaceAll("[^A-Za-z0-9._-]", "-");
        if (sanitized.isEmpty()) {
            return "TubeTube-update.apk";
        }
        return "TubeTube-" + sanitized + ".apk";
    }
}
