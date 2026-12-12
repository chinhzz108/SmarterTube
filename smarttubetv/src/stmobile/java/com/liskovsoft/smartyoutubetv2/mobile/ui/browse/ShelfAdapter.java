package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import android.os.Parcelable;
import android.util.SparseArray;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Vertical list of shelves. Each shelf is a titled, horizontally-scrolling row of video
 * cards — used for ROW-type sections such as Home, Trending and Music, and for the
 * native Channel screen.
 *
 * Per-shelf horizontal pagination is opt-in: when a non-null {@link OnShelfScrollEnd}
 * is supplied, each shelf fires the callback with its current last video as the user
 * nears the right edge — letting the host fragment call {@code presenter.onScrollEnd}.
 */
public class ShelfAdapter extends RecyclerView.Adapter<ShelfAdapter.ViewHolder> {
    public interface OnShelfScrollEnd {
        void onShelfScrollEnd(Video lastVideo);
    }

    private int mCardWidth;
    private final boolean mHideShorts;
    private final VideoCardAdapter.OnVideoAction mClick;
    private final VideoCardAdapter.OnVideoAction mLongClick;
    private final OnShelfScrollEnd mScrollEnd;
    private final List<Integer> mIds = new ArrayList<>();
    private final List<String> mTitles = new ArrayList<>();
    private final List<VideoCardAdapter> mAdapters = new ArrayList<>();
    // The source VideoGroup per shelf — kept so the scroll-end callback can pick the
    // last video off the *group*, where the Video↔Group back-reference is guaranteed
    // (the cards' raw Video objects sometimes lose it on Home's mixed-source shelves).
    private final List<VideoGroup> mGroups = new ArrayList<>();
    private final List<Long> mFingerprints = new ArrayList<>();
    private final SparseArray<Parcelable> mScrollStates = new SparseArray<>();
    private final RecyclerView.RecycledViewPool mPool;

    public ShelfAdapter(int cardWidth, VideoCardAdapter.OnVideoAction click,
                        VideoCardAdapter.OnVideoAction longClick) {
        this(cardWidth, click, longClick, null, false, null);
    }

    public ShelfAdapter(int cardWidth, VideoCardAdapter.OnVideoAction click,
                        VideoCardAdapter.OnVideoAction longClick, OnShelfScrollEnd scrollEnd) {
        this(cardWidth, click, longClick, scrollEnd, false, null);
    }

    public ShelfAdapter(int cardWidth, VideoCardAdapter.OnVideoAction click,
                        VideoCardAdapter.OnVideoAction longClick, OnShelfScrollEnd scrollEnd,
                        boolean hideShorts) {
        this(cardWidth, click, longClick, scrollEnd, hideShorts, null);
    }

    public ShelfAdapter(int cardWidth, VideoCardAdapter.OnVideoAction click,
                        VideoCardAdapter.OnVideoAction longClick, OnShelfScrollEnd scrollEnd,
                        boolean hideShorts, RecyclerView.RecycledViewPool sharedPool) {
        mCardWidth = cardWidth;
        mHideShorts = hideShorts;
        mClick = click;
        mLongClick = longClick;
        mScrollEnd = scrollEnd;
        mPool = sharedPool != null ? sharedPool : new RecyclerView.RecycledViewPool();
        mPool.setMaxRecycledViews(VideoCardAdapter.STYLE_VIDEO, 24);
        mPool.setMaxRecycledViews(VideoCardAdapter.STYLE_SHORT, 12);
    }

    /**
     * A continuation of an existing group carries the full cumulative video list, so an
     * existing shelf is simply replaced; an unseen group id becomes a new shelf.
     */
    public void appendGroup(VideoGroup group) {
        if (group == null || (mHideShorts && group.isShorts())) {
            return;
        }
        List<Video> all = TubeTubeRustBridge.filterAndDedupVideos(group.getVideos(), mHideShorts);
        if (all == null || all.isEmpty()) {
            return;
        }
        long fp = TubeTubeRustBridge.feedFingerprintVideos(all);
        int idx = group.getId() != 0 ? mIds.indexOf(group.getId()) : -1;
        if (idx >= 0) {
            VideoCardAdapter adapter = mAdapters.get(idx);
            int oldCount = adapter.getItemCount();
            if (all.size() > oldCount && adapter.matchesPrefix(all)) {
                adapter.appendVideos(all.subList(oldCount, all.size()));
            } else if (all.size() != oldCount || mFingerprints.get(idx) != fp) {
                adapter.setVideos(all);
            }
            mGroups.set(idx, group);
            mFingerprints.set(idx, fp);
        } else {
            VideoCardAdapter adapter = new VideoCardAdapter(mCardWidth, mClick, mLongClick);
            adapter.setVideos(all);
            mIds.add(group.getId());
            mTitles.add(group.getTitle() != null ? group.getTitle() : "");
            mAdapters.add(adapter);
            mGroups.add(group);
            mFingerprints.add(fp);
            notifyItemInserted(mAdapters.size() - 1);
        }
    }

    /**
     * In-place SWR live shelf swap: if {@code group} is a continuation of a shelf already placed
     * in {@code [0, nextIndex)}, appends/updates it in place and returns {@code nextIndex};
     * otherwise replaces slot {@code nextIndex} without clearing shelves below it (skipping rebind
     * when title & videos match the cached snapshot) and returns {@code nextIndex + 1}.
     */
    public int replaceOrAppendSwrGroup(int nextIndex, VideoGroup group) {
        if (group == null || (mHideShorts && group.isShorts())) {
            return nextIndex;
        }
        List<Video> all = TubeTubeRustBridge.filterAndDedupVideos(group.getVideos(), mHideShorts);
        if (all == null || all.isEmpty()) {
            return nextIndex;
        }
        int gid = group.getId();
        int scanLimit = Math.min(Math.max(0, nextIndex), mIds.size());
        if (gid != 0) {
            for (int i = 0; i < scanLimit; i++) {
                if (mIds.get(i) == gid) {
                    updateShelfSlot(i, group, all, true);
                    return nextIndex;
                }
            }
        }
        if (nextIndex < 0 || nextIndex >= mAdapters.size()) {
            appendGroup(group);
            return mAdapters.size();
        }
        updateShelfSlot(nextIndex, group, all, false);
        return nextIndex + 1;
    }

    private void updateShelfSlot(int index, VideoGroup group, List<Video> all, boolean allowAppend) {
        String newTitle = group.getTitle() != null ? group.getTitle() : "";
        long fp = TubeTubeRustBridge.feedFingerprintVideos(all);
        boolean titleChanged = !newTitle.equals(mTitles.get(index));
        VideoCardAdapter adapter = mAdapters.get(index);
        int oldCount = adapter.getItemCount();
        boolean videosChanged = mFingerprints.get(index) != fp || oldCount != all.size();
        mIds.set(index, group.getId());
        mTitles.set(index, newTitle);
        mGroups.set(index, group);
        mFingerprints.set(index, fp);
        if (videosChanged) {
            if (allowAppend && all.size() > oldCount && adapter.matchesPrefix(all)) {
                adapter.appendVideos(all.subList(oldCount, all.size()));
            } else {
                adapter.setVideos(all);
            }
        } else if (!adapter.replaceVideoRefsInPlace(all)) {
            adapter.setVideos(all);
        }
        if (titleChanged) {
            notifyItemChanged(index);
        }
    }

    /** Removes trailing stale cached shelves beyond {@code keepCount} once live load completes. */
    public void trimToCount(int keepCount) {
        int target = Math.max(0, keepCount);
        int current = mAdapters.size();
        if (target >= current) {
            return;
        }
        int removed = current - target;
        for (int i = current - 1; i >= target; i--) {
            mIds.remove(i);
            mTitles.remove(i);
            mAdapters.remove(i);
            mGroups.remove(i);
            mFingerprints.remove(i);
        }
        notifyItemRangeRemoved(target, removed);
    }

    /** Resize every shelf's cards (rotation changes the screen width the cards are a share of). */
    public void setCardWidth(int cardWidth) {
        mCardWidth = cardWidth;
        for (VideoCardAdapter adapter : mAdapters) {
            adapter.setCardWidth(cardWidth);
        }
    }

    public void removeVideos(List<Video> videos) {
        for (VideoCardAdapter adapter : mAdapters) {
            adapter.remove(videos);
        }
    }

    /** Forward a presenter ACTION_SYNC (percent-watched refresh) to every nested card adapter. */
    public void syncVideos(List<Video> videos) {
        for (VideoCardAdapter adapter : mAdapters) {
            adapter.sync(videos);
        }
    }

    public List<VideoGroup> snapshotGroups() {
        return new ArrayList<>(mGroups);
    }

    public void clear() {
        mIds.clear();
        mTitles.clear();
        mAdapters.clear();
        mGroups.clear();
        mFingerprints.clear();
        mScrollStates.clear();
        notifyDataSetChanged();
    }

    @Override
    public int getItemCount() {
        return mAdapters.size();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.mobile_shelf, parent, false);
        ViewHolder holder = new ViewHolder(view);
        LinearLayoutManager lm = new LinearLayoutManager(parent.getContext(), LinearLayoutManager.HORIZONTAL, false);
        lm.setInitialPrefetchItemCount(3);
        holder.list.setHasFixedSize(true);
        holder.list.setLayoutManager(lm);
        holder.list.setRecycledViewPool(mPool);
        holder.list.setItemViewCacheSize(2);
        holder.list.setNestedScrollingEnabled(false);
        if (mScrollEnd != null) {
            holder.scrollEndListener = new HorizontalScrollEndListener(holder);
            holder.list.addOnScrollListener(holder.scrollEndListener);
        }
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        int rawId = mIds.get(position);
        int shelfKey = rawId != 0 ? rawId : -(position + 1);
        holder.boundShelfKey = shelfKey;
        holder.title.setText(mTitles.get(position));
        if (holder.scrollEndListener != null) {
            holder.scrollEndListener.reset();
        }
        holder.list.setAdapter(mAdapters.get(position));
        RecyclerView.LayoutManager lm = holder.list.getLayoutManager();
        if (lm != null) {
            Parcelable saved = mScrollStates.get(shelfKey);
            if (saved != null) {
                lm.onRestoreInstanceState(saved);
            } else {
                lm.scrollToPosition(0);
            }
        }
    }

    @Override
    public void onViewRecycled(@NonNull ViewHolder holder) {
        super.onViewRecycled(holder);
        RecyclerView.LayoutManager lm = holder.list.getLayoutManager();
        if (lm != null && holder.boundShelfKey != Integer.MIN_VALUE) {
            mScrollStates.put(holder.boundShelfKey, lm.onSaveInstanceState());
        }
        holder.boundShelfKey = Integer.MIN_VALUE;
        if (holder.scrollEndListener != null) {
            holder.scrollEndListener.reset();
        }
        holder.list.setAdapter(null);
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onDetachedFromRecyclerView(recyclerView);
        for (int i = 0; i < recyclerView.getChildCount(); i++) {
            RecyclerView.ViewHolder vh = recyclerView.getChildViewHolder(recyclerView.getChildAt(i));
            if (vh instanceof ViewHolder) {
                ((ViewHolder) vh).list.setAdapter(null);
            }
        }
    }

    static class ViewHolder extends RecyclerView.ViewHolder {
        final TextView title;
        final RecyclerView list;
        int boundShelfKey = Integer.MIN_VALUE;
        HorizontalScrollEndListener scrollEndListener;

        ViewHolder(View itemView) {
            super(itemView);
            title = itemView.findViewById(R.id.shelf_title);
            list = itemView.findViewById(R.id.shelf_list);
        }
    }

    /**
     * Fires the shelf-scroll-end callback when the horizontal list nears its right edge.
     * The host fragment calls {@code presenter.onScrollEnd(lastVideo)}; the presenter
     * de-dupes overlapping fetches, so calling on every near-edge scroll is safe.
     */
    private class HorizontalScrollEndListener extends RecyclerView.OnScrollListener {
        private static final long RETRY_COOLDOWN_MS = 2_000L;
        private final ViewHolder mHolder;
        // Throttle within the same item-count plateau with a short cooldown so transient drops
        // can retry on the next scroll instead of permanently wedging pagination.
        private int mLastFiredAt = -1;
        private long mLastFiredMs;

        HorizontalScrollEndListener(ViewHolder holder) {
            mHolder = holder;
        }

        void reset() {
            mLastFiredAt = -1;
            mLastFiredMs = 0L;
        }

        @Override
        public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
            if (dx <= 0) {
                return;
            }
            RecyclerView.LayoutManager lm = recyclerView.getLayoutManager();
            if (!(lm instanceof LinearLayoutManager)) {
                return;
            }
            VideoCardAdapter adapter = (VideoCardAdapter) recyclerView.getAdapter();
            if (adapter == null || adapter.getItemCount() == 0) {
                return;
            }
            int lastVisible = ((LinearLayoutManager) lm).findLastVisibleItemPosition();
            if (lastVisible < adapter.getItemCount() - 4) {
                return;
            }
            int position = mHolder.getAdapterPosition();
            if (position < 0 || position >= mGroups.size()) {
                return;
            }
            VideoGroup group = mGroups.get(position);
            List<Video> videos = group != null ? group.getVideos() : null;
            if (videos == null || videos.isEmpty()) {
                return;
            }
            Video last = videos.get(videos.size() - 1);
            long now = android.os.SystemClock.uptimeMillis();
            if (mLastFiredAt == adapter.getItemCount() && (now - mLastFiredMs) < RETRY_COOLDOWN_MS) {
                return;
            }
            mLastFiredAt = adapter.getItemCount();
            mLastFiredMs = now;
            if (last.getGroup() == null) {
                // The presenter looks up the source group off the Video itself; reattach
                // it so continuation lookup works on shelves whose items came in detached.
                last.setGroup(group);
            }
            mScrollEnd.onShelfScrollEnd(last);
        }
    }
}
