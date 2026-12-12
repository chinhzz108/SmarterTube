package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.liskovsoft.mediaserviceinterfaces.ContentService;
import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.sharedutils.rx.RxHelper;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.BrowseSection;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.RustFeedCache;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

import io.reactivex.Observable;
import io.reactivex.disposables.Disposable;

/**
 * Quiet background prefetcher that pre-warms neighboring sections (Subscriptions, History,
 * Music, News, Gaming) into L1 {@link SectionMemoryCache} and L2 {@link RustFeedCache} one at a
 * time after Home finishes loading — so even the first tap on another section opens in 0–2ms.
 */
final class SectionPrefetcher {
    private static final String TAG = "TubeTubePrefetch";
    private static final long INITIAL_DELAY_MS = 1_400L;
    private static final long STEP_DELAY_MS = 550L;
    private static final long TIMEOUT_SEC = 8L;

    private final SectionMemoryCache mMemoryCache;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Queue<BrowseSection> mQueue = new ArrayDeque<>();
    private Disposable mCurrentDisposable;
    private boolean mStartedForAccount;
    private String mActiveAccountTag;
    private Context mAppContext;
    private boolean mHideShorts;

    SectionPrefetcher(SectionMemoryCache memoryCache) {
        mMemoryCache = memoryCache;
    }

    void scheduleIfNeeded(Context context, String accountTag, boolean signedIn,
                          boolean hideShorts, List<BrowseSection> availableSections,
                          int currentSectionId) {
        if (context == null || availableSections == null || availableSections.isEmpty()) {
            return;
        }
        if (mStartedForAccount && accountTag != null && accountTag.equals(mActiveAccountTag)) {
            return;
        }
        cancel();
        mAppContext = context.getApplicationContext();
        mActiveAccountTag = accountTag;
        mHideShorts = hideShorts;
        mStartedForAccount = true;

        int[] priorityIds = signedIn
                ? new int[]{
                        MediaGroup.TYPE_SUBSCRIPTIONS,
                        MediaGroup.TYPE_HISTORY,
                        MediaGroup.TYPE_MUSIC,
                        MediaGroup.TYPE_NEWS,
                        MediaGroup.TYPE_GAMING
                }
                : new int[]{
                        MediaGroup.TYPE_MUSIC,
                        MediaGroup.TYPE_NEWS,
                        MediaGroup.TYPE_GAMING
                };

        long now = System.currentTimeMillis();
        for (int id : priorityIds) {
            if (id == currentSectionId) {
                continue;
            }
            if (mMemoryCache.getFresh(accountTag, id, now) != null) {
                continue;
            }
            BrowseSection found = findSection(availableSections, id);
            if (found != null) {
                mQueue.add(found);
            }
        }
        if (!mQueue.isEmpty()) {
            mHandler.postDelayed(mStepRunnable, INITIAL_DELAY_MS);
        }
    }

    void cancel() {
        mHandler.removeCallbacks(mStepRunnable);
        mQueue.clear();
        if (mCurrentDisposable != null && !mCurrentDisposable.isDisposed()) {
            mCurrentDisposable.dispose();
        }
        mCurrentDisposable = null;
    }

    void resetForAccountChange() {
        cancel();
        mStartedForAccount = false;
        mActiveAccountTag = null;
    }

    private final Runnable mStepRunnable = this::runNext;

    private void runNext() {
        if (mQueue.isEmpty() || mAppContext == null) {
            return;
        }
        BrowseSection section = mQueue.poll();
        if (section == null) {
            return;
        }
        final int sectionId = section.getId();
        final String accountTag = mActiveAccountTag;
        if (mMemoryCache.getFresh(accountTag, sectionId, System.currentTimeMillis()) != null) {
            scheduleNext();
            return;
        }
        ContentService content = YouTubeServiceManager.instance().getContentService();
        if (content == null) {
            return;
        }

        if (section.getType() == BrowseSection.TYPE_ROW) {
            Observable<List<MediaGroup>> rowObs = rowObservableFor(content, sectionId);
            if (rowObs == null) {
                scheduleNext();
                return;
            }
            mCurrentDisposable = RxHelper.execute(
                    rowObs.take(1).timeout(TIMEOUT_SEC, TimeUnit.SECONDS),
                    mediaGroups -> {
                        if (accountTag == null || !accountTag.equals(mActiveAccountTag)) {
                            return;
                        }
                        if (mediaGroups != null && !mediaGroups.isEmpty()) {
                            List<VideoGroup> shelves = new ArrayList<>();
                            int idx = 0;
                            for (MediaGroup mg : mediaGroups) {
                                if (mg == null || mg.isEmpty()) continue;
                                VideoGroup vg = VideoGroup.from(mg, section, idx++);
                                if (mHideShorts && vg.isShorts()) continue;
                                shelves.add(vg);
                            }
                            if (!shelves.isEmpty()
                                    && mMemoryCache.getFresh(accountTag, sectionId, System.currentTimeMillis()) == null) {
                                long fp = TubeTubeRustBridge.feedFingerprintGroups(shelves);
                                // Single-compress unified write straight to Rust off-heap SectionArena + .ttfc
                                // without polluting Java L1 heap with unvisited prefetched tabs.
                                mMemoryCache.putRowsOffHeapAndDisk(
                                        mAppContext, accountTag, sectionId,
                                        "sec_" + sectionId + "_" + accountTag,
                                        shelves, fp, System.currentTimeMillis());
                                Log.i(TAG, "Prefetched ROW section=" + sectionId + " shelves=" + shelves.size());
                            }
                        }
                        scheduleNext();
                    },
                    err -> scheduleNext());
        } else {
            Observable<MediaGroup> gridObs = gridObservableFor(content, sectionId);
            if (gridObs == null) {
                scheduleNext();
                return;
            }
            mCurrentDisposable = RxHelper.execute(
                    gridObs.take(1).timeout(TIMEOUT_SEC, TimeUnit.SECONDS),
                    mediaGroup -> {
                        if (accountTag == null || !accountTag.equals(mActiveAccountTag)) {
                            return;
                        }
                        if (mediaGroup != null && !mediaGroup.isEmpty()) {
                            VideoGroup base = VideoGroup.from(section);
                            VideoGroup vg = VideoGroup.from(base, mediaGroup);
                            List<Video> raw = vg.getVideos();
                            if (raw != null && !raw.isEmpty()) {
                                List<Video> clean = TubeTubeRustBridge.filterAndDedupVideos(raw, mHideShorts);
                                if (!clean.isEmpty()
                                        && mMemoryCache.getFresh(accountTag, sectionId, System.currentTimeMillis()) == null) {
                                    long fp = TubeTubeRustBridge.feedFingerprintVideos(clean);
                                    mMemoryCache.putGridOffHeapAndDisk(
                                            mAppContext, accountTag, sectionId,
                                            "sec_" + sectionId + "_" + accountTag,
                                            clean, fp, System.currentTimeMillis());
                                    Log.i(TAG, "Prefetched GRID section=" + sectionId + " videos=" + clean.size());
                                }
                            }
                        }
                        scheduleNext();
                    },
                    err -> scheduleNext());
        }
    }

    private void scheduleNext() {
        if (!mQueue.isEmpty()) {
            mHandler.postDelayed(mStepRunnable, STEP_DELAY_MS);
        }
    }

    private static BrowseSection findSection(List<BrowseSection> list, int id) {
        for (BrowseSection s : list) {
            if (s != null && s.getId() == id) {
                return s;
            }
        }
        return null;
    }

    private static Observable<List<MediaGroup>> rowObservableFor(ContentService content, int sectionId) {
        switch (sectionId) {
            case MediaGroup.TYPE_HOME:
                return content.getHomeObserve();
            case MediaGroup.TYPE_MUSIC:
                return content.getMusicObserve();
            case MediaGroup.TYPE_NEWS:
                return content.getNewsObserve();
            case MediaGroup.TYPE_GAMING:
                return content.getGamingObserve();
            case MediaGroup.TYPE_SPORTS:
                return content.getSportsObserve();
            case MediaGroup.TYPE_LIVE:
                return content.getLiveObserve();
            default:
                return null;
        }
    }

    private static Observable<MediaGroup> gridObservableFor(ContentService content, int sectionId) {
        switch (sectionId) {
            case MediaGroup.TYPE_SUBSCRIPTIONS:
                return content.getSubscriptionsObserve();
            case MediaGroup.TYPE_HISTORY:
                return content.getHistoryObserve();
            default:
                return null;
        }
    }
}
