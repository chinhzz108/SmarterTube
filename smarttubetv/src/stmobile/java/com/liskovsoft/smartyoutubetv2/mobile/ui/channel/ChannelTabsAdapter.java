package com.liskovsoft.smartyoutubetv2.mobile.ui.channel;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;
import com.liskovsoft.smartyoutubetv2.mobile.ui.browse.ShelfAdapter;
import com.liskovsoft.smartyoutubetv2.mobile.ui.browse.VideoCardAdapter;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ViewPager2 adapter for the phone Channel screen.
 *
 * Supports two page types:
 * <ul>
 *   <li>{@link #VIEW_TYPE_SHELVES}: used by the YouTube-style Home tab, rendering each channel
 *       section (Uploads, Popular, Live, Playlists, custom rows) as a titled horizontal shelf via
 *       {@link ShelfAdapter}.</li>
 *   <li>{@link #VIEW_TYPE_GRID}: used by Videos, Shorts, Live, Playlists, and in-channel Search,
 *       rendering a vertical {@link VideoCardAdapter} grid (1 full-width video/row on portrait
 *       phones; compact 3+ column 9:16 grid for Shorts) with per-tab pagination, loading spinner,
 *       and empty-state label.</li>
 * </ul>
 */
public class ChannelTabsAdapter extends RecyclerView.Adapter<ChannelTabsAdapter.ViewHolder> {
    public interface OnTabScrollEnd {
        void onTabScrollEnd(Video lastVideo);
    }

    private static final int VIEW_TYPE_SHELVES = 0;
    private static final int VIEW_TYPE_GRID = 1;
    private static final long STABLE_ID_SEARCH = 100L;
    private static final long STABLE_ID_FALLBACK_BASE = 1000L;
    private static final Object PAYLOAD_STATE = new Object();
    private static final Object PAYLOAD_LAYOUT = new Object();

    private int mWidthPx;
    private int mSpan;
    private int mShelfCardWidthPx;
    private final boolean mHideShorts;
    private final VideoCardAdapter.OnVideoAction mClick;
    private final VideoCardAdapter.OnVideoAction mLongClick;
    private final OnTabScrollEnd mScrollEnd;
    private final List<TabPage> mPages = new ArrayList<>();
    private final Set<Integer> mHomeShelfIds = new HashSet<>();
    private final RecyclerView.RecycledViewPool mGridPool = new RecyclerView.RecycledViewPool();
    private long mNextFallbackId = STABLE_ID_FALLBACK_BASE;

    private static final class TabPage {
        final long stableId;
        final int tabType;
        int groupId;
        String title;
        @Nullable
        final VideoCardAdapter gridAdapter;
        @Nullable
        final ShelfAdapter shelfAdapter;
        @Nullable
        VideoGroup group;
        boolean loading;
        boolean emptyConfirmed;
        final Set<String> seenKeys = new HashSet<>();

        TabPage(long stableId, int tabType, String title,
                @Nullable VideoCardAdapter gridAdapter,
                @Nullable ShelfAdapter shelfAdapter) {
            this.stableId = stableId;
            this.tabType = tabType;
            this.title = title != null ? title : "";
            this.gridAdapter = gridAdapter;
            this.shelfAdapter = shelfAdapter;
        }

        boolean isShelves() {
            return shelfAdapter != null;
        }

        boolean isShortsTab() {
            return tabType == ChannelTabsPolicy.TAB_SHORTS
                    || (group != null && group.isShorts());
        }

        int itemCount() {
            if (shelfAdapter != null) {
                return shelfAdapter.getItemCount();
            }
            return gridAdapter != null ? gridAdapter.getItemCount() : 0;
        }
    }

    /**
     * @param widthPx the grid's width; each grid tab's card width is {@code widthPx / spanFor(tab)}
     * @param span the base column count ({@code R.integer.mobile_feed_span}: 1 col on phone portrait)
     * @param shelfCardWidthPx card width for horizontal shelves inside the Home tab
     * @param hideShorts whether Shorts tabs and shelves are suppressed
     */
    public ChannelTabsAdapter(int widthPx, int span, int shelfCardWidthPx, boolean hideShorts,
                              VideoCardAdapter.OnVideoAction click,
                              VideoCardAdapter.OnVideoAction longClick,
                              OnTabScrollEnd scrollEnd) {
        mWidthPx = Math.max(1, widthPx);
        mSpan = Math.max(1, span);
        mShelfCardWidthPx = Math.max(1, shelfCardWidthPx);
        mHideShorts = hideShorts;
        mClick = click;
        mLongClick = longClick;
        mScrollEnd = scrollEnd;
        setHasStableIds(true);
    }

    /** Populates the canonical YouTube channel tabs (Home / Videos / [Shorts] / Live / Playlists). */
    public void initStandardTabs(String homeTitle, String videosTitle, String shortsTitle,
                                 String liveTitle, String playlistsTitle) {
        mPages.clear();
        mHomeShelfIds.clear();
        int[] order = ChannelTabsPolicy.buildStandardTabOrder(mHideShorts);
        for (int tabType : order) {
            String title = titleForStandardTab(tabType, homeTitle, videosTitle, shortsTitle,
                    liveTitle, playlistsTitle);
            if (tabType == ChannelTabsPolicy.TAB_HOME) {
                ShelfAdapter.OnShelfScrollEnd shelfEnd = mScrollEnd != null
                        ? mScrollEnd::onTabScrollEnd
                        : null;
                ShelfAdapter shelfAdapter = new ShelfAdapter(
                        mShelfCardWidthPx, mClick, mLongClick, shelfEnd, mHideShorts);
                mPages.add(new TabPage(tabType, tabType, title, null, shelfAdapter));
            } else {
                boolean isShorts = tabType == ChannelTabsPolicy.TAB_SHORTS;
                VideoCardAdapter adapter = createGridAdapter(isShorts);
                mPages.add(new TabPage(tabType, tabType, title, adapter, null));
            }
        }
        notifyDataSetChanged();
    }

    private static String titleForStandardTab(int tabType, String homeTitle, String videosTitle,
                                              String shortsTitle, String liveTitle,
                                              String playlistsTitle) {
        switch (tabType) {
            case ChannelTabsPolicy.TAB_HOME:
                return homeTitle;
            case ChannelTabsPolicy.TAB_VIDEOS:
                return videosTitle;
            case ChannelTabsPolicy.TAB_SHORTS:
                return shortsTitle;
            case ChannelTabsPolicy.TAB_LIVE:
                return liveTitle;
            case ChannelTabsPolicy.TAB_PLAYLISTS:
                return playlistsTitle;
            default:
                return "";
        }
    }

    private VideoCardAdapter createGridAdapter(boolean isShorts) {
        VideoCardAdapter adapter = new VideoCardAdapter(cardWidthFor(isShorts), mClick, mLongClick);
        adapter.setAdaptiveStyles(true);
        adapter.setVerticalShorts(isShorts);
        return adapter;
    }

    /** Appends (or updates) a horizontal shelf row on the Home tab. */
    public void appendHomeShelf(VideoGroup group) {
        if (group == null || group.isEmpty()) {
            return;
        }
        if (mHideShorts && group.isShorts()) {
            return;
        }
        int idx = indexOfTabType(ChannelTabsPolicy.TAB_HOME);
        if (idx < 0) {
            return;
        }
        TabPage home = mPages.get(idx);
        if (home.shelfAdapter == null) {
            return;
        }
        home.shelfAdapter.appendGroup(group);
        if (group.getId() != 0) {
            mHomeShelfIds.add(group.getId());
        }
        if (home.itemCount() > 0 && (home.loading || home.emptyConfirmed)) {
            home.loading = false;
            home.emptyConfirmed = false;
            notifyItemChanged(idx, PAYLOAD_STATE);
        }
    }

    /**
     * Routes a pagination continuation to any existing grid tab (and/or tracked Home shelf) with
     * the same non-zero group id. Returns {@code true} if the group matched an existing page/shelf.
     */
    public boolean appendContinuation(VideoGroup group) {
        if (group == null || group.getId() == 0) {
            return false;
        }
        int gid = group.getId();
        boolean matched = false;
        for (int i = 0; i < mPages.size(); i++) {
            TabPage page = mPages.get(i);
            if (!page.isShelves() && page.groupId == gid && page.gridAdapter != null) {
                List<Video> all = group.getVideos();
                int oldCount = page.gridAdapter.getItemCount();
                if (all != null && all.size() > oldCount) {
                    List<Video> tail = new ArrayList<>();
                    for (int k = oldCount; k < all.size(); k++) {
                        Video v = all.get(k);
                        if (v != null && trackKey(page.seenKeys, v)) {
                            tail.add(v);
                        }
                    }
                    if (!tail.isEmpty()) {
                        page.gridAdapter.appendVideos(tail);
                    }
                } else if (all != null && all.size() < oldCount) {
                    replacePageVideos(page, group);
                }
                page.group = group;
                if (page.loading || page.emptyConfirmed) {
                    page.loading = false;
                    page.emptyConfirmed = false;
                    notifyItemChanged(i, PAYLOAD_STATE);
                }
                matched = true;
            }
        }
        if (mHomeShelfIds.contains(gid)) {
            appendHomeShelf(group);
            matched = true;
        }
        return matched;
    }

    /**
     * Populates a standard grid tab with {@code group}. When {@code mergeIfExisting} is true and
     * the tab already holds items (e.g. multiple playlist or live shelves), appends only unseen
     * entries so all playlists/streams appear cleanly without duplicates.
     */
    public void setTabGroup(int tabType, VideoGroup group, boolean mergeIfExisting) {
        if (group == null || group.isEmpty()) {
            return;
        }
        int idx = indexOfTabType(tabType);
        if (idx < 0) {
            return;
        }
        TabPage page = mPages.get(idx);
        if (page.gridAdapter == null) {
            return;
        }
        if (mergeIfExisting && page.gridAdapter.getItemCount() > 0) {
            List<Video> incoming = group.getVideos();
            if (incoming != null) {
                List<Video> toAdd = new ArrayList<>();
                for (Video v : incoming) {
                    if (v != null && trackKey(page.seenKeys, v)) {
                        toAdd.add(v);
                    }
                }
                if (!toAdd.isEmpty()) {
                    page.gridAdapter.appendVideos(toAdd);
                }
            }
            if (page.group == null) {
                page.group = group;
                page.groupId = group.getId();
            }
        } else {
            replacePageVideos(page, group);
        }
        page.loading = false;
        page.emptyConfirmed = false;
        notifyItemChanged(idx, PAYLOAD_STATE);
    }

    /** Replaces the contents of a standard grid tab (e.g. after switching Latest/Popular/Oldest). */
    public void replaceTabByType(int tabType, VideoGroup group) {
        int idx = indexOfTabType(tabType);
        if (idx < 0 || group == null) {
            return;
        }
        TabPage page = mPages.get(idx);
        if (page.gridAdapter == null) {
            return;
        }
        replacePageVideos(page, group);
        page.loading = false;
        page.emptyConfirmed = page.itemCount() == 0;
        notifyItemChanged(idx, PAYLOAD_STATE);
    }

    private void replacePageVideos(TabPage page, VideoGroup group) {
        if (page.gridAdapter == null) {
            return;
        }
        page.groupId = group.getId();
        page.group = group;
        page.seenKeys.clear();
        List<Video> incoming = group.getVideos();
        List<Video> deduped = new ArrayList<>();
        if (incoming != null) {
            for (Video v : incoming) {
                if (v != null && trackKey(page.seenKeys, v)) {
                    deduped.add(v);
                }
            }
        }
        boolean isShorts = page.isShortsTab();
        page.gridAdapter.setCardWidth(cardWidthFor(isShorts));
        page.gridAdapter.setVerticalShorts(isShorts);
        page.gridAdapter.setVideos(deduped);
    }

    /** Fallback when no channelId is available (one tab per emitted group). */
    public void appendFallbackGroup(VideoGroup group) {
        if (group == null || group.isEmpty()) {
            return;
        }
        if (appendContinuation(group)) {
            return;
        }
        boolean isShorts = group.isShorts();
        VideoCardAdapter adapter = createGridAdapter(isShorts);
        int tabType = isShorts ? ChannelTabsPolicy.TAB_SHORTS : ChannelTabsPolicy.TAB_VIDEOS;
        TabPage page = new TabPage(mNextFallbackId++, tabType, group.getTitle(), adapter, null);
        replacePageVideos(page, group);
        mPages.add(page);
        notifyItemInserted(mPages.size() - 1);
    }

    /** Inserts or replaces the temporary in-channel search tab at index 0. */
    public int putSearchTab(VideoGroup group, String title) {
        if (group == null) {
            return 0;
        }
        int existing = indexOfTabType(ChannelTabsPolicy.TAB_SEARCH);
        if (existing >= 0) {
            TabPage page = mPages.get(existing);
            page.title = title != null ? title : "";
            replacePageVideos(page, group);
            page.loading = false;
            page.emptyConfirmed = page.itemCount() == 0;
            notifyItemChanged(existing);
            return existing;
        }
        VideoCardAdapter adapter = createGridAdapter(group.isShorts());
        TabPage page = new TabPage(STABLE_ID_SEARCH, ChannelTabsPolicy.TAB_SEARCH, title, adapter, null);
        replacePageVideos(page, group);
        page.emptyConfirmed = page.itemCount() == 0;
        mPages.add(0, page);
        notifyItemInserted(0);
        return 0;
    }

    public void removeSearchTab() {
        int existing = indexOfTabType(ChannelTabsPolicy.TAB_SEARCH);
        if (existing >= 0) {
            mPages.remove(existing);
            notifyItemRemoved(existing);
        }
    }

    public void setTabLoading(int tabType, boolean loading) {
        int idx = indexOfTabType(tabType);
        if (idx < 0) {
            return;
        }
        TabPage page = mPages.get(idx);
        if (page.loading == loading && !(loading && page.emptyConfirmed)) {
            return;
        }
        page.loading = loading;
        if (loading) {
            page.emptyConfirmed = false;
        }
        notifyItemChanged(idx, PAYLOAD_STATE);
    }

    public void markTabEmpty(int tabType) {
        int idx = indexOfTabType(tabType);
        if (idx < 0) {
            return;
        }
        TabPage page = mPages.get(idx);
        if (page.itemCount() > 0) {
            if (page.loading || page.emptyConfirmed) {
                page.loading = false;
                page.emptyConfirmed = false;
                notifyItemChanged(idx, PAYLOAD_STATE);
            }
            return;
        }
        if (!page.loading && page.emptyConfirmed) {
            return;
        }
        page.loading = false;
        page.emptyConfirmed = true;
        notifyItemChanged(idx, PAYLOAD_STATE);
    }

    public boolean hasTabContent(int tabType) {
        int idx = indexOfTabType(tabType);
        return idx >= 0 && mPages.get(idx).itemCount() > 0;
    }

    public boolean isTabLoading(int tabType) {
        int idx = indexOfTabType(tabType);
        return idx >= 0 && mPages.get(idx).loading;
    }

    public int getTabType(int position) {
        return position >= 0 && position < mPages.size() ? mPages.get(position).tabType : -1;
    }

    public int indexOfTabType(int tabType) {
        for (int i = 0; i < mPages.size(); i++) {
            if (mPages.get(i).tabType == tabType) {
                return i;
            }
        }
        return -1;
    }

    public int getId(int position) {
        return position >= 0 && position < mPages.size() ? mPages.get(position).groupId : -1;
    }

    /** Re-flow every page after a rotation or freeform resize. */
    public void setSize(int widthPx, int span, int shelfCardWidthPx) {
        int safeW = Math.max(1, widthPx);
        int safeSpan = Math.max(1, span);
        int safeShelfW = Math.max(1, shelfCardWidthPx);
        if (mWidthPx == safeW && mSpan == safeSpan && mShelfCardWidthPx == safeShelfW) {
            return;
        }
        mWidthPx = safeW;
        mSpan = safeSpan;
        mShelfCardWidthPx = safeShelfW;
        for (TabPage page : mPages) {
            if (page.shelfAdapter != null) {
                page.shelfAdapter.setCardWidth(safeShelfW);
            } else if (page.gridAdapter != null) {
                page.gridAdapter.setCardWidth(cardWidthFor(page.isShortsTab()));
            }
        }
        notifyItemRangeChanged(0, mPages.size(), PAYLOAD_LAYOUT);
    }

    /** Shorts tabs use a compact 3+ column 9:16 grid; regular channel tabs keep full-width feed span (1 col on portrait phone). */
    static int resolveSpanForTab(int baseSpan, boolean isShorts) {
        int safeBase = Math.max(1, baseSpan);
        return isShorts ? Math.max(3, safeBase * 3 / 2) : safeBase;
    }

    private int cardWidthFor(boolean isShorts) {
        return Math.max(1, mWidthPx / resolveSpanForTab(mSpan, isShorts));
    }

    private static boolean trackKey(Set<String> seenKeys, Video v) {
        String key = v.videoId != null ? "v:" + v.videoId
                : (v.playlistId != null ? "p:" + v.playlistId
                : (v.channelId != null ? "c:" + v.channelId : null));
        if (key == null) {
            return true;
        }
        return seenKeys.add(key);
    }

    public void removeVideos(List<Video> videos) {
        for (TabPage page : mPages) {
            if (page.shelfAdapter != null) {
                page.shelfAdapter.removeVideos(videos);
            } else if (page.gridAdapter != null) {
                page.gridAdapter.remove(videos);
            }
        }
    }

    /** Forward a presenter ACTION_SYNC (percent-watched refresh) to every nested adapter. */
    public void syncVideos(List<Video> videos) {
        for (TabPage page : mPages) {
            if (page.shelfAdapter != null) {
                page.shelfAdapter.syncVideos(videos);
            } else if (page.gridAdapter != null) {
                page.gridAdapter.sync(videos);
            }
        }
    }

    public String getTitle(int position) {
        return position >= 0 && position < mPages.size() ? mPages.get(position).title : "";
    }

    public void clear() {
        mPages.clear();
        mHomeShelfIds.clear();
        notifyDataSetChanged();
    }

    @Override
    public int getItemCount() {
        return mPages.size();
    }

    @Override
    public long getItemId(int position) {
        return mPages.get(position).stableId;
    }

    @Override
    public int getItemViewType(int position) {
        return mPages.get(position).isShelves() ? VIEW_TYPE_SHELVES : VIEW_TYPE_GRID;
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.mobile_channel_tab_page, parent, false);
        ViewHolder holder = new ViewHolder(view, viewType);
        if (viewType == VIEW_TYPE_SHELVES) {
            holder.grid.setLayoutManager(new LinearLayoutManager(parent.getContext(), RecyclerView.VERTICAL, false));
        } else {
            holder.grid.setLayoutManager(new GridLayoutManager(parent.getContext(), mSpan));
            holder.grid.setRecycledViewPool(mGridPool);
            if (mScrollEnd != null) {
                holder.scrollEndListener = new VerticalScrollEndListener(holder);
                holder.grid.addOnScrollListener(holder.scrollEndListener);
            }
        }
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position, @NonNull List<Object> payloads) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position);
            return;
        }
        TabPage page = mPages.get(position);
        for (Object payload : payloads) {
            if (payload == PAYLOAD_STATE) {
                bindPageState(holder, page);
            } else if (payload == PAYLOAD_LAYOUT && holder.viewType == VIEW_TYPE_GRID
                    && holder.grid.getLayoutManager() instanceof GridLayoutManager) {
                ((GridLayoutManager) holder.grid.getLayoutManager())
                        .setSpanCount(resolveSpanForTab(mSpan, page.isShortsTab()));
            }
        }
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        TabPage page = mPages.get(position);
        if (holder.scrollEndListener != null) {
            holder.scrollEndListener.reset();
        }
        if (holder.viewType == VIEW_TYPE_SHELVES) {
            if (holder.grid.getAdapter() != page.shelfAdapter) {
                holder.grid.setAdapter(page.shelfAdapter);
            }
        } else {
            ((GridLayoutManager) holder.grid.getLayoutManager())
                    .setSpanCount(resolveSpanForTab(mSpan, page.isShortsTab()));
            if (holder.grid.getAdapter() != page.gridAdapter) {
                holder.grid.setAdapter(page.gridAdapter);
            }
        }
        bindPageState(holder, page);
    }

    private static void bindPageState(ViewHolder holder, TabPage page) {
        boolean showLoading = page.loading && page.itemCount() == 0;
        boolean showEmpty = !page.loading && page.emptyConfirmed && page.itemCount() == 0;
        holder.loading.setVisibility(showLoading ? View.VISIBLE : View.GONE);
        holder.empty.setVisibility(showEmpty ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onViewRecycled(@NonNull ViewHolder holder) {
        super.onViewRecycled(holder);
        if (holder.scrollEndListener != null) {
            holder.scrollEndListener.reset();
        }
        holder.grid.setAdapter(null);
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onDetachedFromRecyclerView(recyclerView);
        for (int i = 0; i < recyclerView.getChildCount(); i++) {
            RecyclerView.ViewHolder vh = recyclerView.getChildViewHolder(recyclerView.getChildAt(i));
            if (vh instanceof ViewHolder) {
                ((ViewHolder) vh).grid.setAdapter(null);
            }
        }
    }

    static class ViewHolder extends RecyclerView.ViewHolder {
        final int viewType;
        final RecyclerView grid;
        final ProgressBar loading;
        final TextView empty;
        VerticalScrollEndListener scrollEndListener;

        ViewHolder(View itemView, int viewType) {
            super(itemView);
            this.viewType = viewType;
            grid = itemView.findViewById(R.id.tab_grid);
            loading = itemView.findViewById(R.id.tab_loading);
            empty = itemView.findViewById(R.id.tab_empty);
        }
    }

    /**
     * Fires the tab-scroll-end callback as a grid nears its bottom. The host fragment calls
     * {@code presenter.onScrollEnd(lastVideo)}; the presenter de-dupes overlapping fetches, so
     * the once-per-plateau throttle here keeps logs and network requests clean.
     */
    private class VerticalScrollEndListener extends RecyclerView.OnScrollListener {
        private static final long RETRY_COOLDOWN_MS = 2_000L;
        private final ViewHolder mHolder;
        private int mLastFiredAt = -1;
        private long mLastFiredMs;

        VerticalScrollEndListener(ViewHolder holder) {
            mHolder = holder;
        }

        void reset() {
            mLastFiredAt = -1;
            mLastFiredMs = 0L;
        }

        @Override
        public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
            if (dy <= 0) {
                return;
            }
            RecyclerView.LayoutManager lm = recyclerView.getLayoutManager();
            if (!(lm instanceof GridLayoutManager)) {
                return;
            }
            RecyclerView.Adapter<?> rawAdapter = recyclerView.getAdapter();
            if (!(rawAdapter instanceof VideoCardAdapter)) {
                return;
            }
            VideoCardAdapter adapter = (VideoCardAdapter) rawAdapter;
            if (adapter.getItemCount() == 0) {
                return;
            }
            int lastVisible = ((GridLayoutManager) lm).findLastVisibleItemPosition();
            if (lastVisible < adapter.getItemCount() - 4) {
                return;
            }
            int position = mHolder.getAdapterPosition();
            if (position < 0 || position >= mPages.size()) {
                return;
            }
            TabPage page = mPages.get(position);
            VideoGroup group = page.group;
            List<Video> videos = group != null ? group.getVideos() : null;
            if (videos == null || videos.isEmpty()) {
                return;
            }
            long now = android.os.SystemClock.uptimeMillis();
            if (mLastFiredAt == adapter.getItemCount() && (now - mLastFiredMs) < RETRY_COOLDOWN_MS) {
                return;
            }
            mLastFiredAt = adapter.getItemCount();
            mLastFiredMs = now;
            Video last = videos.get(videos.size() - 1);
            if (last.getGroup() == null) {
                last.setGroup(group);
            }
            mScrollEnd.onTabScrollEnd(last);
        }
    }
}
