package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.util.Log;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import com.bumptech.glide.Glide;
import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.mediaserviceinterfaces.oauth.Account;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.BrowseSection;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.SettingsGroup;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;
import com.liskovsoft.smartyoutubetv2.common.app.models.errors.CategoryEmptyError;
import com.liskovsoft.smartyoutubetv2.common.app.models.errors.ErrorFragmentData;
import com.liskovsoft.smartyoutubetv2.common.app.models.errors.SignInError;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.BrowsePresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.SearchPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.SignInPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.dialogs.AccountSelectionPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.settings.AccountSettingsPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.views.BrowseView;
import com.liskovsoft.smartyoutubetv2.common.misc.MediaServiceManager;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.RustFeedCache;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;
import com.liskovsoft.smartyoutubetv2.mobile.notifications.NotificationLiveRefresher;
import com.liskovsoft.smartyoutubetv2.mobile.offline.MobileOfflineActivity;
import com.liskovsoft.smartyoutubetv2.mobile.offline.OfflineSupport;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.KakashiMotion;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.SwipeInterceptLinearLayout;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileNotificationPrefs;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileShortsPrefs;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * Kakashi Edition native phone Home screen (Sidebar-free!).
 * Implements {@link BrowseView} driven by upstream {@link BrowsePresenter} unchanged.
 * Navigation lives in two ergonomic touch surfaces:
 * 1. Bottom Navigation Bar (Home / Shorts / Subscriptions / Playlists / Settings), swipeable horizontally.
 * 2. Scrollable Quick-Section Pill Strip below the top bar for all additional feeds (History,
 *    Notifications, Trending, Music, Gaming, Queue, etc.) — zero sidebar clutter!
 */
public class MobileBrowseFragment extends Fragment implements BrowseView, MediaServiceManager.AccountChangeListener {
    private static final int[] BOTTOM_NAV_SECTION_IDS = {
            MediaGroup.TYPE_HOME,
            MediaGroup.TYPE_HISTORY,
            MediaGroup.TYPE_SUBSCRIPTIONS,
            MediaGroup.TYPE_USER_PLAYLISTS,
            MediaGroup.TYPE_SETTINGS
    };

    private BrowsePresenter mPresenter;
    private SwipeRefreshLayout mSwipeRefresh;
    private RecyclerView mContentList;
    private ProgressBar mProgressBar;
    private TextView mEmptyMessage;
    private View mEmptyContainer;
    private Button mEmptyButton;
    private TextView mToolbarTitle;
    private ImageView mAccountView;
    private View mNotificationsBadge;
    private HorizontalScrollView mSectionStrip;
    private LinearLayout mSectionPillsContainer;

    private final List<BrowseSection> mSections = new ArrayList<>();
    private final List<TextView> mPillViews = new ArrayList<>();
    private final List<Integer> mPillSectionIds = new ArrayList<>();
    private final SectionMemoryCache mMemoryCache = new SectionMemoryCache();
    private final SectionPrefetcher mPrefetcher = new SectionPrefetcher(mMemoryCache);
    private final RecyclerView.RecycledViewPool mShelfCardPool = new RecyclerView.RecycledViewPool();
    private final RecyclerView.RecycledViewPool mShelfOuterPool = new RecyclerView.RecycledViewPool();
    private final RecyclerView.RecycledViewPool mGridCardPool = new RecyclerView.RecycledViewPool();
    private final RecyclerView.RecycledViewPool mSettingsPool = new RecyclerView.RecycledViewPool();
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private final List<VideoGroup> mLiveShelvesForCache = new ArrayList<>();
    private List<Video> mLiveGridForCache;
    private int mPendingShelvesCacheSectionId = -1;
    private String mPendingShelvesCacheAccountTag;
    private int mPendingGridCacheSectionId = -1;
    private String mPendingGridCacheAccountTag;
    private String mLastAccountTag;
    private final Handler mCacheHandler = new Handler(Looper.getMainLooper());
    private boolean mShowingCachedSnapshot;
    private boolean mAwaitingLiveSwrSwap;
    private int mSwrRowReplaceIndex;
    private int mCachedSnapshotSectionId = -1;
    private long mCachedSnapshotFingerprint;
    private int mPresenterSyncedSectionId = -1;
    private boolean mPaginationInFlight;
    /** Strong ref so GC never clears WeakReference<VideoGroup> on grid items and breaks infinite scroll. */
    private VideoGroup mCurrentGridGroup;
    private VideoCardAdapter mGridAdapter;
    private ShelfAdapter mShelfAdapter;
    private SettingsItemAdapter mSettingsAdapter;
    private boolean mProgressShowing;
    private boolean mSwipeRefreshing;
    private boolean mSectionSelected;
    private int mGridCardWidth;
    private int mGridSpan;
    private int mShelfCardWidth;
    private int mCurrentSectionId = -1;
    private int mPendingPlayerSectionId = -1;
    private String mLastSeenPlayedKey;
    private boolean mHistoryInvalidatedWhileActive;
    /** Guards automatic signed-out Home fallback to a public feed so we never loop. */
    private boolean mGuestFallbackTried;

    private View[] mNavTabs;
    private View[] mNavPills;
    private ImageView[] mNavIcons;
    private TextView[] mNavLabels;
    private View mBottomNavBar;
    private View mNavSlidePill;
    private boolean mNavPillPlaced;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.mobile_browse_fragment, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        mContentList = view.findViewById(R.id.content_list);
        mSwipeRefresh = view.findViewById(R.id.swipe_refresh);
        mProgressBar = view.findViewById(R.id.progress_bar);
        mEmptyMessage = view.findViewById(R.id.empty_message);
        mEmptyContainer = view.findViewById(R.id.empty_container);
        mEmptyButton = view.findViewById(R.id.empty_button);
        mToolbarTitle = view.findViewById(R.id.toolbar_title);
        mSectionStrip = view.findViewById(R.id.kakashi_section_strip);
        mSectionPillsContainer = view.findViewById(R.id.section_pills_container);

        // Tap brand logo -> jump smoothly to top / Home
        View brandBtn = view.findViewById(R.id.btn_brand);
        if (brandBtn != null) {
            brandBtn.setOnClickListener(v -> onBottomNavTabPicked(0));
        }

        View offlineBtn = view.findViewById(R.id.btn_offline);
        if (offlineBtn != null) {
            if (OfflineSupport.isSupported()) {
                offlineBtn.setOnClickListener(v -> {
                    KakashiMotion.hapticTick(v);
                    startActivity(new Intent(getContext(), MobileOfflineActivity.class));
                });
            } else {
                offlineBtn.setVisibility(View.GONE);
            }
        }

        View notificationsBtn = view.findViewById(R.id.btn_notifications);
        mNotificationsBadge = view.findViewById(R.id.notifications_badge);
        if (notificationsBtn != null) {
            notificationsBtn.setOnClickListener(v -> {
                KakashiMotion.hapticTick(v);
                int notifIdx = indexOfSectionId(MediaGroup.TYPE_NOTIFICATIONS);
                if (notifIdx >= 0) {
                    selectSection(notifIdx, true);
                }
            });
        }
        updateNotificationsBadge();

        view.findViewById(R.id.btn_search).setOnClickListener(v -> {
            KakashiMotion.hapticTick(v);
            SearchPresenter.instance(getContext()).startSearch(null);
        });

        // Account switcher: tap cycles accounts, long-press opens account management.
        mAccountView = view.findViewById(R.id.btn_account);
        mAccountView.setOnClickListener(v ->
                AccountSelectionPresenter.instance(getContext()).nextAccountOrDialog());
        mAccountView.setOnLongClickListener(v -> {
            AccountSettingsPresenter.instance(getContext()).show();
            return true;
        });
        MediaServiceManager.instance().addAccountListener(this);
        mLastAccountTag = accountTag();
        updateAccountIcon();

        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        mGridSpan = getResources().getInteger(R.integer.mobile_feed_span);
        mGridCardWidth = screenWidth / mGridSpan;
        mShelfCardWidth = screenWidth * getResources().getInteger(R.integer.mobile_shelf_card_percent) / 100;

        mShelfCardPool.setMaxRecycledViews(VideoCardAdapter.STYLE_VIDEO, 10);
        mShelfCardPool.setMaxRecycledViews(VideoCardAdapter.STYLE_SHORT, 6);
        mShelfOuterPool.setMaxRecycledViews(0, 5);
        mGridCardPool.setMaxRecycledViews(VideoCardAdapter.STYLE_VIDEO, 12);
        mGridCardPool.setMaxRecycledViews(VideoCardAdapter.STYLE_SHORT, 6);
        mGridCardPool.setMaxRecycledViews(VideoCardAdapter.STYLE_PLAYLIST, 4);
        mContentList.setItemViewCacheSize(3);

        setupKakashiBottomNav(view);

        mSwipeRefresh.setColorSchemeResources(R.color.brand_accent);
        mSwipeRefresh.setProgressBackgroundColorSchemeResource(R.color.mobile_surface);
        mSwipeRefresh.setOnRefreshListener(() -> {
            if (mPresenter == null || mSettingsAdapter != null) {
                stopSwipeRefresh();
                return;
            }
            mSwipeRefreshing = true;
            mMemoryCache.invalidate(accountTag(), mCurrentSectionId);
            mShowingCachedSnapshot = false;
            mAwaitingLiveSwrSwap = false;
            if (mCurrentSectionId == MediaGroup.TYPE_NOTIFICATIONS && getContext() != null) {
                triggerLiveNotificationsRefresh();
                return;
            }
            BrowseSection presenterSec = mPresenter.getCurrentSection();
            mPaginationInFlight = false;
            if (mCurrentSectionId == MediaGroup.TYPE_HISTORY) {
                mHistoryInvalidatedWhileActive = false;
            }
            if (presenterSec == null || presenterSec.getId() != mCurrentSectionId) {
                mPresenterSyncedSectionId = mCurrentSectionId;
                mPresenter.onSectionFocused(mCurrentSectionId);
            } else {
                mPresenterSyncedSectionId = mCurrentSectionId;
                mPresenter.refresh(false);
            }
        });

        mPresenter = BrowsePresenter.instance(getContext());
        mPresenter.setView(this);
        mPresenter.onViewInitialized();
    }

    @Override
    public void onStart() {
        super.onStart();
        if (mContentList != null) {
            mContentList.setItemViewCacheSize(3);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        // Only invalidate History L1 cache when playback actually progressed/changed since our
        // last visit (track videoId + VideoStateService timestamp so replays & A->B->A are caught).
        if (getContext() != null) {
            Video played = com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter
                    .instance(getContext()).getVideo();
            com.liskovsoft.smartyoutubetv2.common.app.models.playback.service.VideoStateService.State lastState =
                    com.liskovsoft.smartyoutubetv2.common.app.models.playback.service.VideoStateService
                            .instance(getContext()).getLastState();
            String playedId = played != null ? played.videoId : null;
            String stateId = (lastState != null && lastState.video != null) ? lastState.video.videoId : null;
            long stateTs = lastState != null ? lastState.timestamp : 0L;
            String playedKey = (playedId != null || stateId != null)
                    ? (String.valueOf(playedId) + "|" + String.valueOf(stateId) + "|" + stateTs)
                    : null;
            if (playedKey != null && !playedKey.equals(mLastSeenPlayedKey)) {
                boolean hadPrior = mLastSeenPlayedKey != null;
                mLastSeenPlayedKey = playedKey;
                if (hadPrior || playedId != null) {
                    mMemoryCache.invalidate(accountTag(), MediaGroup.TYPE_HISTORY);
                    if (mCurrentSectionId == MediaGroup.TYPE_HISTORY) {
                        mHistoryInvalidatedWhileActive = true;
                    }
                }
            }
        }
        updateNotificationsBadge();
        // Defer presenter resume work by 1 frame so returning from long Recents paints Frame 1 smoothly.
        if (mContentList != null) {
            mContentList.post(() -> {
                if (isAdded() && isResumed() && mPresenter != null) {
                    mPresenter.onViewResumed();
                }
            });
        } else if (mPresenter != null) {
            mPresenter.onViewResumed();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (mPresenter != null) {
            mPresenter.onViewPaused();
        }
    }

    @Override
    public void onStop() {
        super.onStop();
        // Flush offscreen ViewCache so hidden ImageViews release Glide bitmaps via onViewRecycled,
        // while keeping the bitmap-free RecycledViewPools warm so reopening from long Recents never
        // stalls Frame 1 re-inflating 10+ XML card layouts from scratch.
        if (mContentList != null) {
            mContentList.setItemViewCacheSize(0);
        }
        mSettingsPool.clear();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        mCacheHandler.removeCallbacksAndMessages(null);
        mPrefetcher.cancel();
        MediaServiceManager.instance().removeAccountListener(this);
        if (mContentList != null) {
            mContentList.clearOnScrollListeners();
            mContentList.setAdapter(null);
        }
        Activity act = getActivity();
        if (mAccountView != null && act != null && !act.isFinishing()
                && (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1 || !act.isDestroyed())) {
            Glide.with(this).clear(mAccountView);
        }
        mPillViews.clear();
        mPillSectionIds.clear();
        mContentList = null;
        mSwipeRefresh = null;
        mProgressBar = null;
        mEmptyMessage = null;
        mEmptyContainer = null;
        mEmptyButton = null;
        mToolbarTitle = null;
        mAccountView = null;
        mNotificationsBadge = null;
        mSectionStrip = null;
        mSectionPillsContainer = null;
        mBottomNavBar = null;
        mNavSlidePill = null;
        mShelfAdapter = null;
        mGridAdapter = null;
        mCurrentGridGroup = null;
        mSettingsAdapter = null;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        mCacheHandler.removeCallbacksAndMessages(null);
        mPrefetcher.cancel();
        MediaServiceManager.instance().removeAccountListener(this);
        if (mPresenter != null && mPresenter.getView() == this) {
            mPresenter.onViewDestroyed();
        }
    }

    @Override
    public void onAccountChanged(Account account) {
        resetStateForAccountChange();
        updateAccountIcon();
    }

    private void handleAccountTagChangeIfNeeded() {
        String currentTag = accountTag();
        if (mLastAccountTag != null && !mLastAccountTag.equals(currentTag)) {
            resetStateForAccountChange();
        }
        mLastAccountTag = currentTag;
    }

    private void resetStateForAccountChange() {
        mLastAccountTag = accountTag();
        mCacheHandler.removeCallbacks(mFlushShelvesCache);
        mCacheHandler.removeCallbacks(mFlushGridCache);
        mLiveShelvesForCache.clear();
        mLiveGridForCache = null;
        mPendingShelvesCacheSectionId = -1;
        mPendingShelvesCacheAccountTag = null;
        mPendingGridCacheSectionId = -1;
        mPendingGridCacheAccountTag = null;
        mShowingCachedSnapshot = false;
        mAwaitingLiveSwrSwap = false;
        mSwrRowReplaceIndex = 0;
        mCachedSnapshotSectionId = -1;
        mCachedSnapshotFingerprint = 0L;
        mMemoryCache.clearAll();
        mPrefetcher.resetForAccountChange();
        mPresenterSyncedSectionId = -1;
        mPaginationInFlight = false;
        mCurrentGridGroup = null;
        mHistoryInvalidatedWhileActive = false;
        mGuestFallbackTried = false;
    }

    private void updateAccountIcon() {
        Activity act = getActivity();
        if (!isAdded() || act == null || act.isFinishing()
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && act.isDestroyed())
                || mAccountView == null) {
            return;
        }
        Account current = MediaServiceManager.instance().getSelectedAccount();
        if (current != null && current.getAvatarImageUrl() != null) {
            ImageViewCompat.setImageTintList(mAccountView, null);
            int avatarPx = Math.round(32f * getResources().getDisplayMetrics().density);
            Glide.with(this)
                    .load(current.getAvatarImageUrl())
                    .override(avatarPx, avatarPx)
                    .dontAnimate()
                    .placeholder(R.drawable.browse_title_account)
                    .circleCrop()
                    .into(mAccountView);
        } else {
            Glide.with(this).clear(mAccountView);
            ImageViewCompat.setImageTintList(mAccountView, ColorStateList.valueOf(
                    ContextCompat.getColor(mAccountView.getContext(), R.color.mobile_text_primary)));
            mAccountView.setImageResource(R.drawable.browse_title_account);
        }
    }

    // ----- BrowseView -----

    private boolean isHideShorts() {
        return MobileShortsPrefs.isHidden(getContext());
    }

    private int bottomNavSectionId(int tabIdx) {
        if (tabIdx == 1) {
            return isHideShorts() ? MediaGroup.TYPE_HISTORY : MediaGroup.TYPE_SHORTS;
        }
        return BOTTOM_NAV_SECTION_IDS[tabIdx];
    }

    @Override
    public void addSection(int index, BrowseSection section) {
        if (section == null || (isHideShorts() && section.getId() == MediaGroup.TYPE_SHORTS)) {
            return;
        }
        for (int i = 0; i < mSections.size(); i++) {
            if (mSections.get(i).getId() == section.getId()) {
                mSections.remove(i);
                break;
            }
        }
        if (index < 0 || index > mSections.size()) {
            mSections.add(section);
        } else {
            mSections.add(index, section);
        }
        rebuildSectionPills();
        if (!mSectionSelected && mContentList != null) {
            mContentList.post(this::autoSelectDefaultSection);
        }
    }

    private void autoSelectDefaultSection() {
        if (!isAdded() || mContentList == null || mSectionSelected || mSections.isEmpty()) {
            return;
        }
        if (mPendingPlayerSectionId != -1) {
            int pending = mPendingPlayerSectionId;
            mPendingPlayerSectionId = -1;
            int idx = resolveSectionIndex(pending);
            if (idx >= 0) {
                selectSection(idx, false);
                return;
            }
        }
        int homeIdx = indexOfSectionId(MediaGroup.TYPE_HOME);
        selectSection(homeIdx >= 0 ? homeIdx : 0, false);
    }

    /** Picks the best public discovery section (works reliably without sign-in). */
    private int findPublicExploreSectionIndex() {
        int[] candidates = {
                MediaGroup.TYPE_MUSIC,
                MediaGroup.TYPE_GAMING,
                MediaGroup.TYPE_LIVE,
                MediaGroup.TYPE_SPORTS,
                MediaGroup.TYPE_NEWS
        };
        for (int id : candidates) {
            int idx = indexOfSectionId(id);
            if (idx >= 0) {
                return idx;
            }
        }
        return -1;
    }

    @Override
    public void removeSection(BrowseSection section) {
        if (section == null) {
            return;
        }
        for (int i = 0; i < mSections.size(); i++) {
            if (mSections.get(i).getId() == section.getId()) {
                mSections.remove(i);
                rebuildSectionPills();
                return;
            }
        }
    }

    @Override
    public void removeAllSections() {
        handleAccountTagChangeIfNeeded();
        mSections.clear();
        mSectionSelected = false;
        mCurrentSectionId = -1;
        rebuildSectionPills();
    }

    @Override
    public void selectSection(int index, boolean focusOnContent) {
        if (!isAdded() || mContentList == null || index < 0 || index >= mSections.size()) {
            return;
        }
        handleAccountTagChangeIfNeeded();
        BrowseSection section = mSections.get(index);
        if (section.getType() == BrowseSection.TYPE_SETTINGS_GRID && getContext() != null) {
            MobileSettingsActivity.start(getContext(), false);
            return;
        }
        if (BrowseSectionReloadPolicy.shouldSkipReload(
                mCurrentSectionId, section.getId(), mSectionSelected, isEmpty(), mProgressShowing)) {
            updateBottomNavSelection(section.getId());
            if (mToolbarTitle != null) {
                mToolbarTitle.setText(section.getTitle());
            }
            return;
        }
        long switchStartNs = System.nanoTime();
        int prevSectionId = mCurrentSectionId;
        boolean changed = mCurrentSectionId != section.getId();
        if (changed && mCurrentSectionId != -1) {
            saveCurrentSectionState();
        }
        mCurrentSectionId = section.getId();
        mSectionSelected = true;
        mPaginationInFlight = false;
        mCurrentGridGroup = null;
        mHistoryInvalidatedWhileActive = false;
        mShowingCachedSnapshot = false;
        mAwaitingLiveSwrSwap = false;
        mSwrRowReplaceIndex = 0;
        mCachedSnapshotSectionId = -1;
        mCachedSnapshotFingerprint = 0L;
        mLiveShelvesForCache.clear();
        mLiveGridForCache = null;
        mPendingShelvesCacheSectionId = -1;
        mPendingShelvesCacheAccountTag = null;
        mPendingGridCacheSectionId = -1;
        mPendingGridCacheAccountTag = null;
        mCacheHandler.removeCallbacks(mFlushShelvesCache);
        mCacheHandler.removeCallbacks(mFlushGridCache);
        updateBottomNavSelection(section.getId());
        updateSectionPillSelection(section.getId());
        if (mToolbarTitle != null) {
            mToolbarTitle.setText(section.getTitle());
        }
        setupContentForType(section.getType());

        // Tier 1 (L1 RAM): instant 0-2ms switch with preserved scroll position & zero network stall.
        // Skip L1 early-return for Multi-Grid (Channels), local dynamic sections, or when the
        // presenter has in-flight requests or is parked on a local section (so BrowsePresenter
        // disposes stale actions and stays pagination-capable).
        String acctTag = accountTag();
        boolean canUseL1FastPath = section.getType() != BrowseSection.TYPE_MULTI_GRID
                && !isLocalDynamicSection(section.getId())
                && !isLocalDynamicSection(prevSectionId)
                && !isLocalDynamicSection(mPresenterSyncedSectionId)
                && (mPresenter == null || !mPresenter.hasPendingActions());
        SectionMemoryCache.Snapshot memSnap = canUseL1FastPath
                ? mMemoryCache.getFresh(acctTag, section.getId(), System.currentTimeMillis())
                : null;
        boolean restoredFromOffHeap = false;
        if (memSnap != null) {
            boolean restored = false;
            if (memSnap.isRowSection && mShelfAdapter != null && memSnap.shelves != null) {
                for (VideoGroup g : memSnap.shelves) {
                    mShelfAdapter.appendGroup(g);
                }
                restored = mShelfAdapter.getItemCount() > 0;
            } else if (!memSnap.isRowSection && mGridAdapter != null && memSnap.gridVideos != null) {
                List<Video> filtered = filterVideos(memSnap.gridVideos);
                if (filtered != null && !filtered.isEmpty()) {
                    mCurrentGridGroup = memSnap.gridGroup;
                    mGridAdapter.setVideos(filtered);
                    restored = mGridAdapter.getItemCount() > 0;
                }
            }
            if (restored) {
                hideEmptyMessage();
                mProgressShowing = false;
                if (mProgressBar != null) {
                    mProgressBar.setVisibility(View.GONE);
                }
                stopSwipeRefresh();
                if (memSnap.layoutState != null && mContentList != null && mContentList.getLayoutManager() != null) {
                    try {
                        mContentList.getLayoutManager().onRestoreInstanceState(memSnap.layoutState);
                    } catch (RuntimeException ignored) {
                    }
                }
                double switchMs = (System.nanoTime() - switchStartNs) / 1_000_000.0;
                if (!memSnap.fromOffHeap) {
                    Log.i("TubeTubeNav", String.format(java.util.Locale.US,
                            "L1 instant switch section=%d (%s) latencyMs=%.2f",
                            section.getId(), section.getTitle(), switchMs));
                    return;
                }
                // Off-heap snapshot restored in <1ms, but its Video/VideoGroup objects lack live
                // MediaItem/continuation handles: render instantly and hydrate via SWR in background.
                restoredFromOffHeap = true;
                mShowingCachedSnapshot = true;
                mAwaitingLiveSwrSwap = true;
                mCachedSnapshotSectionId = section.getId();
                mCachedSnapshotFingerprint = memSnap.fingerprint;
                Log.i("TubeTubeNav", String.format(java.util.Locale.US,
                        "L1.5 off-heap SWR render section=%d (%s) latencyMs=%.2f",
                        section.getId(), section.getTitle(), switchMs));
            }
        }

        // Tier 2 (L2 Rust TTFC Disk Cache): instant <5ms cold-switch render while network refreshes.
        boolean signedIn = MediaServiceManager.instance().getSelectedAccount() != null;
        if (!restoredFromOffHeap && (!requiresSignedInAccount(section.getId()) || signedIn)) {
            if (section.getType() == BrowseSection.TYPE_ROW && isCacheableRowSection(section.getId())) {
                tryRestoreCachedShelves(section.getId());
            } else if (section.getType() != BrowseSection.TYPE_ROW && isCacheableGridSection(section.getId())) {
                tryRestoreCachedGrid(section.getId());
            }
        }

        if (section.getId() == MediaGroup.TYPE_NOTIFICATIONS && getContext() != null) {
            MobileNotificationPrefs.markAllRead(getContext());
            updateNotificationsBadge();
            triggerLiveNotificationsRefresh();
        }
        if (changed && mContentList != null) {
            animateSectionTransition();
        }
        if (mPresenter != null) {
            mPresenterSyncedSectionId = section.getId();
            mPresenter.onSectionFocused(section.getId());
        }
    }

    private void saveCurrentSectionState() {
        if (mContentList == null || mCurrentSectionId == -1 || isEmpty()) {
            return;
        }
        if (mCurrentSectionId == MediaGroup.TYPE_HISTORY && mHistoryInvalidatedWhileActive) {
            // History was invalidated by new playback while this tab stayed visible; do not
            // re-save the stale adapter list back into L1 with a fresh timestamp.
            return;
        }
        RecyclerView.LayoutManager lm = mContentList.getLayoutManager();
        Parcelable state = lm != null ? lm.onSaveInstanceState() : null;
        String acctTag = accountTag();
        long now = System.currentTimeMillis();
        if (mShelfAdapter != null && mShelfAdapter.getItemCount() > 0 && !mShowingCachedSnapshot) {
            List<VideoGroup> snap = mShelfAdapter.snapshotGroups();
            long fp = TubeTubeRustBridge.feedFingerprintGroups(snap);
            mMemoryCache.putRows(acctTag, mCurrentSectionId, snap, fp, state, now);
        } else if (mGridAdapter != null && mGridAdapter.getItemCount() > 0 && !mShowingCachedSnapshot) {
            List<Video> snap = mGridAdapter.snapshotVideos();
            long fp = TubeTubeRustBridge.feedFingerprintVideos(snap);
            mMemoryCache.putGrid(acctTag, mCurrentSectionId, snap, mCurrentGridGroup, fp, state, now);
        } else if (state != null) {
            mMemoryCache.saveScrollState(acctTag, mCurrentSectionId, state);
        }
    }

    /**
     * Handles a bottom-nav tab tap originating from the video player (Home / Explore /
     * Subscriptions / Library / History) AFTER the player has smoothly minimised. If the target
     * tab (especially Home) is already active and populated, leaves it completely untouched with
     * zero reload, zero adapter teardown, and zero scroll reset.
     */
    public void switchToSectionFromPlayer(int targetId) {
        if (mSections.isEmpty()) {
            mPendingPlayerSectionId = targetId;
            return;
        }
        if (mSectionSelected && isTargetSectionAlreadyShown(targetId) && (!isEmpty() || mProgressShowing)) {
            return;
        }
        int sectionIndex = resolveSectionIndex(targetId);
        if (sectionIndex >= 0) {
            selectSection(sectionIndex, true);
        } else if (targetId == MediaGroup.TYPE_USER_PLAYLISTS && OfflineSupport.isSupported() && getContext() != null) {
            startActivity(new Intent(getContext(), MobileOfflineActivity.class));
        }
    }

    private boolean isTargetSectionAlreadyShown(int targetId) {
        if (targetId == mCurrentSectionId) {
            return true;
        }
        if (targetId == MediaGroup.TYPE_USER_PLAYLISTS) {
            return isBottomNavTabSelected(3, mCurrentSectionId);
        }
        return false;
    }

    private int resolveSectionIndex(int targetId) {
        int sectionIndex = indexOfSectionId(targetId);
        if (sectionIndex < 0 && (targetId == MediaGroup.TYPE_MUSIC || targetId == MediaGroup.TYPE_SHORTS)) {
            sectionIndex = findPublicExploreSectionIndex();
        }
        // Library tab falls back to History only on standard builds where History isn't tab #2.
        if (sectionIndex < 0 && targetId == MediaGroup.TYPE_USER_PLAYLISTS && !isHideShorts()) {
            sectionIndex = indexOfSectionId(MediaGroup.TYPE_HISTORY);
        }
        return sectionIndex;
    }

    private int indexOfSectionId(int sectionId) {
        for (int i = 0; i < mSections.size(); i++) {
            if (mSections.get(i).getId() == sectionId) {
                return i;
            }
        }
        return -1;
    }

    /** Rebuilds the compact horizontal Kakashi pill strip only when the section list itself changes. */
    private void rebuildSectionPills() {
        if (mSectionPillsContainer == null || mSectionStrip == null || getContext() == null) {
            return;
        }
        mSectionPillsContainer.removeAllViews();
        mPillViews.clear();
        mPillSectionIds.clear();
        float density = getResources().getDisplayMetrics().density;
        int padH = Math.round(14 * density);
        int padV = Math.round(7 * density);
        int gap = Math.round(8 * density);
        boolean hideShorts = isHideShorts();

        int shown = 0;
        for (int i = 0; i < mSections.size(); i++) {
            BrowseSection section = mSections.get(i);
            if (section == null || section.getType() == BrowseSection.TYPE_SETTINGS_GRID
                    || section.getTitle() == null || section.getTitle().isEmpty()) {
                continue;
            }
            // Avoid duplicating tabs that already have dedicated slots in the Bottom Navigation Bar.
            int id = section.getId();
            if (id == MediaGroup.TYPE_SHORTS
                    || id == MediaGroup.TYPE_SUBSCRIPTIONS
                    || id == MediaGroup.TYPE_USER_PLAYLISTS
                    || (hideShorts && id == MediaGroup.TYPE_HISTORY)) {
                continue;
            }
            final int sectionId = id;
            TextView pill = new TextView(getContext());
            pill.setText(section.getTitle());
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            pill.setBackgroundResource(R.drawable.bg_sort_chip);
            pill.setPadding(padH, padV, padH, padV);
            pill.setSingleLine(true);
            pill.setOnClickListener(v -> {
                KakashiMotion.hapticTick(v);
                if (sectionId == mCurrentSectionId && mContentList != null) {
                    mContentList.smoothScrollToPosition(0);
                } else {
                    int idx = indexOfSectionId(sectionId);
                    if (idx >= 0) {
                        selectSection(idx, true);
                    }
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(gap);
            mSectionPillsContainer.addView(pill, lp);
            mPillViews.add(pill);
            mPillSectionIds.add(id);
            shown++;
        }

        mSectionStrip.setVisibility(shown > 1 ? View.VISIBLE : View.GONE);
        updateSectionPillSelection(mCurrentSectionId);
    }

    /** O(1)-allocation in-place pill highlight update on section switch (zero removeAllViews). */
    private void updateSectionPillSelection(int sectionId) {
        if (mPillViews.isEmpty() || mSectionStrip == null || getContext() == null) {
            return;
        }
        int activeTextColor = ContextCompat.getColor(getContext(), R.color.brand_accent_on);
        int idleTextColor = ContextCompat.getColor(getContext(), R.color.mobile_text_primary);
        View selectedPill = null;
        for (int i = 0; i < mPillViews.size(); i++) {
            boolean selected = mPillSectionIds.get(i) == sectionId;
            TextView pill = mPillViews.get(i);
            pill.setSelected(selected);
            pill.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
            pill.setTextColor(selected ? activeTextColor : idleTextColor);
            if (selected) {
                selectedPill = pill;
            }
        }
        if (selectedPill != null) {
            final View target = selectedPill;
            mSectionStrip.post(() -> {
                if (mSectionStrip == null) {
                    return;
                }
                int scrollX = target.getLeft() - (mSectionStrip.getWidth() - target.getWidth()) / 2;
                mSectionStrip.smoothScrollTo(Math.max(0, scrollX), 0);
            });
        }
    }

    /** Crisp 110ms alpha crossfade when switching to a cold section (zero jumpy vertical shift). */
    private void animateSectionTransition() {
        mContentList.animate().cancel();
        mContentList.setTranslationY(0f);
        mContentList.setAlpha(0.75f);
        mContentList.animate()
                .alpha(1f)
                .setDuration(110)
                .setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN)
                .start();
    }

    private void setupKakashiBottomNav(View root) {
        mBottomNavBar = root.findViewById(R.id.kakashi_bottom_nav);
        mNavSlidePill = root.findViewById(R.id.kakashi_nav_slide_pill);
        if (mBottomNavBar == null) {
            return;
        }
        mNavTabs = new View[]{
                root.findViewById(R.id.nav_home),
                root.findViewById(R.id.nav_explore),
                root.findViewById(R.id.nav_subscriptions),
                root.findViewById(R.id.nav_playlists),
                root.findViewById(R.id.nav_settings)
        };
        mNavPills = new View[]{
                root.findViewById(R.id.nav_home_pill),
                root.findViewById(R.id.nav_explore_pill),
                root.findViewById(R.id.nav_subscriptions_pill),
                root.findViewById(R.id.nav_playlists_pill),
                root.findViewById(R.id.nav_settings_pill)
        };
        mNavIcons = new ImageView[]{
                root.findViewById(R.id.nav_home_icon),
                root.findViewById(R.id.nav_explore_icon),
                root.findViewById(R.id.nav_subscriptions_icon),
                root.findViewById(R.id.nav_playlists_icon),
                root.findViewById(R.id.nav_settings_icon)
        };
        mNavLabels = new TextView[]{
                root.findViewById(R.id.nav_home_label),
                root.findViewById(R.id.nav_explore_label),
                root.findViewById(R.id.nav_subscriptions_label),
                root.findViewById(R.id.nav_playlists_label),
                root.findViewById(R.id.nav_settings_label)
        };

        // Slot #2 shows History on no-Shorts personal builds and Shorts on standard GitHub builds.
        if (mNavIcons[1] != null) {
            mNavIcons[1].setImageResource(isHideShorts()
                    ? R.drawable.ic_nav_history : R.drawable.ic_shorts_nav_shorts);
        }
        if (mNavLabels[1] != null) {
            mNavLabels[1].setText(isHideShorts()
                    ? R.string.header_history : R.string.header_shorts);
        }

        for (int i = 0; i < mNavTabs.length; i++) {
            final int tabIdx = i;
            if (mNavTabs[i] != null) {
                mNavTabs[i].setOnClickListener(v -> onBottomNavTabPicked(tabIdx));
            }
        }

        // Swipe horizontally right across the bottom bar to cycle smoothly between main tabs.
        if (mBottomNavBar instanceof SwipeInterceptLinearLayout) {
            ((SwipeInterceptLinearLayout) mBottomNavBar).setOnHorizontalSwipeListener(this::stepBottomNavTab);
        }
    }

    private void stepBottomNavTab(int delta) {
        int currentIdx = 0;
        for (int i = 0; i < 4; i++) {
            if (isBottomNavTabSelected(i, mCurrentSectionId)) {
                currentIdx = i;
                break;
            }
        }
        int nextIdx = Math.max(0, Math.min(3, currentIdx + delta));
        if (nextIdx != currentIdx) {
            onBottomNavTabPicked(nextIdx);
        }
    }

    private void onBottomNavTabPicked(int tabIdx) {
        if (tabIdx < 0 || tabIdx >= BOTTOM_NAV_SECTION_IDS.length) {
            return;
        }
        int targetId = bottomNavSectionId(tabIdx);
        if (mNavPills != null && mNavPills[tabIdx] != null) {
            KakashiMotion.hapticTick(mNavPills[tabIdx]);
            KakashiMotion.popBounce(mNavPills[tabIdx]);
        }
        if (targetId == MediaGroup.TYPE_SETTINGS) {
            if (getContext() != null) {
                MobileSettingsActivity.start(getContext(), false);
            }
            return;
        }
        if (targetId == mCurrentSectionId && mContentList != null) {
            mContentList.smoothScrollToPosition(0);
            return;
        }
        int sectionIndex = resolveSectionIndex(targetId);
        if (sectionIndex >= 0) {
            selectSection(sectionIndex, true);
        } else if (targetId == MediaGroup.TYPE_USER_PLAYLISTS && OfflineSupport.isSupported() && getContext() != null) {
            startActivity(new Intent(getContext(), MobileOfflineActivity.class));
        }
    }

    private boolean isBottomNavTabSelected(int tabIdx, int sectionId) {
        int tabId = bottomNavSectionId(tabIdx);
        if (tabId == sectionId) {
            return true;
        }
        if (tabId == MediaGroup.TYPE_USER_PLAYLISTS) {
            return sectionId == MediaGroup.TYPE_PLAYBACK_QUEUE
                    || (!isHideShorts() && sectionId == MediaGroup.TYPE_HISTORY);
        }
        return false;
    }

    private void updateBottomNavSelection(int sectionId) {
        if (mNavPills == null || getContext() == null) {
            return;
        }
        int activeColor = ContextCompat.getColor(getContext(), R.color.brand_accent);
        int idleColor = ContextCompat.getColor(getContext(), R.color.mobile_text_secondary);
        int selectedTabIdx = -1;
        for (int i = 0; i < BOTTOM_NAV_SECTION_IDS.length; i++) {
            boolean selected = isBottomNavTabSelected(i, sectionId);
            if (selected) {
                selectedTabIdx = i;
            }
            if (mNavPills[i] != null) {
                mNavPills[i].setBackgroundResource(
                        mNavSlidePill == null && selected ? R.drawable.bg_kakashi_nav_pill : 0);
            }
            if (mNavIcons[i] != null) {
                ImageViewCompat.setImageTintList(mNavIcons[i],
                        ColorStateList.valueOf(selected ? activeColor : idleColor));
            }
            if (mNavLabels[i] != null) {
                mNavLabels[i].setTextColor(selected ? activeColor : idleColor);
                mNavLabels[i].setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
            }
        }
        if (mNavSlidePill != null && mNavTabs != null
                && selectedTabIdx >= 0 && selectedTabIdx < mNavTabs.length) {
            KakashiMotion.slideTabPillTo(mNavSlidePill, mNavTabs[selectedTabIdx], mNavPillPlaced);
            mNavPillPlaced = true;
        }
    }

    /** Strips Shorts (when enabled) and deduplicates feed video IDs via native Rust core. */
    private List<Video> filterVideos(List<Video> videos) {
        return TubeTubeRustBridge.filterAndDedupVideos(videos, isHideShorts());
    }

    @Override
    public void updateSection(VideoGroup group) {
        if (group == null || mContentList == null) {
            return;
        }
        // Drop late payloads emitted for a previously focused section.
        if (group.getSection() != null && group.getSection().getId() != mCurrentSectionId) {
            return;
        }
        // Drop Shorts shelves only when Hide Shorts is enabled.
        if (isHideShorts() && group.isShorts()) {
            return;
        }
        switch (group.getAction()) {
            case VideoGroup.ACTION_REPLACE:
                // Never wipe an instant L2 Rust cached snapshot when BrowsePresenter emits its
                // initial empty ACTION_REPLACE placeholder before the live network response arrives.
                if (group.isEmpty() && mShowingCachedSnapshot && mAwaitingLiveSwrSwap) {
                    break;
                }
                if (mShelfAdapter != null) mShelfAdapter.clear();
                if (mGridAdapter != null) mGridAdapter.clear();
                mCurrentGridGroup = null;
                hideEmptyMessage();
                if (!group.isEmpty() && mGridAdapter != null) {
                    List<Video> replaced = filterVideos(group.getVideos());
                    mCurrentGridGroup = group;
                    mGridAdapter.setVideos(replaced);
                    recordLiveGridForCache(replaced);
                }
                break;
            case VideoGroup.ACTION_REMOVE:
            case VideoGroup.ACTION_REMOVE_AUTHOR:
                if (mGridAdapter != null) mGridAdapter.remove(group.getVideos());
                if (mShelfAdapter != null) mShelfAdapter.removeVideos(group.getVideos());
                if (mCurrentSectionId != -1) {
                    mMemoryCache.invalidate(accountTag(), mCurrentSectionId);
                }
                break;
            case VideoGroup.ACTION_SYNC:
                if (mGridAdapter != null) mGridAdapter.sync(group.getVideos());
                if (mShelfAdapter != null) mShelfAdapter.syncVideos(group.getVideos());
                break;
            default:
                if (group.isEmpty()) {
                    break;
                }
                List<Video> clean = filterVideos(group.getVideos());
                if (clean == null || clean.isEmpty()) {
                    break;
                }
                hideEmptyMessage();
                if (mShelfAdapter != null) {
                    if (mShowingCachedSnapshot) {
                        if (mAwaitingLiveSwrSwap) {
                            mSwrRowReplaceIndex = 0;
                            mAwaitingLiveSwrSwap = false;
                            mLiveShelvesForCache.clear();
                        }
                        // Replace cached shelves in-place as live shelves stream in so shelves below
                        // never collapse or jump scroll position mid-refresh.
                        mSwrRowReplaceIndex = mShelfAdapter.replaceOrAppendSwrGroup(mSwrRowReplaceIndex, group);
                    } else {
                        mShelfAdapter.appendGroup(group);
                    }
                    recordLiveShelfForCache(group);
                } else if (mGridAdapter != null) {
                    mCurrentGridGroup = group;
                    if (mCurrentSectionId == MediaGroup.TYPE_HISTORY) {
                        mHistoryInvalidatedWhileActive = false;
                    }
                    long liveFp = TubeTubeRustBridge.feedFingerprintVideos(clean);
                    boolean unchangedCached = mShowingCachedSnapshot
                            && mCachedSnapshotSectionId == mCurrentSectionId
                            && mCachedSnapshotFingerprint != 0L
                            && liveFp == mCachedSnapshotFingerprint
                            && mGridAdapter.getItemCount() == clean.size();
                    Parcelable prevState = null;
                    if (!unchangedCached && mShowingCachedSnapshot && mContentList.getLayoutManager() != null) {
                        prevState = mContentList.getLayoutManager().onSaveInstanceState();
                    }
                    mShowingCachedSnapshot = false;
                    mAwaitingLiveSwrSwap = false;
                    mCachedSnapshotSectionId = -1;
                    mCachedSnapshotFingerprint = 0L;
                    if (!unchangedCached) {
                        mGridAdapter.setVideos(clean);
                        if (prevState != null && mContentList.getLayoutManager() != null) {
                            mContentList.getLayoutManager().onRestoreInstanceState(prevState);
                        }
                    } else if (!mGridAdapter.replaceVideoRefsInPlace(clean)) {
                        mGridAdapter.setVideos(clean);
                    }
                    recordLiveGridForCache(clean);
                }
                scheduleIdlePrefetch();
                break;
        }
    }

    @Override
    public void updateSection(SettingsGroup group) {
        if (group == null || mContentList == null) {
            return;
        }
        hideEmptyMessage();
        mShelfAdapter = null;
        mGridAdapter = null;
        mSettingsAdapter = new SettingsItemAdapter(MobileSettingsRows.build(getActivity(), group.getItems()));
        mContentList.setAdapter(null);
        mContentList.setRecycledViewPool(mSettingsPool);
        mContentList.setLayoutManager(new LinearLayoutManager(getContext()));
        mContentList.setAdapter(mSettingsAdapter);
    }

    @Override
    public void clearSection(BrowseSection section) {
        if (mShelfAdapter != null) mShelfAdapter.clear();
        if (mGridAdapter != null) mGridAdapter.clear();
        mCurrentGridGroup = null;
    }

    @Override
    public void selectSectionItem(int index) {
    }

    @Override
    public void selectSectionItem(Video item) {
    }

    @Override
    public void showError(ErrorFragmentData data) {
        if (mEmptyContainer == null || mPresenterSyncedSectionId != mCurrentSectionId) {
            return;
        }
        // If cached cards are already visible on screen (e.g. offline SWR), do not cover them
        // with a full-screen error overlay — simply clear the pending SWR swap flag.
        if (!isEmpty()) {
            mAwaitingLiveSwrSwap = false;
            return;
        }
        // Guest UX fix: when signed out on a fresh install, YouTube's personalized Home (or legacy
        // Trending) feed can return SignInError. Automatically switch to a public discovery feed
        // (Music / Gaming / LIVE) so users immediately see playable videos without signing in!
        if (data instanceof SignInError
                && (mCurrentSectionId == MediaGroup.TYPE_HOME || mCurrentSectionId == MediaGroup.TYPE_TRENDING)
                && !mGuestFallbackTried) {
            int exploreIdx = findPublicExploreSectionIndex();
            if (exploreIdx >= 0) {
                mGuestFallbackTried = true;
                selectSection(exploreIdx, false);
                return;
            }
        }
        if (data instanceof CategoryEmptyError && Utils.isOffline(getContext())) {
            mEmptyMessage.setText(R.string.mobile_net_offline);
        } else {
            mEmptyMessage.setText(data != null ? data.getMessage() : "");
        }
        if (data != null && data.getActionText() != null) {
            mEmptyButton.setText(data.getActionText());
            mEmptyButton.setOnClickListener(v -> data.onAction());
            mEmptyButton.setVisibility(View.VISIBLE);
        } else {
            mEmptyButton.setVisibility(View.GONE);
        }
        mEmptyContainer.setVisibility(View.VISIBLE);
    }

    @Override
    public void showProgressBar(boolean show) {
        if (mPresenterSyncedSectionId != mCurrentSectionId && !mPaginationInFlight) {
            if (!show && mSwipeRefreshing) {
                stopSwipeRefresh();
            }
            return;
        }
        if (!show) {
            mPaginationInFlight = false;
        }
        mProgressShowing = show;
        if (mProgressBar != null) {
            // While showing instant Rust cached shelves, keep content visible without a blocking
            // center spinner so cold-start feels immediate (Stale-While-Revalidate).
            boolean hideCenterSpinner = mSwipeRefreshing || (mShowingCachedSnapshot && !isEmpty());
            mProgressBar.setVisibility(show && !hideCenterSpinner ? View.VISIBLE : View.GONE);
        }
        if (!show) {
            boolean presenterIdle = mPresenter == null || !mPresenter.hasPendingActions();
            if (presenterIdle) {
                if (mShowingCachedSnapshot && !mAwaitingLiveSwrSwap && mShelfAdapter != null) {
                    if (mSwrRowReplaceIndex > 0) {
                        mShelfAdapter.trimToCount(mSwrRowReplaceIndex);
                    }
                    mShowingCachedSnapshot = false;
                    mCachedSnapshotSectionId = -1;
                    mCachedSnapshotFingerprint = 0L;
                } else if (mAwaitingLiveSwrSwap) {
                    mAwaitingLiveSwrSwap = false;
                }
            }
            stopSwipeRefresh();
            showFriendlyEmptyStateIfNeeded();
        }
    }

    /** Shows helpful guidance + Sign-in CTA instead of a blank screen on empty local/auth tabs. */
    private void showFriendlyEmptyStateIfNeeded() {
        if (mEmptyContainer == null || mEmptyMessage == null || mEmptyButton == null
                || !isEmpty() || mEmptyContainer.getVisibility() == View.VISIBLE
                || getContext() == null) {
            return;
        }
        boolean signedIn = MediaServiceManager.instance().getSelectedAccount() != null;
        if (mCurrentSectionId == MediaGroup.TYPE_NOTIFICATIONS) {
            mEmptyMessage.setText(signedIn
                    ? R.string.mobile_empty_notifications_none
                    : R.string.mobile_empty_notifications_guest);
            configureEmptySignInButton(!signedIn);
            mEmptyContainer.setVisibility(View.VISIBLE);
        } else if (mCurrentSectionId == MediaGroup.TYPE_HISTORY) {
            mEmptyMessage.setText(signedIn
                    ? R.string.mobile_empty_history_none
                    : R.string.mobile_empty_history_guest);
            configureEmptySignInButton(!signedIn);
            mEmptyContainer.setVisibility(View.VISIBLE);
        }
    }

    private void configureEmptySignInButton(boolean showSignIn) {
        if (showSignIn && getContext() != null) {
            mEmptyButton.setText(R.string.mobile_empty_signin_cta);
            mEmptyButton.setOnClickListener(v -> SignInPresenter.instance(getContext()).start());
            mEmptyButton.setVisibility(View.VISIBLE);
        } else {
            mEmptyButton.setVisibility(View.GONE);
        }
    }

    private void updateNotificationsBadge() {
        if (mNotificationsBadge != null && getContext() != null) {
            mNotificationsBadge.setVisibility(
                    MobileNotificationPrefs.hasUnread(getContext()) ? View.VISIBLE : View.GONE);
        }
    }

    private void triggerLiveNotificationsRefresh() {
        if (getContext() == null) {
            stopSwipeRefresh();
            return;
        }
        NotificationLiveRefresher.refreshAsync(getContext(), updated -> {
            if (!isAdded()) {
                return;
            }
            stopSwipeRefresh();
            if (updated && mCurrentSectionId == MediaGroup.TYPE_NOTIFICATIONS && mPresenter != null) {
                mPresenter.refresh(false);
            }
            updateNotificationsBadge();
        });
    }

    private static boolean isCacheableRowSection(int sectionId) {
        return sectionId == MediaGroup.TYPE_HOME
                || sectionId == MediaGroup.TYPE_MUSIC
                || sectionId == MediaGroup.TYPE_NEWS
                || sectionId == MediaGroup.TYPE_GAMING
                || sectionId == MediaGroup.TYPE_SPORTS
                || sectionId == MediaGroup.TYPE_LIVE
                || sectionId == MediaGroup.TYPE_TRENDING
                || sectionId == MediaGroup.TYPE_USER_PLAYLISTS;
    }

    private static boolean isCacheableGridSection(int sectionId) {
        return sectionId == MediaGroup.TYPE_SUBSCRIPTIONS
                || sectionId == MediaGroup.TYPE_HISTORY
                || sectionId == MediaGroup.TYPE_CHANNEL_UPLOADS
                || sectionId == MediaGroup.TYPE_USER_PLAYLISTS
                || sectionId == MediaGroup.TYPE_MY_VIDEOS;
    }

    private static boolean requiresSignedInAccount(int sectionId) {
        return sectionId == MediaGroup.TYPE_SUBSCRIPTIONS
                || sectionId == MediaGroup.TYPE_HISTORY
                || sectionId == MediaGroup.TYPE_CHANNEL_UPLOADS
                || sectionId == MediaGroup.TYPE_USER_PLAYLISTS
                || sectionId == MediaGroup.TYPE_MY_VIDEOS;
    }

    private static boolean isLocalDynamicSection(int sectionId) {
        return sectionId == MediaGroup.TYPE_NOTIFICATIONS
                || sectionId == MediaGroup.TYPE_PLAYBACK_QUEUE
                || sectionId == MediaGroup.TYPE_BLOCKED_CHANNELS;
    }

    private String accountTag() {
        Account acc = MediaServiceManager.instance().getSelectedAccount();
        if (acc == null) {
            return "guest";
        }
        String identity = acc.getId()
                + "\0" + (acc.getEmail() != null ? acc.getEmail() : "")
                + "\0" + (acc.getName() != null ? acc.getName() : "");
        byte[] bytes = identity.getBytes(UTF_8);
        long hash = 0xcbf29ce484222325L;
        for (byte b : bytes) {
            hash ^= (b & 0xffL);
            hash *= 0x100000001b3L;
        }
        return "acct_" + Long.toHexString(hash);
    }

    private String cacheKeyForSection(int sectionId, String acctTag) {
        return "sec_" + sectionId + "_" + acctTag;
    }

    private void scheduleIdlePrefetch() {
        if (getContext() == null || !isAdded() || mSections.isEmpty()) {
            return;
        }
        boolean signedIn = MediaServiceManager.instance().getSelectedAccount() != null;
        mPrefetcher.scheduleIfNeeded(getContext(), accountTag(), signedIn, isHideShorts(),
                new ArrayList<>(mSections), mCurrentSectionId);
    }

    private void tryRestoreCachedShelves(int sectionId) {
        if (getContext() == null || mShelfAdapter == null || mShelfAdapter.getItemCount() > 0) {
            return;
        }
        final String expectedAcctTag = accountTag();
        final String key = cacheKeyForSection(sectionId, expectedAcctTag);
        RustFeedCache.loadShelvesAsync(getContext(), key, (shelves, ageMs, decodeUs) -> {
            if (!isAdded() || mShelfAdapter == null || mCurrentSectionId != sectionId
                    || !expectedAcctTag.equals(accountTag())
                    || mShelfAdapter.getItemCount() > 0 || shelves == null || shelves.isEmpty()) {
                return;
            }
            for (VideoGroup g : shelves) {
                mShelfAdapter.appendGroup(g);
            }
            if (mShelfAdapter.getItemCount() == 0) {
                return;
            }
            mShowingCachedSnapshot = true;
            mAwaitingLiveSwrSwap = true;
            mCachedSnapshotSectionId = sectionId;
            mCachedSnapshotFingerprint = TubeTubeRustBridge.feedFingerprintGroups(shelves);
            hideEmptyMessage();
            if (mProgressBar != null) {
                mProgressBar.setVisibility(View.GONE);
            }
            Log.i("TubeTubeSWR", "Instant Rust L2 ROW cache restored section=" + sectionId
                    + " shelves=" + shelves.size() + " decodeUs=" + decodeUs + " ageMs=" + ageMs);
        });
    }

    private void tryRestoreCachedGrid(int sectionId) {
        if (getContext() == null || mGridAdapter == null || mGridAdapter.getItemCount() > 0) {
            return;
        }
        final String expectedAcctTag = accountTag();
        final String key = cacheKeyForSection(sectionId, expectedAcctTag);
        RustFeedCache.loadGridAsync(getContext(), key, (videos, ageMs, decodeUs) -> {
            if (!isAdded() || mGridAdapter == null || mCurrentSectionId != sectionId
                    || !expectedAcctTag.equals(accountTag())
                    || mGridAdapter.getItemCount() > 0 || videos == null || videos.isEmpty()) {
                return;
            }
            List<Video> clean = filterVideos(videos);
            if (clean == null || clean.isEmpty()) {
                return;
            }
            mShowingCachedSnapshot = true;
            mAwaitingLiveSwrSwap = true;
            mCachedSnapshotSectionId = sectionId;
            mCachedSnapshotFingerprint = TubeTubeRustBridge.feedFingerprintVideos(clean);
            hideEmptyMessage();
            mGridAdapter.setVideos(clean);
            if (mProgressBar != null) {
                mProgressBar.setVisibility(View.GONE);
            }
            Log.i("TubeTubeSWR", "Instant Rust L2 GRID cache restored section=" + sectionId
                    + " videos=" + clean.size() + " decodeUs=" + decodeUs + " ageMs=" + ageMs);
        });
    }

    private void recordLiveShelfForCache(VideoGroup group) {
        for (int i = 0; i < mLiveShelvesForCache.size(); i++) {
            if (mLiveShelvesForCache.get(i).getId() == group.getId()) {
                mLiveShelvesForCache.set(i, group);
                scheduleShelvesCacheFlush();
                return;
            }
        }
        if (mLiveShelvesForCache.size() < 10) {
            mLiveShelvesForCache.add(group);
            scheduleShelvesCacheFlush();
        }
    }

    private void recordLiveGridForCache(List<Video> videos) {
        if (videos == null || videos.isEmpty()) {
            return;
        }
        String acctTag = accountTag();
        int sectionId = mCurrentSectionId;
        mLiveGridForCache = new ArrayList<>(videos);
        long fp = TubeTubeRustBridge.feedFingerprintVideos(mLiveGridForCache);
        mMemoryCache.putGrid(acctTag, sectionId, mLiveGridForCache, fp, null, System.currentTimeMillis());
        if (isCacheableGridSection(sectionId)) {
            mPendingGridCacheSectionId = sectionId;
            mPendingGridCacheAccountTag = acctTag;
            mCacheHandler.removeCallbacks(mFlushGridCache);
            mCacheHandler.postDelayed(mFlushGridCache, 500);
        }
    }

    private void scheduleShelvesCacheFlush() {
        mPendingShelvesCacheSectionId = mCurrentSectionId;
        mPendingShelvesCacheAccountTag = accountTag();
        mCacheHandler.removeCallbacks(mFlushShelvesCache);
        mCacheHandler.postDelayed(mFlushShelvesCache, 600);
    }

    private final Runnable mFlushShelvesCache = () -> {
        int targetSection = mPendingShelvesCacheSectionId;
        String targetAcct = mPendingShelvesCacheAccountTag;
        if (getContext() == null || mLiveShelvesForCache.isEmpty()
                || targetSection != mCurrentSectionId
                || targetAcct == null || !targetAcct.equals(accountTag())) {
            return;
        }
        List<VideoGroup> snap = new ArrayList<>(mLiveShelvesForCache);
        long fp = TubeTubeRustBridge.feedFingerprintGroups(snap);
        long now = System.currentTimeMillis();
        mMemoryCache.putRows(targetAcct, targetSection, snap, fp, null, now);
        if (isCacheableRowSection(targetSection)) {
            RustFeedCache.saveShelvesUnifiedAsync(
                    getContext(), null, cacheKeyForSection(targetSection, targetAcct), snap, fp, now);
        }
    };

    private final Runnable mFlushGridCache = () -> {
        int targetSection = mPendingGridCacheSectionId;
        String targetAcct = mPendingGridCacheAccountTag;
        if (getContext() == null || mLiveGridForCache == null || mLiveGridForCache.isEmpty()
                || targetSection != mCurrentSectionId
                || targetAcct == null || !targetAcct.equals(accountTag())
                || !isCacheableGridSection(targetSection)) {
            return;
        }
        List<Video> snap = mLiveGridForCache;
        mLiveGridForCache = null; // Release duplicate reference immediately after handing off.
        RustFeedCache.saveGridUnifiedAsync(
                getContext(), null, cacheKeyForSection(targetSection, targetAcct),
                snap, 0L, System.currentTimeMillis());
    };

    private void stopSwipeRefresh() {
        mSwipeRefreshing = false;
        if (mSwipeRefresh != null) {
            mSwipeRefresh.setRefreshing(false);
        }
    }

    @Override
    public boolean isProgressBarShowing() {
        return mProgressShowing;
    }

    @Override
    public void focusOnContent() {
    }

    @Override
    public boolean isEmpty() {
        return (mGridAdapter == null || mGridAdapter.getItemCount() == 0)
                && (mShelfAdapter == null || mShelfAdapter.getItemCount() == 0)
                && (mSettingsAdapter == null || mSettingsAdapter.getItemCount() == 0);
    }

    @Override
    public void updateBadge() {
        updateAccountIcon();
    }

    private void setupContentForType(int type) {
        if (mContentList == null) {
            return;
        }
        hideEmptyMessage();
        mContentList.clearOnScrollListeners();
        // Detach the previous adapter & swap to a type-dedicated RecycledViewPool BEFORE swapping
        // LayoutManager/Adapter so ViewHolders from VideoCardAdapter, ShelfAdapter, and
        // SettingsItemAdapter reuse cleanly across tab switches without ever colliding.
        mContentList.setAdapter(null);
        if (type == BrowseSection.TYPE_ROW) {
            mContentList.setRecycledViewPool(mShelfOuterPool);
            mShelfAdapter = new ShelfAdapter(mShelfCardWidth, mVideoClick, mVideoLongClick,
                    mShelfScrollEnd, isHideShorts(), mShelfCardPool);
            mGridAdapter = null;
            mSettingsAdapter = null;
            mContentList.setLayoutManager(new LinearLayoutManager(getContext()));
            mContentList.setAdapter(mShelfAdapter);
        } else if (type == BrowseSection.TYPE_SETTINGS_GRID) {
            mContentList.setRecycledViewPool(mSettingsPool);
            mShelfAdapter = null;
            mGridAdapter = null;
        } else {
            mContentList.setRecycledViewPool(mGridCardPool);
            mGridAdapter = new VideoCardAdapter(mGridCardWidth, mVideoClick, mVideoLongClick);
            mShelfAdapter = null;
            mSettingsAdapter = null;
            mContentList.setLayoutManager(new GridLayoutManager(getContext(), mGridSpan));
            mContentList.setAdapter(mGridAdapter);
            mContentList.addOnScrollListener(mGridScrollListener);
        }
    }

    /**
     * YouTube-style Back navigation: if the user is on any non-Home section (History,
     * Subscriptions, Library, Music, News, Notifications, etc.), jump smoothly back to Home
     * instead of closing the app. Returns true if Back was consumed.
     */
    public boolean handleBackToHome() {
        if (mCurrentSectionId != MediaGroup.TYPE_HOME) {
            int homeIdx = indexOfSectionId(MediaGroup.TYPE_HOME);
            if (homeIdx >= 0) {
                selectSection(homeIdx, true);
                return true;
            }
        }
        return false;
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        mGridSpan = getResources().getInteger(R.integer.mobile_feed_span);
        mGridCardWidth = getResources().getDisplayMetrics().widthPixels / mGridSpan;
        if (mContentList != null && mContentList.getLayoutManager() instanceof GridLayoutManager) {
            ((GridLayoutManager) mContentList.getLayoutManager()).setSpanCount(mGridSpan);
        }
        if (mGridAdapter != null) {
            mGridAdapter.setCardWidth(mGridCardWidth);
        }
        mShelfCardWidth = getResources().getDisplayMetrics().widthPixels
                * getResources().getInteger(R.integer.mobile_shelf_card_percent) / 100;
        if (mShelfAdapter != null) {
            mShelfAdapter.setCardWidth(mShelfCardWidth);
        }
    }

    private final VideoCardAdapter.OnVideoAction mVideoClick = video -> {
        if (mPresenter == null) {
            return;
        }
        if (!mPresenter.isMultiGridChannelUploadsSection()) {
            mPresenter.onVideoItemSelected(video);
        }
        mPresenter.onVideoItemClicked(video);
    };

    private final VideoCardAdapter.OnVideoAction mVideoLongClick = video -> {
        if (mPresenter != null) {
            mPresenter.onVideoItemLongClicked(video);
        }
    };

    private final ShelfAdapter.OnShelfScrollEnd mShelfScrollEnd = last -> {
        if (mPresenter != null && last != null) {
            // Track pagination progress independently so L1-restored sections do not spoof
            // mPresenterSyncedSectionId and break pull-to-refresh on the visible tab.
            mPaginationInFlight = true;
            mPresenter.onScrollEnd(last);
        }
    };

    private final RecyclerView.OnScrollListener mGridScrollListener = new RecyclerView.OnScrollListener() {
        @Override
        public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
            if (dy <= 0 || mProgressShowing || mGridAdapter == null) {
                return;
            }
            if (mPresenter == null || mPresenter.hasPendingActions()) {
                return;
            }
            RecyclerView.LayoutManager lm = recyclerView.getLayoutManager();
            if (!(lm instanceof GridLayoutManager)) {
                return;
            }
            int lastVisible = ((GridLayoutManager) lm).findLastVisibleItemPosition();
            if (lastVisible >= mGridAdapter.getItemCount() - 4) {
                Video last = mGridAdapter.getLast();
                if (last != null) {
                    if (last.getGroup() == null && mCurrentGridGroup != null) {
                        last.setGroup(mCurrentGridGroup);
                    }
                    mPaginationInFlight = true;
                    mPresenter.onScrollEnd(last);
                }
            }
        }
    };

    private void hideEmptyMessage() {
        if (mEmptyContainer != null) {
            mEmptyContainer.setVisibility(View.GONE);
        }
    }
}
