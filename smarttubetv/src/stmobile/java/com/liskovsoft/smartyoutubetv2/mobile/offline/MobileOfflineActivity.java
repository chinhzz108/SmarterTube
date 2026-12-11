package com.liskovsoft.smartyoutubetv2.mobile.offline;

import android.app.Dialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.RequestOptions;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.SystemBarInsets;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** "Saved videos": the offline library, with live progress for downloads in flight. */
public class MobileOfflineActivity extends AppCompatActivity {
    private static final long REFRESH_MS = 1000;

    private static final class RowItem {
        final SavedVideo video;
        final long bytesOnDisk;
        final File thumbFile;

        RowItem(SavedVideo video, long bytesOnDisk, File thumbFile) {
            this.video = video;
            this.bytesOnDisk = bytesOnDisk;
            this.thumbFile = thumbFile;
        }
    }

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mIo = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OfflineUiIo");
        t.setDaemon(true);
        return t;
    });
    private final List<RowItem> mItems = new ArrayList<>();
    private RequestOptions mThumbOpts;
    private OfflineStore mStore;
    private RowAdapter mAdapter;
    private TextView mUsage;
    private View mEmpty;
    private boolean mResumed;
    private boolean mRefreshQueued;
    @Nullable
    private Dialog mActiveDialog;

    private final Runnable mRefresh = this::refreshAsync;

    private boolean runIo(Runnable task) {
        if (mIo.isShutdown()) {
            return false;
        }
        try {
            mIo.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    private void dismissActiveDialog() {
        Dialog d = mActiveDialog;
        mActiveDialog = null;
        if (d != null && d.isShowing()) {
            try {
                d.dismiss();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.mobile_offline_activity);
        SystemBarInsets.apply(this);
        float d = getResources().getDisplayMetrics().density;
        mThumbOpts = new RequestOptions()
                .format(DecodeFormat.PREFER_RGB_565)
                .override(Math.round(160f * d), Math.round(90f * d))
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .dontAnimate();
        mStore = OfflinePrefs.store(this);

        mUsage = findViewById(R.id.offline_usage);
        mEmpty = findViewById(R.id.offline_empty);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_delete_all).setOnClickListener(v -> confirmDeleteAll());

        CheckBox wifi = findViewById(R.id.offline_wifi_only);
        wifi.setChecked(OfflinePrefs.isWifiOnly(this));
        wifi.setOnCheckedChangeListener((b, checked) -> {
            OfflinePrefs.setWifiOnly(this, checked);
            runIo(() -> OfflineDownloads.reapplyWifiConstraint(getApplicationContext()));
        });

        RecyclerView list = findViewById(R.id.offline_list);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setItemAnimator(null);
        mAdapter = new RowAdapter();
        list.setAdapter(mAdapter);
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        refreshAsync();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mResumed = false;
        mHandler.removeCallbacks(mRefresh);
    }

    @Override
    protected void onDestroy() {
        dismissActiveDialog();
        super.onDestroy();
        mHandler.removeCallbacksAndMessages(null);
        mIo.shutdownNow();
    }

    private void refreshAsync() {
        if (mRefreshQueued || isFinishing() || isDestroyed()) {
            return;
        }
        mRefreshQueued = true;
        boolean queued = runIo(() -> {
            boolean posted = false;
            try {
                OfflineStore.LibrarySnapshot snap = mStore.scanLibrary();
                List<SavedVideo> fresh = snap.items;
                List<RowItem> rows = new ArrayList<>(fresh.size());
                boolean hasActive = false;
                for (int i = 0; i < fresh.size(); i++) {
                    SavedVideo v = fresh.get(i);
                    long onDisk = snap.bytesOnDisk[i];
                    File thumb = snap.hasThumb[i] ? mStore.thumbFile(v.videoId) : null;
                    rows.add(new RowItem(v, onDisk, thumb));
                    if (SavedVideo.QUEUED.equals(v.state) || SavedVideo.DOWNLOADING.equals(v.state)) {
                        hasActive = true;
                    }
                }
                long used = snap.totalUsedBytes;
                long free = OfflinePrefs.freeBytes(getApplicationContext());
                final boolean keepPolling = hasActive;
                posted = mHandler.post(() -> {
                    mRefreshQueued = false;
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    mItems.clear();
                    mItems.addAll(rows);
                    mAdapter.notifyDataSetChanged();
                    mEmpty.setVisibility(mItems.isEmpty() ? View.VISIBLE : View.GONE);
                    mUsage.setText(getString(R.string.mobile_offline_usage,
                            OfflineFormat.bytes(used),
                            OfflineFormat.bytes(free)));
                    mHandler.removeCallbacks(mRefresh);
                    if (mResumed && keepPolling) {
                        mHandler.postDelayed(mRefresh, REFRESH_MS);
                    }
                });
            } catch (Throwable ignored) {
                // Keep UI alive; reset flag below so polling never jams permanently.
            } finally {
                if (!posted) {
                    mHandler.post(() -> mRefreshQueued = false);
                }
            }
        });
        if (!queued) {
            mRefreshQueued = false;
        }
    }

    private void onRowClick(SavedVideo v) {
        if (v.isDone()) {
            Intent intent = new Intent(this, MobileOfflinePlayerActivity.class);
            intent.putExtra(MobileOfflinePlayerActivity.EXTRA_VIDEO_ID, v.videoId);
            startActivity(intent);
            return;
        }
        final String id = v.videoId;
        final boolean shouldResume = SavedVideo.PAUSED.equals(v.state) || SavedVideo.FAILED.equals(v.state);
        runIo(() -> {
            if (shouldResume) {
                OfflineDownloads.resume(getApplicationContext(), id);
            } else {
                OfflineDownloads.pause(getApplicationContext(), id);
            }
            mHandler.post(this::refreshAsync);
        });
    }

    private void confirmDelete(SavedVideo v) {
        if (isFinishing() || isDestroyed()) return;
        dismissActiveDialog();
        mActiveDialog = OfflineDialogs.builder(this)
                .setMessage(getString(R.string.mobile_offline_delete_one, v.title != null ? v.title : v.videoId))
                .setPositiveButton(R.string.mobile_offline_delete, (d, w) -> runIo(() -> {
                    OfflineDownloads.delete(getApplicationContext(), v.videoId);
                    mHandler.post(this::refreshAsync);
                }))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void confirmDeleteAll() {
        if (mItems.isEmpty() || isFinishing() || isDestroyed()) return;
        dismissActiveDialog();
        mActiveDialog = OfflineDialogs.builder(this)
                .setMessage(R.string.mobile_offline_delete_all_confirm)
                .setPositiveButton(R.string.mobile_offline_delete, (d, w) -> runIo(() -> {
                    OfflineDownloads.deleteAll(getApplicationContext());
                    mHandler.post(this::refreshAsync);
                }))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String statusText(SavedVideo v, long onDisk) {
        switch (v.state) {
            case SavedVideo.DONE: {
                StringBuilder sb = new StringBuilder();
                if (v.qualityLabel != null) sb.append(v.qualityLabel).append(" · ");
                sb.append(OfflineFormat.bytes(v.totalBytes > 0 ? v.totalBytes : onDisk));
                String dur = OfflineFormat.duration(v.durationSec);
                if (!dur.isEmpty()) sb.append(" · ").append(dur);
                return sb.toString();
            }
            case SavedVideo.DOWNLOADING:
                return getString(R.string.mobile_offline_status_saving, OfflineDownloadPlan.percent(onDisk, v.totalBytes),
                        OfflineFormat.bytes(onDisk), OfflineFormat.bytes(v.totalBytes));
            case SavedVideo.PAUSED:
                return getString(R.string.mobile_offline_status_paused, OfflineFormat.bytes(onDisk));
            case SavedVideo.FAILED:
                return getString(R.string.mobile_offline_status_failed, v.reason != null ? v.reason : "");
            default:
                return getString(R.string.mobile_offline_status_waiting);
        }
    }

    private final class RowAdapter extends RecyclerView.Adapter<RowAdapter.Holder> {
        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext()).inflate(R.layout.mobile_offline_row, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            RowItem row = mItems.get(position);
            SavedVideo v = row.video;
            h.title.setText(v.title != null ? v.title : v.videoId);
            h.status.setText(statusText(v, row.bytesOnDisk));
            boolean inFlight = SavedVideo.DOWNLOADING.equals(v.state);
            h.progress.setVisibility(inFlight ? View.VISIBLE : View.GONE);
            if (inFlight) h.progress.setProgress(OfflineDownloadPlan.percent(row.bytesOnDisk, v.totalBytes));

            if (!isFinishing() && !isDestroyed()) {
                if (row.thumbFile != null) {
                    Glide.with(MobileOfflineActivity.this)
                            .load(row.thumbFile)
                            .apply(mThumbOpts)
                            .into(h.thumb);
                } else {
                    Glide.with(MobileOfflineActivity.this).clear(h.thumb);
                    h.thumb.setImageDrawable(null);
                }
            }

            h.itemView.setOnClickListener(x -> onRowClick(v));
            h.itemView.setOnLongClickListener(x -> {
                confirmDelete(v);
                return true;
            });
        }

        @Override
        public void onViewRecycled(@NonNull Holder h) {
            super.onViewRecycled(h);
            if (!isFinishing() && !isDestroyed()) {
                Glide.with(MobileOfflineActivity.this).clear(h.thumb);
            }
            h.thumb.setImageDrawable(null);
        }

        @Override
        public int getItemCount() {
            return mItems.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            final ImageView thumb;
            final TextView title;
            final TextView status;
            final ProgressBar progress;

            Holder(View itemView) {
                super(itemView);
                thumb = itemView.findViewById(R.id.offline_thumb);
                title = itemView.findViewById(R.id.offline_title);
                status = itemView.findViewById(R.id.offline_status);
                progress = itemView.findViewById(R.id.offline_progress);
            }
        }
    }
}
