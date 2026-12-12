package com.liskovsoft.smartyoutubetv2.mobile.offline;

import android.app.Activity;
import android.content.Context;
import android.widget.Toast;

import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import com.liskovsoft.smartyoutubetv2.tv.R;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Entry points: start / pause / resume / cancel a save, and the "Save offline" user action. */
public final class OfflineDownloads {
    private OfflineDownloads() {}

    private static String workName(String videoId) {
        return "offline_" + videoId;
    }

    /** Enqueue (or re-enqueue) the download. The constraint follows the Wi-Fi-only setting. */
    public static void enqueue(Context context, String videoId) {
        enqueue(context, videoId, ExistingWorkPolicy.KEEP);
    }

    private static void enqueue(Context context, String videoId, ExistingWorkPolicy policy) {
        Context app = context.getApplicationContext();
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(OfflinePrefs.isWifiOnly(app) ? NetworkType.UNMETERED : NetworkType.CONNECTED)
                .build();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(OfflineDownloadWorker.class)
                .setConstraints(constraints)
                .setInputData(new Data.Builder().putString(OfflineDownloadWorker.KEY_VIDEO_ID, videoId).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build();
        WorkManager.getInstance(app).enqueueUniqueWork(workName(videoId), policy, request);
    }

    /** Re-applies the current Wi-Fi-only WorkManager constraint to already-queued/active downloads. */
    public static void reapplyWifiConstraint(Context context) {
        OfflineStore store = OfflinePrefs.store(context);
        for (SavedVideo v : store.list()) {
            if (SavedVideo.QUEUED.equals(v.state) || SavedVideo.DOWNLOADING.equals(v.state)) {
                enqueue(context, v.videoId, ExistingWorkPolicy.REPLACE);
            }
        }
    }

    /** Stop the transfer but keep the partial file; the library shows it as Paused. */
    public static void pause(Context context, String videoId) {
        OfflineDownloadWorker.invalidateActiveWorker(videoId);
        OfflineStore store = OfflinePrefs.store(context);
        try {
            store.updateStateIfNotDone(videoId, SavedVideo.PAUSED, null);
        } catch (IOException ignored) {
            // worker will still stop
        }
        WorkManager.getInstance(context.getApplicationContext()).cancelUniqueWork(workName(videoId));
    }

    public static void resume(Context context, String videoId) {
        OfflineDownloadWorker.invalidateActiveWorker(videoId);
        OfflineStore store = OfflinePrefs.store(context);
        try {
            if (!store.updateStateIfNotDone(videoId, SavedVideo.QUEUED, null)) {
                return;
            }
        } catch (IOException ignored) {
            return;
        }
        WorkManager.getInstance(context.getApplicationContext()).cancelUniqueWork(workName(videoId));
        enqueue(context, videoId, ExistingWorkPolicy.REPLACE);
    }

    /** Cancel any running transfer and delete everything saved for the video. */
    public static void delete(Context context, String videoId) {
        OfflineDownloadWorker.invalidateActiveWorker(videoId);
        WorkManager.getInstance(context.getApplicationContext()).cancelUniqueWork(workName(videoId));
        OfflinePrefs.store(context).delete(videoId);
    }

    public static void deleteAll(Context context) {
        OfflineStore store = OfflinePrefs.store(context);
        for (SavedVideo v : store.list()) {
            OfflineDownloadWorker.invalidateActiveWorker(v.videoId);
            WorkManager.getInstance(context.getApplicationContext()).cancelUniqueWork(workName(v.videoId));
        }
        store.deleteAll();
    }

    /**
     * The "Save offline" action. Shows the one-time notice first. Saveability itself is decided by
     * the worker from a fresh lookup; a refusal shows in the library with its reason.
     */
    public static void saveWithNotice(final Activity activity, final String videoId, final String title,
                                      final String author) {
        if (!OfflineStore.isValidVideoId(videoId) || !OfflineSupport.isSupported()) {
            return;
        }
        if (!OfflinePrefs.isNoticeShown(activity)) {
            OfflineDialogs.builder(activity)
                    .setTitle(R.string.mobile_offline_notice_title)
                    .setMessage(R.string.mobile_offline_notice_message)
                    .setPositiveButton(R.string.mobile_offline_notice_save, (d, w) -> {
                        OfflinePrefs.setNoticeShown(activity);
                        chooseQuality(activity, videoId, title, author);
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        } else {
            chooseQuality(activity, videoId, title, author);
        }
    }

    static final int[] QUALITIES = {1080, 720, 480, 360, OfflineSelector.AUDIO_ONLY};

    private static void chooseQuality(final Activity activity, final String videoId, final String title,
                                      final String author) {
        SavedVideo existing = OfflinePrefs.store(activity).get(videoId);
        if (existing != null && existing.isDone()) {
            Toast.makeText(activity, R.string.mobile_offline_already, Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence[] labels = new CharSequence[QUALITIES.length];
        int checked = 1;
        for (int i = 0; i < QUALITIES.length; i++) {
            labels[i] = QUALITIES[i] == OfflineSelector.AUDIO_ONLY
                    ? activity.getString(R.string.mobile_offline_audio_only) : QUALITIES[i] + "p";
            if (QUALITIES[i] == OfflinePrefs.quality(activity)) checked = i;
        }
        OfflineDialogs.builder(activity)
                .setTitle(R.string.mobile_offline_quality_title)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    d.dismiss();
                    OfflinePrefs.setQuality(activity, QUALITIES[which]);
                    start(activity, videoId, title, author, QUALITIES[which]);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void start(Context context, String videoId, String title, String author, int maxHeight) {
        OfflineStore store = OfflinePrefs.store(context);
        SavedVideo existing = store.get(videoId);
        if (existing != null && existing.isDone()) {
            Toast.makeText(context, R.string.mobile_offline_already, Toast.LENGTH_SHORT).show();
            return;
        }
        // An unfinished save in another quality starts over with a strictly newer generation stamp.
        long prevCreatedAt = existing != null ? existing.createdAt : 0L;
        if (existing != null && existing.maxHeight != maxHeight) {
            delete(context, videoId);
            existing = null;
        }
        OfflineDownloadWorker.invalidateActiveWorker(videoId);
        SavedVideo v = existing != null ? existing : new SavedVideo();
        v.maxHeight = maxHeight;
        v.videoId = videoId;
        if (title != null) v.title = title;
        if (author != null) v.author = author;
        if (v.createdAt == 0) {
            v.createdAt = Math.max(System.currentTimeMillis(), prevCreatedAt + 1L);
        }
        v.state = SavedVideo.QUEUED;
        v.reason = null;
        try {
            store.put(v);
        } catch (IOException e) {
            Toast.makeText(context, R.string.mobile_offline_cant_generic, Toast.LENGTH_LONG).show();
            return;
        }
        WorkManager.getInstance(context.getApplicationContext()).cancelUniqueWork(workName(videoId));
        enqueue(context, videoId);
        Toast.makeText(context, OfflinePrefs.isWifiOnly(context)
                ? R.string.mobile_offline_started_wifi : R.string.mobile_offline_started, Toast.LENGTH_LONG).show();
    }
}
