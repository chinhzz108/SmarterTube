package com.liskovsoft.smartyoutubetv2.mobile.update;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 1-tap in-app APK updater:
 * 1. Streams the ABI-matched release APK directly into the app's private cache directory while
 *    showing a live progress dialog (percentage + MB/MB + Cancel).
 * 2. Validates the downloaded APK (complete byte count + ZIP/APK header magic).
 * 3. Immediately launches Android's native PackageInstaller via FileProvider so the user can tap
 *    "Update" without hunting in Downloads or notifications.
 * 4. On Android 8+, guides the user to the per-app "Install unknown apps" toggle if not granted yet
 *    and keeps a ready "Install now" prompt waiting so no re-download is needed.
 */
public final class ApkDownloader {
    private static final String TAG = ApkDownloader.class.getSimpleName();
    private static final String UPDATE_DIR = "updates";
    private static final int BUFFER_SIZE = 16 * 1024;
    private static final long PROGRESS_THROTTLE_MS = 120L;

    private static final AtomicBoolean sDownloading = new AtomicBoolean(false);

    private ApkDownloader() {
    }

    /** Backwards-compatible entry point. */
    public static void download(Context context, String url) {
        downloadAndInstall(context, url, null);
    }

    /** Downloads {@code url} with in-app progress UI and automatically opens the Android installer. */
    public static void downloadAndInstall(Context context, String url, @Nullable String versionTag) {
        if (context == null || !UpdateInstallPolicy.isTrustedGithubUrl(url)) {
            Log.e(TAG, "Blocked untrusted APK download URL: %s", url);
            return;
        }
        if (!(context instanceof Activity)) {
            Log.w(TAG, "Refusing unverified background APK download without foreground Activity");
            return;
        }
        Activity activity = (Activity) context;
        if (activity.isFinishing() || activity.isDestroyed()) {
            Log.w(TAG, "Refusing APK download from finishing/destroyed Activity");
            return;
        }
        if (!sDownloading.compareAndSet(false, true)) {
            Toast.makeText(activity, R.string.mobile_update_already_downloading, Toast.LENGTH_SHORT).show();
            return;
        }

        final Context appCtx = activity.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicReference<Call> callRef = new AtomicReference<>();

        float density = activity.getResources().getDisplayMetrics().density;
        int pad = Math.round(22f * density);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, Math.round(16f * density), pad, Math.round(8f * density));

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setMax(100);
        box.addView(progressBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView statusView = new TextView(activity);
        statusView.setPadding(0, Math.round(12f * density), 0, 0);
        statusView.setText(R.string.mobile_update_connecting);
        box.addView(statusView);

        String title = versionTag != null && !versionTag.isEmpty()
                ? activity.getString(R.string.mobile_update_downloading_title_ver, ReleaseNotes.displayTag(versionTag))
                : activity.getString(R.string.mobile_update_downloading_title);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel, (d, w) -> {
                    cancelled.set(true);
                    Call activeCall = callRef.get();
                    if (activeCall != null) {
                        activeCall.cancel();
                    }
                })
                .create();
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        new Thread(() -> {
            File targetFile = null;
            File partFile = null;
            Exception failure = null;
            try {
                File dir = new File(appCtx.getCacheDir(), UPDATE_DIR);
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new IOException("Could not create updates cache dir");
                }
                cleanupOldFiles(dir);

                String fileName = UpdateInstallPolicy.safeApkFilename(versionTag);
                targetFile = new File(dir, fileName);
                partFile = new File(dir, fileName + ".part");

                OkHttpClient client = MobileUpdateChecker.createStrictGithubClient(120);

                Request request = new Request.Builder()
                        .url(url)
                        .header("Accept", "application/octet-stream")
                        .build();
                if (cancelled.get()) {
                    throw new IOException("Cancelled");
                }
                Call call = client.newCall(request);
                callRef.set(call);
                if (cancelled.get()) {
                    call.cancel();
                    throw new IOException("Cancelled");
                }

                try (Response response = call.execute()) {
                    if (!response.isSuccessful() || response.body() == null) {
                        throw new IOException("HTTP " + response.code());
                    }
                    ResponseBody body = response.body();
                    long totalBytes = body.contentLength();
                    byte[] header = new byte[4];
                    int headerRead = 0;
                    long bytesWritten = 0L;
                    long lastUiUpdate = 0L;

                    try (InputStream in = body.byteStream();
                         FileOutputStream out = new FileOutputStream(partFile)) {
                        byte[] buf = new byte[BUFFER_SIZE];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if (cancelled.get()) {
                                throw new IOException("Cancelled");
                            }
                            if (headerRead < 4) {
                                int copy = Math.min(4 - headerRead, n);
                                System.arraycopy(buf, 0, header, headerRead, copy);
                                headerRead += copy;
                            }
                            out.write(buf, 0, n);
                            bytesWritten += n;

                            long now = System.currentTimeMillis();
                            if (now - lastUiUpdate >= PROGRESS_THROTTLE_MS
                                    || (totalBytes > 0 && bytesWritten >= totalBytes)) {
                                lastUiUpdate = now;
                                final long writtenSnap = bytesWritten;
                                final long totalSnap = totalBytes;
                                main.post(() -> {
                                    if (!dialog.isShowing()) {
                                        return;
                                    }
                                    int pct = UpdateInstallPolicy.computePercent(writtenSnap, totalSnap);
                                    if (pct >= 0) {
                                        progressBar.setIndeterminate(false);
                                        progressBar.setProgress(pct);
                                    } else {
                                        progressBar.setIndeterminate(true);
                                    }
                                    statusView.setText(UpdateInstallPolicy.formatProgress(writtenSnap, totalSnap));
                                });
                            }
                        }
                        out.flush();
                    }

                    if (!UpdateInstallPolicy.isCompleteDownload(bytesWritten, totalBytes)) {
                        throw new IOException("Incomplete download: " + bytesWritten + " / " + totalBytes);
                    }
                    if (!UpdateInstallPolicy.isValidApkMagic(header, headerRead)) {
                        throw new SecurityException("Downloaded file is not a valid APK");
                    }
                    if (targetFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        targetFile.delete();
                    }
                    // Rename to the .apk extension BEFORE PackageManager.getPackageArchiveInfo():
                    // several OEMs reject archive paths that don't end with ".apk".
                    if (!partFile.renameTo(targetFile)) {
                        throw new IOException("Failed to finalize downloaded APK");
                    }
                    if (!verifyDownloadedApkMatchesApp(appCtx, targetFile)) {
                        //noinspection ResultOfMethodCallIgnored
                        targetFile.delete();
                        throw new SecurityException("Downloaded APK package or signing certificate mismatch");
                    }
                }
            } catch (Exception e) {
                failure = e;
                if (partFile != null && partFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                }
                if (targetFile != null && targetFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    targetFile.delete();
                }
            } finally {
                sDownloading.set(false);
            }

            final File readyApk = targetFile;
            final Exception err = failure;
            main.post(() -> {
                safeDismiss(dialog);
                if (cancelled.get()) {
                    return;
                }
                if (err != null || readyApk == null || !readyApk.exists()) {
                    Log.e(TAG, "In-app APK download failed: %s", err != null ? err.getMessage() : "missing file");
                    showDownloadFailedDialog(activity, url, versionTag, !isSecurityFailure(err));
                    return;
                }
                promptOrLaunchInstaller(activity, readyApk, versionTag);
            });
        }, "TubeTubeApkUpdater").start();
    }

    /** Launches Android's APK installer immediately, or guides unknown-sources permission on API 26+. */
    static void promptOrLaunchInstaller(Activity activity, File apkFile, @Nullable String versionTag) {
        Context appCtx = activity.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !appCtx.getPackageManager().canRequestPackageInstalls()) {
            if (activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            new AlertDialog.Builder(activity)
                    .setTitle(R.string.mobile_update_permission_title)
                    .setMessage(R.string.mobile_update_permission_message)
                    .setPositiveButton(R.string.mobile_update_open_permission, (d, w) -> {
                        try {
                            Intent perm = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + appCtx.getPackageName()));
                            activity.startActivity(perm);
                        } catch (Exception e) {
                            Log.e(TAG, "Could not open unknown sources settings: %s", e.getMessage());
                        }
                        showInstallReadyDialog(activity, apkFile, versionTag);
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        launchInstaller(activity, apkFile);
    }

    /** Keeps a 1-tap Install prompt waiting once the user returns from Unknown Sources Settings. */
    private static void showInstallReadyDialog(Activity activity, File apkFile, @Nullable String versionTag) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        String label = versionTag != null && !versionTag.isEmpty()
                ? ReleaseNotes.displayTag(versionTag) : "";
        new AlertDialog.Builder(activity)
                .setTitle(R.string.mobile_update_ready_title)
                .setMessage(activity.getString(R.string.mobile_update_ready_message, label))
                .setPositiveButton(R.string.mobile_update_install_now,
                        (d, w) -> promptOrLaunchInstaller(activity, apkFile, versionTag))
                .setNegativeButton(R.string.mobile_update_later, null)
                .show();
    }

    private static void launchInstaller(Context context, File apkFile) {
        try {
            Context appCtx = context.getApplicationContext();
            Uri contentUri = FileProvider.getUriForFile(
                    appCtx,
                    UpdateInstallPolicy.fileProviderAuthority(appCtx.getPackageName()),
                    apkFile);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(contentUri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(install);
        } catch (Exception e) {
            Log.e(TAG, "PackageInstaller launch failed: %s", e.getMessage());
            Toast.makeText(context, R.string.mobile_update_install_failed, Toast.LENGTH_LONG).show();
        }
    }

    private static boolean isSecurityFailure(@Nullable Throwable err) {
        Throwable cur = err;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (cur instanceof SecurityException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static void showDownloadFailedDialog(Activity activity, String url, @Nullable String versionTag,
                                                 boolean allowExternalFallback) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(R.string.mobile_update_download_failed_title)
                .setMessage(R.string.mobile_update_download_failed_message)
                .setPositiveButton(R.string.mobile_update_retry,
                        (d, w) -> downloadAndInstall(activity, url, versionTag))
                .setNegativeButton(android.R.string.cancel, null);
        // Never offer an unverified browser/DownloadManager bypass after a signature/magic/host failure.
        if (allowExternalFallback) {
            builder.setNeutralButton(R.string.mobile_about_download_external,
                    (d, w) -> fallbackSystemDownload(activity, url, versionTag));
        }
        builder.show();
    }

    private static void cleanupOldFiles(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f != null && f.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private static void safeDismiss(AlertDialog dialog) {
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Verifies the downloaded APK has the exact same Android packageName AND signing certificate
     * SHA-256 digest as the currently installed app before handing it to PackageInstaller.
     */
    @SuppressWarnings("deprecation")
    private static boolean verifyDownloadedApkMatchesApp(Context appCtx, File apkFile) {
        try {
            PackageManager pm = appCtx.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? (PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES)
                    : PackageManager.GET_SIGNATURES;
            PackageInfo downloaded = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), flags);
            if (downloaded == null || !appCtx.getPackageName().equals(downloaded.packageName)) {
                return false;
            }
            PackageInfo installed = pm.getPackageInfo(appCtx.getPackageName(), flags);
            Set<String> installedDigests = extractCertSha256(installed);
            Set<String> downloadedDigests = extractCertSha256(downloaded);
            if (installedDigests.isEmpty() || downloadedDigests.isEmpty()) {
                return false;
            }
            for (String digest : downloadedDigests) {
                if (installedDigests.contains(digest)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            Log.e(TAG, "APK verification failed: %s", e.getMessage());
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static Set<String> extractCertSha256(@Nullable PackageInfo info) {
        Set<String> digests = new HashSet<>();
        if (info == null) {
            return digests;
        }
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            sigs = Api28.getSignatures(info);
        }
        if ((sigs == null || sigs.length == 0) && info.signatures != null) {
            sigs = info.signatures;
        }
        if (sigs == null) {
            return digests;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Signature sig : sigs) {
                if (sig == null) continue;
                byte[] hash = md.digest(sig.toByteArray());
                StringBuilder hex = new StringBuilder(hash.length * 2);
                for (byte b : hash) {
                    hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                    hex.append(Character.forDigit(b & 0xF, 16));
                }
                digests.add(hex.toString());
            }
        } catch (Exception ignored) {
        }
        return digests;
    }

    /** Isolated API 28 helper so Dalvik (API 17-19) never verifies SigningInfo at class-load time. */
    @RequiresApi(Build.VERSION_CODES.P)
    private static final class Api28 {
        @Nullable
        static Signature[] getSignatures(PackageInfo info) {
            android.content.pm.SigningInfo si = info.signingInfo;
            if (si == null) {
                return null;
            }
            return si.hasMultipleSigners() ? si.getApkContentsSigners() : si.getSigningCertificateHistory();
        }
    }

    /** Fallback to Android DownloadManager / browser if direct in-app stream fails or has no Activity. */
    private static void fallbackSystemDownload(Context context, String url, @Nullable String versionTag) {
        if (!UpdateInstallPolicy.isTrustedGithubUrl(url)) {
            Log.e(TAG, "Blocked untrusted fallback APK URL: %s", url);
            return;
        }
        try {
            DownloadManager dm = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                throw new IllegalStateException("No DownloadManager");
            }
            String name = UpdateInstallPolicy.safeApkFilename(versionTag);
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url))
                    .setTitle(name)
                    .setMimeType("application/vnd.android.package-archive")
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            dm.enqueue(request);
            Toast.makeText(context, R.string.mobile_update_downloading, Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Log.e(TAG, "DownloadManager failed, opening URL instead: %s", e.getMessage());
            try {
                context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {
            }
        }
    }
}
