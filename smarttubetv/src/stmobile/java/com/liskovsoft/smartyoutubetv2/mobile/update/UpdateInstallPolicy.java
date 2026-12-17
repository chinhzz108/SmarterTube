package com.liskovsoft.smartyoutubetv2.mobile.update;

import androidx.annotation.Nullable;

import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Pure validation and formatting helpers for in-app APK update downloads and FileProvider install.
 */
public final class UpdateInstallPolicy {
    private static final double BYTES_PER_MB = 1024.0 * 1024.0;
    private static final Set<String> TRUSTED_GITHUB_HOSTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "api.github.com",
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com"
    )));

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

    private static final String REPO_GITHUB_PREFIX = "/chinhzz108/tubetube";
    private static final String REPO_GITHUB_LEGACY_PREFIX = "/chinhzz108/smartertube";
    private static final String REPO_API_PREFIX = "/repos/chinhzz108/tubetube/";
    private static final String REPO_API_LEGACY_PREFIX = "/repos/chinhzz108/smartertube/";
    // Immutable numeric GitHub repository ID for chinhzz108/TubeTube (formerly SmarterTube).
    // GitHub's REST API 301-redirects renamed repos to /repositories/<id>/..., so allowing this
    // exact ID keeps the updater working across future renames without opening any other repo.
    private static final String REPO_API_ID_PREFIX = "/repositories/1490192675/";

    /**
     * Allows only HTTPS URLs pointing to this fork's official GitHub repo/API endpoints or
     * GitHub's signed release-asset CDN hosts, with no embedded credentials, non-standard ports,
     * or path-traversal segments. Blocks HTTP downgrade, third-party GitHub repos, and MITM.
     */
    public static boolean isTrustedGithubUrl(@Nullable String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            int port = uri.getPort();
            if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            if (host == null || host.isEmpty() || uri.getRawUserInfo() != null) {
                return false;
            }
            if (port != -1 && port != 443) {
                return false;
            }
            String lowerHost = host.toLowerCase(Locale.ROOT);
            if (!TRUSTED_GITHUB_HOSTS.contains(lowerHost)) {
                return false;
            }
            String rawPath = uri.getRawPath();
            if (rawPath != null && (rawPath.contains("..") || rawPath.contains("\\") || rawPath.contains("%2e") || rawPath.contains("%2E"))) {
                return false;
            }
            String normalizedPath = uri.normalize().getPath();
            String lowerPath = normalizedPath != null ? normalizedPath.toLowerCase(Locale.ROOT) : "";
            if ("github.com".equals(lowerHost)) {
                return matchesRepoPrefix(lowerPath, REPO_GITHUB_PREFIX)
                        || matchesRepoPrefix(lowerPath, REPO_GITHUB_LEGACY_PREFIX);
            }
            if ("api.github.com".equals(lowerHost)) {
                return lowerPath.startsWith(REPO_API_PREFIX)
                        || lowerPath.startsWith(REPO_API_ID_PREFIX)
                        || lowerPath.startsWith(REPO_API_LEGACY_PREFIX);
            }
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean matchesRepoPrefix(String lowerPath, String prefix) {
        return lowerPath.equals(prefix) || lowerPath.startsWith(prefix + "/");
    }
}
