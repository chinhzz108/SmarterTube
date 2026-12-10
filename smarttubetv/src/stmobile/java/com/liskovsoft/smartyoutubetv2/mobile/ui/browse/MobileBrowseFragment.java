package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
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
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileNotificationPrefs;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileShortsPrefs;
import com.liskovsoft.smartyoutubetv2.tv.R;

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
            MediaGroup.TYPE_MUSIC,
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
    private final List<VideoGroup> mLiveShelvesForCache = new ArrayList<>();
    private final Handler mCacheHandler = new Handler(Looper.getMainLooper());
    private boolean mShowingCachedSnapshot;
    private int mCachedSnapshotSectionId = -1;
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
        updateAccountIcon();

        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        mGridSpan = getResources().getInteger(R.integer.mobile_feed_span);
        mGridCardWidth = screenWidth / mGridSpan;
        mShelfCardWidth = screenWidth * getResources().getInteger(R.integer.mobile_shelf_card_percent) / 100;

        mContentList.setItemViewCacheSize(8);

        setupKakashiBottomNav(view);

        mSwipeRefresh.setColorSchemeResources(R.color.brand_accent);
        mSwipeRefresh.setProgressBackgroundColorSchemeResource(R.color.mobile_surface);
        mSwipeRefresh.setOnRefreshListener(() -> {
            if (mPresenter == null || mSettingsAdapter != null) {
                stopSwipeRefresh();
                return;
            }
            mSwipeRefreshing = true;
            if (mCurrentSectionId == MediaGroup.TYPE_NOTIFICATIONS && getContext() != null) {
                triggerLiveNotificationsRefresh();
                return;
            }
            mPresenter.refresh(false);
        });

        mPresenter = BrowsePresenter.instance(getContext());
        mPresenter.setView(this);
        mPresenter.onViewInitialized();
    }

    @Override
    public void onResume() {
        super.onResume();
        updateNotificationsBadge();
        if (mPresenter != null) {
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
    public void onDestroy() {
        super.onDestroy();
        mCacheHandler.removeCallbacks(mFlushShelvesCache);
        MediaServiceManager.instance().removeAccountListener(this);
        if (mPresenter != null) {
            mPresenter.onViewDestroyed();
        }
    }

    @Override
    public void onAccountChanged(Account account) {
        updateAccountIcon();
    }

    private void updateAccountIcon() {
        if (mAccountView == null) {
            return;
        }
        Account current = MediaServiceManager.instance().getSelectedAccount();
        if (current != null && current.getAvatarImageUrl() != null) {
            ImageViewCompat.setImageTintList(mAccountView, null);
            Glide.with(this)
                    .load(current.getAvatarImageUrl())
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
            return isHideShorts() ? MediaGroup.TYPE_MUSIC : MediaGroup.TYPE_SHORTS;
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
        if (mSectionSelected || mSections.isEmpty()) {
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
        mSections.clear();
        mSectionSelected = false;
        mCurrentSectionId = -1;
        rebuildSectionPills();
    }

    @Override
    public void selectSection(int index, boolean focusOnContent) {
        if (index < 0 || index >= mSections.size()) {
            return;
        }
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
        boolean changed = mCurrentSectionId != section.getId();
        mCurrentSectionId = section.getId();
        mSectionSelected = true;
        mShowingCachedSnapshot = false;
        mCachedSnapshotSectionId = -1;
        mLiveShelvesForCache.clear();
        mCacheHandler.removeCallbacks(mFlushShelvesCache);
        updateBottomNavSelection(section.getId());
        rebuildSectionPills();
        if (mToolbarTitle != null) {
            mToolbarTitle.setText(section.getTitle());
        }
        setupContentForType(section.getType());
        if (section.getType() == BrowseSection.TYPE_ROW && isCacheableRowSection(section.getId())) {
            tryRestoreCachedShelves(section.getId());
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
            mPresenter.onSectionFocused(section.getId());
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
        if (targetId == MediaGroup.TYPE_MUSIC && isHideShorts()) {
            return isBottomNavTabSelected(1, mCurrentSectionId);
        }
        if (targetId == MediaGroup.TYPE_USER_PLAYLISTS) {
            return isBottomNavTabSelected(3, mCurrentSectionId);
        }
        return false;
    }

    private int resolveSectionIndex(int targetId) {
        int sectionIndex;
        if (targetId == MediaGroup.TYPE_MUSIC) {
            sectionIndex = findPublicExploreSectionIndex();
        } else {
            sectionIndex = indexOfSectionId(targetId);
        }
        if (sectionIndex < 0 && targetId == MediaGroup.TYPE_SHORTS) {
            sectionIndex = findPublicExploreSectionIndex();
        }
        // Library tab falls back to History if Playlists isn't available (e.g. signed-out).
        if (sectionIndex < 0 && targetId == MediaGroup.TYPE_USER_PLAYLISTS) {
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

    /** Rebuilds the compact horizontal Kakashi pill strip for all non-settings feed sections. */
    private void rebuildSectionPills() {
        if (mSectionPillsContainer == null || mSectionStrip == null || getContext() == null) {
            return;
        }
        mSectionPillsContainer.removeAllViews();
        float density = getResources().getDisplayMetrics().density;
        int padH = Math.round(14 * density);
        int padV = Math.round(7 * density);
        int gap = Math.round(8 * density);
        int activeTextColor = ContextCompat.getColor(getContext(), R.color.brand_accent_on);
        int idleTextColor = ContextCompat.getColor(getContext(), R.color.mobile_text_primary);

        View selectedPill = null;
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
                    || id == MediaGroup.TYPE_USER_PLAYLISTS) {
                continue;
            }
            final int sectionIdx = i;
            boolean selected = section.getId() == mCurrentSectionId;
            TextView pill = new TextView(getContext());
            pill.setText(section.getTitle());
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            pill.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
            pill.setBackgroundResource(R.drawable.bg_sort_chip);
            pill.setPadding(padH, padV, padH, padV);
            pill.setSelected(selected);
            pill.setTextColor(selected ? activeTextColor : idleTextColor);
            pill.setSingleLine(true);
            pill.setOnClickListener(v -> {
                KakashiMotion.hapticTick(v);
                if (section.getId() == mCurrentSectionId && mContentList != null) {
                    mContentList.smoothScrollToPosition(0);
                } else {
                    selectSection(sectionIdx, true);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(gap);
            mSectionPillsContainer.addView(pill, lp);
            if (selected) {
                selectedPill = pill;
            }
            shown++;
        }

        mSectionStrip.setVisibility(shown > 1 ? View.VISIBLE : View.GONE);
        if (selectedPill != null) {
            final View target = selectedPill;
            mSectionStrip.post(() -> {
                int scrollX = target.getLeft() - (mSectionStrip.getWidth() - target.getWidth()) / 2;
                mSectionStrip.smoothScrollTo(Math.max(0, scrollX), 0);
            });
        }
    }

    /** Subtle Kakashi crossfade + upward glide when switching feeds so transitions feel fluid. */
    private void animateSectionTransition() {
        float shift = 14f * getResources().getDisplayMetrics().density;
        mContentList.animate().cancel();
        mContentList.setAlpha(0f);
        mContentList.setTranslationY(shift);
        mContentList.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220)
                .setInterpolator(KakashiMotion.SMOOTH_DECEL)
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

        // Slot #2 shows Shorts on standard GitHub builds and Explore on no-Shorts personal builds.
        if (mNavIcons[1] != null) {
            mNavIcons[1].setImageResource(isHideShorts()
                    ? R.drawable.ic_nav_explore : R.drawable.ic_shorts_nav_shorts);
        }
        if (mNavLabels[1] != null) {
            mNavLabels[1].setText(isHideShorts()
                    ? R.string.mobile_nav_explore : R.string.header_shorts);
        }

        for (int i = 0; i < mNavTabs.length; i++) {
            final int tabIdx = i;
            if (mNavTabs[i] != null) {
                mNavTabs[i].setOnClickListener(v -> onBottomNavTabPicked(tabIdx));
            }
        }

        // Swipe horizontally right across the bottom bar to cycle smoothly between main tabs.
        final int slop = ViewConfiguration.get(root.getContext()).getScaledTouchSlop();
        final float[] downX = new float[1];
        final boolean[] swiped = new boolean[1];
        mBottomNavBar.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX[0] = e.getX();
                    swiped[0] = false;
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (!swiped[0] && Math.abs(e.getX() - downX[0]) > slop * 3.2f) {
                        swiped[0] = true;
                        stepBottomNavTab(e.getX() < downX[0] ? 1 : -1);
                        return true;
                    }
                    return swiped[0];
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    boolean wasSwiped = swiped[0];
                    swiped[0] = false;
                    return wasSwiped;
                default:
                    return false;
            }
        });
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
        int sectionIndex;
        if (targetId == MediaGroup.TYPE_MUSIC) {
            sectionIndex = findPublicExploreSectionIndex();
        } else {
            sectionIndex = indexOfSectionId(targetId);
        }
        if (sectionIndex < 0 && targetId == MediaGroup.TYPE_SHORTS) {
            sectionIndex = findPublicExploreSectionIndex();
        }
        // Library tab falls back to History if Playlists isn't available (e.g. signed-out).
        if (sectionIndex < 0 && targetId == MediaGroup.TYPE_USER_PLAYLISTS) {
            sectionIndex = indexOfSectionId(MediaGroup.TYPE_HISTORY);
        }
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
        if (tabIdx == 1 && isHideShorts()) {
            return sectionId == MediaGroup.TYPE_GAMING || sectionId == MediaGroup.TYPE_TRENDING
                    || sectionId == MediaGroup.TYPE_LIVE || sectionId == MediaGroup.TYPE_NEWS
                    || sectionId == MediaGroup.TYPE_SPORTS || sectionId == MediaGroup.TYPE_KIDS_HOME;
        }
        if (tabId == MediaGroup.TYPE_USER_PLAYLISTS) {
            return sectionId == MediaGroup.TYPE_HISTORY || sectionId == MediaGroup.TYPE_PLAYBACK_QUEUE;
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
        // Drop Shorts shelves only when Hide Shorts is enabled.
        if (isHideShorts() && group.isShorts()) {
            return;
        }
        switch (group.getAction()) {
            case VideoGroup.ACTION_REPLACE:
                if (mShelfAdapter != null) mShelfAdapter.clear();
                if (mGridAdapter != null) mGridAdapter.clear();
                hideEmptyMessage();
                if (!group.isEmpty() && mGridAdapter != null) {
                    mGridAdapter.setVideos(filterVideos(group.getVideos()));
                }
                break;
            case VideoGroup.ACTION_REMOVE:
            case VideoGroup.ACTION_REMOVE_AUTHOR:
                if (mGridAdapter != null) mGridAdapter.remove(group.getVideos());
                if (mShelfAdapter != null) mShelfAdapter.removeVideos(group.getVideos());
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
                        mShelfAdapter.clear();
                        mShowingCachedSnapshot = false;
                        mCachedSnapshotSectionId = -1;
                        mLiveShelvesForCache.clear();
                    }
                    mShelfAdapter.appendGroup(group);
                    if (isCacheableRowSection(mCurrentSectionId)) {
                        recordLiveShelfForCache(group);
                    }
                } else if (mGridAdapter != null) {
                    mGridAdapter.setVideos(clean);
                }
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
        mContentList.setLayoutManager(new LinearLayoutManager(getContext()));
        mContentList.setAdapter(mSettingsAdapter);
    }

    @Override
    public void clearSection(BrowseSection section) {
        if (mShelfAdapter != null) mShelfAdapter.clear();
        if (mGridAdapter != null) mGridAdapter.clear();
    }

    @Override
    public void selectSectionItem(int index) {
    }

    @Override
    public void selectSectionItem(Video item) {
    }

    @Override
    public void showError(ErrorFragmentData data) {
        if (mEmptyContainer == null) {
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
        mProgressShowing = show;
        if (mProgressBar != null) {
            // While showing instant Rust cached shelves, keep content visible without a blocking
            // center spinner so cold-start feels immediate (Stale-While-Revalidate).
            boolean hideCenterSpinner = mSwipeRefreshing || (mShowingCachedSnapshot && !isEmpty());
            mProgressBar.setVisibility(show && !hideCenterSpinner ? View.VISIBLE : View.GONE);
        }
        if (!show) {
            stopSwipeRefresh();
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
                || sectionId == MediaGroup.TYPE_GAMING;
    }

    private String cacheKeyForSection(int sectionId) {
        Account acc = MediaServiceManager.instance().getSelectedAccount();
        String acctTag = acc != null && acc.getName() != null ? String.valueOf(acc.getName().hashCode()) : "guest";
        return "sec_" + sectionId + "_" + acctTag;
    }

    private void tryRestoreCachedShelves(int sectionId) {
        if (getContext() == null || mShelfAdapter == null || mShelfAdapter.getItemCount() > 0) {
            return;
        }
        final String key = cacheKeyForSection(sectionId);
        RustFeedCache.loadShelvesAsync(getContext(), key, (shelves, ageMs, decodeUs) -> {
            if (!isAdded() || mShelfAdapter == null || mCurrentSectionId != sectionId
                    || mShelfAdapter.getItemCount() > 0 || shelves == null || shelves.isEmpty()) {
                return;
            }
            mShowingCachedSnapshot = true;
            mCachedSnapshotSectionId = sectionId;
            hideEmptyMessage();
            for (VideoGroup g : shelves) {
                mShelfAdapter.appendGroup(g);
            }
            if (mProgressBar != null) {
                mProgressBar.setVisibility(View.GONE);
            }
            Log.i("TubeTubeSWR", "Instant Rust cache restored section=" + sectionId
                    + " shelves=" + shelves.size() + " decodeUs=" + decodeUs + " ageMs=" + ageMs);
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

    private void scheduleShelvesCacheFlush() {
        mCacheHandler.removeCallbacks(mFlushShelvesCache);
        mCacheHandler.postDelayed(mFlushShelvesCache, 600);
    }

    private final Runnable mFlushShelvesCache = () -> {
        if (getContext() == null || mLiveShelvesForCache.isEmpty() || !isCacheableRowSection(mCurrentSectionId)) {
            return;
        }
        RustFeedCache.saveShelvesAsync(
                getContext(), cacheKeyForSection(mCurrentSectionId), new ArrayList<>(mLiveShelvesForCache));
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
        hideEmptyMessage();
        mContentList.clearOnScrollListeners();
        if (type == BrowseSection.TYPE_ROW) {
            mShelfAdapter = new ShelfAdapter(mShelfCardWidth, mVideoClick, mVideoLongClick,
                    mShelfScrollEnd, isHideShorts());
            mGridAdapter = null;
            mSettingsAdapter = null;
            mContentList.setLayoutManager(new LinearLayoutManager(getContext()));
            mContentList.setAdapter(mShelfAdapter);
        } else if (type == BrowseSection.TYPE_SETTINGS_GRID) {
            mShelfAdapter = null;
            mGridAdapter = null;
        } else {
            mGridAdapter = new VideoCardAdapter(mGridCardWidth, mVideoClick, mVideoLongClick);
            mShelfAdapter = null;
            mSettingsAdapter = null;
            mContentList.setLayoutManager(new GridLayoutManager(getContext(), mGridSpan));
            mContentList.setAdapter(mGridAdapter);
            mContentList.addOnScrollListener(mGridScrollListener);
        }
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
            mPresenter.onScrollEnd(last);
        }
    };

    private final RecyclerView.OnScrollListener mGridScrollListener = new RecyclerView.OnScrollListener() {
        @Override
        public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
            if (dy <= 0 || mProgressShowing || mGridAdapter == null) {
                return;
            }
            RecyclerView.LayoutManager lm = recyclerView.getLayoutManager();
            if (!(lm instanceof GridLayoutManager)) {
                return;
            }
            int lastVisible = ((GridLayoutManager) lm).findLastVisibleItemPosition();
            if (lastVisible >= mGridAdapter.getItemCount() - 4) {
                Video last = mGridAdapter.getLast();
                if (last != null && mPresenter != null) {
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
