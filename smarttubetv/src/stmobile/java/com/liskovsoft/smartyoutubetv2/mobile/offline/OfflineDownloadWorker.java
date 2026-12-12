package com.liskovsoft.smartyoutubetv2.mobile.offline;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.smartyoutubetv2.tv.R;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Saves one video: its video and audio streams (or one of them) by chunked ranged GETs appended to
 * {@code .part} files, resumable by file length, looking the URL up again when it expires. The work
 * request carries the network constraint (unmetered when "Wi-Fi only"), so WorkManager pauses it on
 * a lost connection and re-runs it on return; the partial files survive.
 */
public class OfflineDownloadWorker extends Worker {
    private static final String TAG = OfflineDownloadWorker.class.getSimpleName();
    static final String KEY_VIDEO_ID = "video_id";
    private static final String CHANNEL_ID = "offline_downloads";
    private static final int NOTIFICATION_ID_BASE = 9100;
    private static final int MAX_THUMBNAIL_BYTES = 2 * 1024 * 1024;
    /** Tracks the sole active worker UUID per videoId so cancelled older workers never clobber replacements. */
    private static final ConcurrentHashMap<String, UUID> sActiveWorkerIds = new ConcurrentHashMap<>();

    static void invalidateActiveWorker(String videoId) {
        if (videoId != null) {
            sActiveWorkerIds.remove(videoId);
        }
    }

    private boolean isSuperseded(String videoId) {
        return isStopped() || !getId().equals(sActiveWorkerIds.get(videoId));
    }

    public OfflineDownloadWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        String videoId = getInputData().getString(KEY_VIDEO_ID);
        Context context = getApplicationContext();
        OfflineStore store = OfflinePrefs.store(context);
        SavedVideo meta = OfflineStore.isValidVideoId(videoId) ? store.get(videoId) : null;
        if (meta == null) return Result.failure();
        if (meta.isDone()) return Result.success();
        if (SavedVideo.PAUSED.equals(meta.state)) return Result.success(); // user paused before we ran

        final long expectedCreatedAt = meta.createdAt;
        final int expectedMaxHeight = meta.maxHeight;
        sActiveWorkerIds.put(videoId, getId());

        OkHttpClient client = OfflineResolver.newClient();
        OfflineEngineResolver resolver = new OfflineEngineResolver(context, new OfflineResolver(client));
        // Saves started before there was a quality choice were 360p.
        int maxHeight = meta.maxHeight < 0 ? 360 : meta.maxHeight;
        try {
            if (!setStateIfActive(store, meta, SavedVideo.DOWNLOADING, null, expectedCreatedAt, expectedMaxHeight)) {
                return Result.success();
            }
            OfflineSource source = resolver.resolve(videoId, maxHeight);
            if (isSuperseded(videoId)) {
                return stopped(store, meta, expectedCreatedAt, expectedMaxHeight);
            }
            if (source.saveability != OfflinePlayerResponse.Saveability.SAVEABLE) {
                return fail(store, meta, reasonFor(context, source.saveability), expectedCreatedAt, expectedMaxHeight);
            }
            // Verify meta still belongs to this worker generation before applyResolved() can delete .part files.
            SavedVideo current = store.get(videoId);
            if (current == null || SavedVideo.PAUSED.equals(current.state)
                    || current.createdAt != expectedCreatedAt || current.maxHeight != expectedMaxHeight) {
                return Result.success();
            }
            applyResolved(context, store, meta, source);
            if (!store.putIfExistsAndMatches(meta, expectedCreatedAt, expectedMaxHeight)) return Result.success();
            fetchThumbnail(client, store, videoId, source.thumbnailUrl);

            if (isSuperseded(videoId)) {
                return stopped(store, meta, expectedCreatedAt, expectedMaxHeight);
            }
            if (!OfflineDownloadPlan.hasEnoughSpace(meta.totalBytes, store.bytesOnDisk(videoId), OfflinePrefs.freeBytes(context))) {
                return fail(store, meta, context.getString(R.string.mobile_offline_no_space), expectedCreatedAt, expectedMaxHeight);
            }
            updateForegroundSafe(context, meta,
                    OfflineDownloadPlan.percent(store.bytesOnDisk(videoId), meta.totalBytes));

            Result result = null;
            if (source.video != null) {
                result = transfer(client, resolver, store, meta, source, false, maxHeight, expectedCreatedAt, expectedMaxHeight);
            }
            if (result == null && source.audio != null) {
                result = transfer(client, resolver, store, meta, source, true, maxHeight, expectedCreatedAt, expectedMaxHeight);
            }
            if (result != null) return result;
            if (isSuperseded(videoId)) {
                return stopped(store, meta, expectedCreatedAt, expectedMaxHeight);
            }

            meta.totalBytes = store.bytesOnDisk(videoId);
            if (!setStateIfActive(store, meta, SavedVideo.DONE, null, expectedCreatedAt, expectedMaxHeight)) {
                return Result.success();
            }
            notifyDone(context, meta);
            return Result.success();
        } catch (IOException e) {
            if (isSuperseded(videoId)) return stopped(store, meta, expectedCreatedAt, expectedMaxHeight);
            Log.e(TAG, "download %s failed: %s", videoId, e.getMessage());
            return retryOrFail(store, meta, e.getClass().getSimpleName() + ": " + e.getMessage(), expectedCreatedAt, expectedMaxHeight);
        } catch (RuntimeException e) {
            if (isSuperseded(videoId)) return stopped(store, meta, expectedCreatedAt, expectedMaxHeight);
            Log.e(TAG, "download %s crashed: %s", videoId, e.getMessage());
            return fail(store, meta, "Unexpected error", expectedCreatedAt, expectedMaxHeight);
        } finally {
            sActiveWorkerIds.remove(videoId, getId());
        }
    }

    // ----- helpers -----

    /** Downloads one stream into its file. Returns null when it is complete, else the work result. */
    private Result transfer(OkHttpClient client, OfflineEngineResolver resolver, OfflineStore store, SavedVideo meta,
                            OfflineSource source, boolean audio, int maxHeight,
                            long expectedCreatedAt, int expectedMaxHeight) throws IOException {
        Context context = getApplicationContext();
        String videoId = meta.videoId;
        OfflineStream stream = audio ? source.audio : source.video;
        File finished = audio ? store.audioFile(videoId) : store.videoFile(videoId);
        if (finished.exists()) return null;
        File part = audio ? store.audioPartFile(videoId) : store.partFile(videoId);

        long done = part.length();
        long total = stream.contentLength;
        String url = stream.url;
        boolean reResolved = false;
        long lastNotify = 0;

        while (total <= 0 || done < total) {
            if (isSuperseded(videoId)) return stopped(store, meta, expectedCreatedAt, expectedMaxHeight);
            long[] range = OfflineDownloadPlan.nextRange(done, total);
            Request.Builder req = new Request.Builder().url(url).header("Range", "bytes=" + range[0] + "-" + range[1]);
            if (source.userAgent != null) req.header("User-Agent", source.userAgent);
            Response resp = client.newCall(req.build()).execute();
            try {
                if (isSuperseded(videoId)) return stopped(store, meta, expectedCreatedAt, expectedMaxHeight);
                int code = resp.code();
                if (OfflineDownloadPlan.isExpiredUrl(code)) {
                    if (reResolved) return retryOrFail(store, meta, "HTTP " + code, expectedCreatedAt, expectedMaxHeight);
                    OfflineSource again = resolver.resolve(videoId, maxHeight);
                    if (isSuperseded(videoId)) return stopped(store, meta, expectedCreatedAt, expectedMaxHeight);
                    OfflineStream fresh = audio ? again.audio : again.video;
                    if (again.saveability != OfflinePlayerResponse.Saveability.SAVEABLE || fresh == null
                            || !OfflineDownloadPlan.sameStream(stream.itag, total, fresh.itag, fresh.contentLength)) {
                        // The next run starts from a fresh lookup and drops what no longer matches.
                        return retryOrFail(store, meta, "stream changed", expectedCreatedAt, expectedMaxHeight);
                    }
                    url = fresh.url;
                    source.userAgent = again.userAgent;
                    reResolved = true;
                    continue;
                }
                if (code == 416 && total > 0) break; // already complete
                if (code != 206 && code != 200) return retryOrFail(store, meta, "HTTP " + code, expectedCreatedAt, expectedMaxHeight);
                if (code == 200 && done > 0) return retryOrFail(store, meta, "range ignored", expectedCreatedAt, expectedMaxHeight);
                long headerTotal = OfflineDownloadPlan.parseContentRangeTotal(resp.header("Content-Range"));
                if (headerTotal > 0 && total <= 0) {
                    total = headerTotal;
                    if (audio) meta.audioBytes = total; else meta.videoBytes = total;
                    meta.totalBytes = sum(meta);
                    if (!store.putIfExistsAndMatches(meta, expectedCreatedAt, expectedMaxHeight)) return Result.success();
                    if (!OfflineDownloadPlan.hasEnoughSpace(total, done, OfflinePrefs.freeBytes(context))) {
                        return fail(store, meta, context.getString(R.string.mobile_offline_no_space), expectedCreatedAt, expectedMaxHeight);
                    }
                }
                long written = append(resp, part);
                if (written <= 0) return retryOrFail(store, meta, "empty chunk", expectedCreatedAt, expectedMaxHeight);
                done += written;
                if (code == 200) {
                    // Server returned the full stream in a single 200 response (no Range chunking).
                    total = done;
                    if (audio) meta.audioBytes = total; else meta.videoBytes = total;
                    meta.totalBytes = sum(meta);
                    if (!store.putIfExistsAndMatches(meta, expectedCreatedAt, expectedMaxHeight)) return Result.success();
                    break;
                }
            } finally {
                resp.close();
            }

            long now = System.currentTimeMillis();
            if (now - lastNotify > 1000) {
                lastNotify = now;
                updateForegroundSafe(context, meta,
                        OfflineDownloadPlan.percent(store.bytesOnDisk(videoId), meta.totalBytes));
            }
        }
        if (isSuperseded(videoId)) return stopped(store, meta, expectedCreatedAt, expectedMaxHeight);
        if (!part.renameTo(finished)) return retryOrFail(store, meta, "rename failed", expectedCreatedAt, expectedMaxHeight);
        return null;
    }

    private static void applyResolved(Context context, OfflineStore store, SavedVideo meta, OfflineSource source) {
        if (source.title != null && !source.title.isEmpty()) meta.title = source.title;
        if (source.author != null && !source.author.isEmpty()) meta.author = source.author;
        if (source.durationSec > 0) meta.durationSec = source.durationSec;

        // A different stream than the one already on disk: drop those bytes and start it over.
        OfflineStream v = source.video;
        if (v == null || !OfflineDownloadPlan.sameStream(meta.itag, meta.videoBytes, v.itag, v.contentLength)) {
            store.videoFile(meta.videoId).delete();
            store.partFile(meta.videoId).delete();
        }
        OfflineStream a = source.audio;
        if (a == null || !OfflineDownloadPlan.sameStream(meta.audioItag, meta.audioBytes, a.itag, a.contentLength)) {
            store.audioFile(meta.videoId).delete();
            store.audioPartFile(meta.videoId).delete();
        }
        meta.itag = v != null ? v.itag : 0;
        meta.videoBytes = v != null ? v.contentLength : -1;
        meta.audioItag = a != null ? a.itag : 0;
        meta.audioBytes = a != null ? a.contentLength : -1;
        meta.totalBytes = sum(meta);
        meta.qualityLabel = v != null ? OfflineSelector.lines(v) + "p" : context.getString(R.string.mobile_offline_audio_only);
    }

    /** Total expected size, or -1 while any wanted stream's size is unknown. */
    private static long sum(SavedVideo meta) {
        if ((meta.itag != 0 && meta.videoBytes <= 0) || (meta.audioItag != 0 && meta.audioBytes <= 0)) return -1;
        return Math.max(0, meta.videoBytes) + Math.max(0, meta.audioBytes);
    }

    private static String reasonFor(Context c, OfflinePlayerResponse.Saveability s) {
        return c.getString(s == OfflinePlayerResponse.Saveability.LIVE
                ? R.string.mobile_offline_cant_live : R.string.mobile_offline_cant_generic);
    }

    private static long append(Response resp, File part) throws IOException {
        if (resp.body() == null) return 0;
        InputStream in = resp.body().byteStream();
        RandomAccessFile raf = new RandomAccessFile(part, "rw");
        try {
            raf.seek(raf.length());
            byte[] buf = new byte[32 * 1024];
            long n = 0;
            int r;
            while ((r = in.read(buf)) > 0) {
                raf.write(buf, 0, r);
                n += r;
            }
            return n;
        } finally {
            raf.close();
        }
    }

    private static void fetchThumbnail(OkHttpClient client, OfflineStore store, String videoId, String url) {
        if (url == null || !url.startsWith("https://") || store.thumbFile(videoId).exists()) return;
        File thumb = store.thumbFile(videoId);
        try {
            Response resp = client.newCall(new Request.Builder().url(url).build()).execute();
            try {
                if (resp.isSuccessful() && resp.body() != null) {
                    long contentLen = resp.body().contentLength();
                    if (contentLen > MAX_THUMBNAIL_BYTES) {
                        return;
                    }
                    InputStream in = resp.body().byteStream();
                    FileOutputStream out = new FileOutputStream(thumb);
                    boolean ok = true;
                    try {
                        byte[] buf = new byte[8192];
                        int total = 0;
                        int r;
                        while ((r = in.read(buf)) > 0) {
                            total += r;
                            if (total > MAX_THUMBNAIL_BYTES) {
                                ok = false;
                                break;
                            }
                            out.write(buf, 0, r);
                        }
                    } finally {
                        out.close();
                    }
                    if (!ok) {
                        //noinspection ResultOfMethodCallIgnored
                        thumb.delete();
                    }
                }
            } finally {
                resp.close();
            }
        } catch (Exception ignored) {
            // a missing thumbnail is cosmetic
            if (thumb.exists() && thumb.length() == 0) {
                //noinspection ResultOfMethodCallIgnored
                thumb.delete();
            }
        }
    }

    private boolean setStateIfActive(OfflineStore store, SavedVideo meta, String state, String reason,
                                     long expectedCreatedAt, int expectedMaxHeight) {
        meta.state = state;
        meta.reason = reason;
        try {
            return store.putIfExistsAndMatches(meta, expectedCreatedAt, expectedMaxHeight);
        } catch (IOException e) {
            Log.e(TAG, "meta write failed: %s", e.getMessage());
            return false;
        }
    }

    private Result fail(OfflineStore store, SavedVideo meta, String reason,
                        long expectedCreatedAt, int expectedMaxHeight) {
        setStateIfActive(store, meta, SavedVideo.FAILED, reason, expectedCreatedAt, expectedMaxHeight);
        return Result.failure();
    }

    private Result retryOrFail(OfflineStore store, SavedVideo meta, String reason,
                               long expectedCreatedAt, int expectedMaxHeight) {
        if (OfflineDownloadPlan.shouldGiveUp(getRunAttemptCount() + 1)) {
            return fail(store, meta, reason, expectedCreatedAt, expectedMaxHeight);
        }
        if (!setStateIfActive(store, meta, SavedVideo.QUEUED, null, expectedCreatedAt, expectedMaxHeight)) {
            return Result.success();
        }
        return Result.retry();
    }

    /** Stopped by constraints (network lost) or cancel: leave the part file, show as waiting only if still owner. */
    private Result stopped(OfflineStore store, SavedVideo meta, long expectedCreatedAt, int expectedMaxHeight) {
        if (!getId().equals(sActiveWorkerIds.get(meta.videoId))) {
            // Superseded by pause/delete/quality-change or a newer worker: do not overwrite state.
            return Result.success();
        }
        SavedVideo current = store.get(meta.videoId);
        if (current != null && SavedVideo.DOWNLOADING.equals(current.state)
                && current.createdAt == expectedCreatedAt && current.maxHeight == expectedMaxHeight) {
            setStateIfActive(store, current, SavedVideo.QUEUED, null, expectedCreatedAt, expectedMaxHeight);
        }
        return Result.retry();
    }

    private void updateForegroundSafe(Context context, SavedVideo meta, int percent) {
        try {
            setForegroundAsync(foreground(context, meta, percent));
        } catch (RuntimeException e) {
            Log.d(TAG, "Foreground update skipped: %s", e.getMessage());
        }
    }

    // ----- notifications -----

    static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                        context.getString(R.string.mobile_offline_channel), NotificationManager.IMPORTANCE_LOW));
            }
        }
    }

    private ForegroundInfo foreground(Context context, SavedVideo meta, int percent) {
        ensureChannel(context);
        Notification n = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_small)
                .setContentTitle(context.getString(R.string.mobile_offline_saving))
                .setContentText(meta.title != null ? meta.title : meta.videoId)
                .setProgress(100, percent, percent == 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(0, context.getString(R.string.mobile_offline_cancel),
                        OfflineCancelReceiver.createPendingIntent(context, meta.videoId))
                .build();
        int notificationId = NOTIFICATION_ID_BASE + Math.abs(meta.videoId.hashCode() % 1000);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new ForegroundInfo(notificationId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        }
        return new ForegroundInfo(notificationId, n);
    }

    private static void notifyDone(Context context, SavedVideo meta) {
        ensureChannel(context);
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        Notification n = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_small)
                .setContentTitle(context.getString(R.string.mobile_offline_saved))
                .setContentText(meta.title != null ? meta.title : meta.videoId)
                .setAutoCancel(true)
                .build();
        nm.notify(NOTIFICATION_ID_BASE + 1000 + Math.abs(meta.videoId.hashCode() % 1000), n);
    }
}
