package com.liskovsoft.smartyoutubetv2.mobile.update;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.text.HtmlCompat;

import com.liskovsoft.smartyoutubetv2.tv.BuildConfig;
import com.liskovsoft.smartyoutubetv2.tv.R;

/**
 * Shared interactive "Check for updates -> Download & Install" UI flow used by Settings, About,
 * and startup update notices.
 */
public final class MobileUpdateFlow {
    private static boolean sChecking;

    private MobileUpdateFlow() {
    }

    /** Checks GitHub releases now and presents the result dialog (with 1-tap Download & Install). */
    public static void checkInteractive(Activity activity, @Nullable Runnable onFinished) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            if (onFinished != null) onFinished.run();
            return;
        }
        if (sChecking) {
            if (onFinished != null) onFinished.run();
            return;
        }
        sChecking = true;
        Toast.makeText(activity, R.string.mobile_about_checking, Toast.LENGTH_SHORT).show();

        MobileUpdateChecker.check(
                activity.getString(R.string.mobile_about_url_releases_api),
                BuildConfig.VERSION_NAME,
                result -> {
                    sChecking = false;
                    if (onFinished != null) {
                        onFinished.run();
                    }
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    showResult(activity, result);
                });
    }

    public static void showResult(Activity activity, MobileUpdateChecker.Result result) {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);

        switch (result.status) {
            case UPDATE_AVAILABLE: {
                String html = ReleaseNotes.whatsNewHtml(result.latestNotes);
                builder.setTitle(activity.getString(R.string.mobile_update_details_title,
                                ReleaseNotes.displayTag(result.latestTag)))
                        .setMessage(html != null
                                ? HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_LEGACY)
                                : activity.getString(R.string.mobile_about_update_available, result.latestTag))
                        .setPositiveButton(R.string.mobile_about_download,
                                (d, w) -> ApkDownloader.downloadAndInstall(activity, result.assetUrl, result.latestTag))
                        .setNeutralButton(R.string.mobile_about_open_releases,
                                (d, w) -> openUrl(activity, releaseOrFallback(activity, result.releaseUrl)))
                        .setNegativeButton(R.string.mobile_update_later, null);
                break;
            }
            case NO_COMPATIBLE_ASSET:
                builder.setTitle(R.string.mobile_about_check_updates)
                        .setMessage(R.string.mobile_about_no_asset)
                        .setPositiveButton(R.string.mobile_about_open_releases,
                                (d, w) -> openUrl(activity, releaseOrFallback(activity, result.releaseUrl)))
                        .setNegativeButton(android.R.string.cancel, null);
                break;
            case ERROR:
                builder.setTitle(R.string.mobile_about_check_updates)
                        .setMessage(R.string.mobile_about_check_failed)
                        .setPositiveButton(R.string.mobile_about_open_releases,
                                (d, w) -> openUrl(activity, activity.getString(R.string.mobile_about_url_releases)))
                        .setNegativeButton(android.R.string.cancel, null);
                break;
            case UP_TO_DATE:
            default:
                builder.setTitle(R.string.mobile_about_check_updates)
                        .setMessage(activity.getString(R.string.mobile_about_up_to_date, BuildConfig.VERSION_NAME))
                        .setPositiveButton(android.R.string.ok, null);
                break;
        }
        builder.show();
    }

    private static String releaseOrFallback(Activity activity, @Nullable String releaseUrl) {
        return releaseUrl != null ? releaseUrl : activity.getString(R.string.mobile_about_url_releases);
    }

    private static void openUrl(Activity activity, String url) {
        if (!UpdateInstallPolicy.isTrustedGithubUrl(url)) {
            return;
        }
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Toast.makeText(activity, activity.getString(R.string.mobile_about_no_browser, url), Toast.LENGTH_LONG).show();
        }
    }
}
