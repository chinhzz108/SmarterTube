package com.liskovsoft.smartyoutubetv2.mobile.offline;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Handles the "Cancel" action button on the foreground offline download notification by invoking
 * {@link OfflineDownloads#pause(Context, String)} so the download cleanly transitions to
 * {@link SavedVideo#PAUSED} instead of wedging in {@link SavedVideo#QUEUED} forever.
 */
public final class OfflineCancelReceiver extends BroadcastReceiver {
    static final String ACTION_CANCEL = "com.liskovsoft.smartyoutubetv2.mobile.offline.ACTION_CANCEL";
    static final String EXTRA_VIDEO_ID = "video_id";

    static PendingIntent createPendingIntent(Context context, String videoId) {
        Intent intent = new Intent(context, OfflineCancelReceiver.class)
                .setAction(ACTION_CANCEL)
                .putExtra(EXTRA_VIDEO_ID, videoId);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        int requestCode = Math.abs(videoId.hashCode());
        return PendingIntent.getBroadcast(context.getApplicationContext(), requestCode, intent, flags);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || !ACTION_CANCEL.equals(intent.getAction())) {
            return;
        }
        String videoId = intent.getStringExtra(EXTRA_VIDEO_ID);
        if (OfflineStore.isValidVideoId(videoId)) {
            OfflineDownloads.pause(context.getApplicationContext(), videoId);
        }
    }
}
