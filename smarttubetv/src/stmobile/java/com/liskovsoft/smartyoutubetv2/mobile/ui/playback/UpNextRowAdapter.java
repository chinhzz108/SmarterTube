package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.RequestOptions;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.KakashiMotion;
import com.liskovsoft.smartyoutubetv2.mobile.ui.browse.VideoCardAdapter;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Compact up-next list for the portrait player panel: small 16:9 thumbnail left, title and
 * "Channel • views • date" meta right (YouTube "Next" style — full-size cards read like extra
 * playing videos under the strip).
 *
 * If the video has chapters, the list leads with a labelled horizontal "Chapters" strip (tap =
 * seek, through the same suggestion click the TV chapters row uses).
 */
public class UpNextRowAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
    private static final int TYPE_VIDEO = 0;
    private static final int TYPE_CHAPTERS = 1;
    private static final int TYPE_HEADER = 2;

    public interface OnVideo {
        void onVideo(Video video);
    }

    private static RequestOptions sThumbOpts;

    private static RequestOptions thumbOptions(Context ctx) {
        RequestOptions opts = sThumbOpts;
        if (opts == null) {
            float density = ctx.getResources().getDisplayMetrics().density;
            int w = Math.max(160, Math.round(160f * density));
            int h = Math.max(90, Math.round(90f * density));
            opts = new RequestOptions()
                    .format(DecodeFormat.PREFER_RGB_565)
                    .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                    .override(w, h)
                    .dontAnimate();
            sThumbOpts = opts;
        }
        return opts;
    }

    private final List<Video> mVideos = new ArrayList<>();
    private final Set<String> mVideoIds = new HashSet<>();
    private final List<Video> mChapters = new ArrayList<>();
    private int mChaptersVersion;
    private final OnVideo mClick;
    private final OnVideo mLongClick;
    private View mPortraitHeader;
    private boolean mShowHeader;

    private static boolean isContextAlive(Context context) {
        if (context == null) {
            return false;
        }
        Context c = context;
        while (c instanceof ContextWrapper) {
            if (c instanceof Activity) {
                Activity a = (Activity) c;
                if (a.isFinishing()) {
                    return false;
                }
                return Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1 || !a.isDestroyed();
            }
            c = ((ContextWrapper) c).getBaseContext();
        }
        return true;
    }

    public UpNextRowAdapter(OnVideo click, OnVideo longClick) {
        mClick = click;
        mLongClick = longClick;
    }

    /** Attaches the portrait below-video header block as item #0 so it scrolls smoothly with Up-Next. */
    public void setPortraitHeader(View headerView) {
        mPortraitHeader = headerView;
        mShowHeader = headerView != null;
        notifyDataSetChanged();
    }

    /** Toggles header visibility (hidden when borrowed by landscape "More videos" sheet). */
    public void setShowHeader(boolean show) {
        boolean next = show && mPortraitHeader != null;
        if (mShowHeader != next) {
            mShowHeader = next;
            if (next) {
                notifyItemInserted(0);
            } else {
                notifyItemRemoved(0);
            }
        }
    }

    public void appendVideos(List<Video> videos) {
        if (videos == null || videos.isEmpty()) {
            return;
        }
        // Several suggestion groups (or even a single batch) can carry the same video — O(1) dedup.
        List<Video> fresh = new ArrayList<>(videos.size());
        for (Video video : videos) {
            if (video == null) {
                continue;
            }
            if (video.videoId == null || mVideoIds.add(video.videoId)) {
                fresh.add(video);
            }
        }
        if (fresh.isEmpty()) {
            return;
        }
        int start = mVideos.size();
        mVideos.addAll(fresh);
        notifyItemRangeInserted(offset() + start, fresh.size());
    }

    /** The current video's chapters (replaces any previous set; empty/null removes the strip). */
    public void setChapters(List<Video> chapters) {
        boolean had = !mChapters.isEmpty();
        mChapters.clear();
        if (chapters != null) {
            mChapters.addAll(chapters);
        }
        mChaptersVersion++;
        boolean has = !mChapters.isEmpty();
        int idx = headerCount();
        if (had && has) {
            notifyItemChanged(idx);
        } else if (had) {
            notifyItemRemoved(idx);
        } else if (has) {
            notifyItemInserted(idx);
        }
    }

    private int headerCount() {
        return (mShowHeader && mPortraitHeader != null) ? 1 : 0;
    }

    /** Adapter position of the first video row (portrait header and optional chapters strip come first). */
    private int offset() {
        return headerCount() + (mChapters.isEmpty() ? 0 : 1);
    }

    public void remove(List<Video> videos) {
        if (videos == null) {
            return;
        }
        boolean changed = mVideos.removeAll(videos);
        if (changed) {
            mVideoIds.clear();
            for (Video v : mVideos) {
                if (v != null && v.videoId != null) {
                    mVideoIds.add(v.videoId);
                }
            }
        }
        if (!mChapters.isEmpty() && !videos.isEmpty() && videos.get(0) != null && videos.get(0).isChapter) {
            mChapters.clear();
            mChaptersVersion++;
            changed = true;
        }
        if (changed) {
            notifyDataSetChanged();
        }
    }

    /** Presenter ACTION_SYNC: refresh percent-watched on matching rows in place. */
    public void sync(List<Video> changed) {
        if (changed == null) {
            return;
        }
        for (Video video : changed) {
            for (int i = 0; i < mVideos.size(); i++) {
                Video origin = mVideos.get(i);
                if (origin.equals(video)) {
                    origin.sync(video);
                    notifyItemChanged(offset() + i);
                }
            }
        }
    }

    public void clear() {
        mVideos.clear();
        mVideoIds.clear();
        mChapters.clear();
        mChaptersVersion++;
        notifyDataSetChanged();
    }

    @Override
    public int getItemCount() {
        return offset() + mVideos.size();
    }

    @Override
    public int getItemViewType(int position) {
        int hc = headerCount();
        if (hc == 1 && position == 0) {
            return TYPE_HEADER;
        }
        return position < offset() ? TYPE_CHAPTERS : TYPE_VIDEO;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inflater = LayoutInflater.from(parent.getContext());
        if (viewType == TYPE_HEADER) {
            FrameLayout box = new FrameLayout(parent.getContext());
            box.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new HeaderHolder(box);
        }
        if (viewType == TYPE_CHAPTERS) {
            return new ChaptersHolder(inflater.inflate(R.layout.mobile_up_next_chapters, parent, false));
        }
        Holder holder = new Holder(inflater.inflate(R.layout.mobile_up_next_row, parent, false));
        holder.itemView.setOnClickListener(v -> {
            if (mClick != null && holder.boundVideo != null) {
                mClick.onVideo(holder.boundVideo);
            }
        });
        holder.itemView.setOnLongClickListener(v -> {
            if (mLongClick != null && holder.boundVideo != null) {
                mLongClick.onVideo(holder.boundVideo);
            }
            return true;
        });
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        if (holder instanceof HeaderHolder) {
            HeaderHolder hh = (HeaderHolder) holder;
            if (mPortraitHeader != null) {
                ViewGroup oldParent = (ViewGroup) mPortraitHeader.getParent();
                if (oldParent != hh.container) {
                    if (oldParent != null) {
                        oldParent.removeView(mPortraitHeader);
                    }
                    hh.container.removeAllViews();
                    hh.container.addView(mPortraitHeader, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
            }
            return;
        }
        if (holder instanceof ChaptersHolder) {
            ((ChaptersHolder) holder).bind(mChapters, mChaptersVersion, mClick);
            return;
        }

        Holder h = (Holder) holder;
        Video video = mVideos.get(position - offset());
        h.boundVideo = video;

        h.title.setText(video.getTitle() != null ? video.getTitle() : "");

        CharSequence subtitle = video.getSecondTitle(); // "Channel • views • date"
        h.subtitle.setText(TextUtils.isEmpty(subtitle)
                ? (video.getAuthor() != null ? video.getAuthor() : "") : subtitle);

        Context ctx = h.itemView.getContext();
        if (isContextAlive(ctx)) {
            Glide.with(ctx)
                    .load(video.getCardImageUrl())
                    .apply(thumbOptions(ctx))
                    .into(h.thumb);
        }

        // Duration/length badge overlaid on the thumbnail (matches the browse grid card).
        // Explicit GONE branch because rows are recycled.
        String badge = video.badge;
        if (!TextUtils.isEmpty(badge)) {
            h.duration.setText(badge);
            h.duration.setVisibility(View.VISIBLE);
        } else {
            h.duration.setVisibility(View.GONE);
        }

        VideoCardAdapter.bindWatchedBar(h.progress, h.duration, video);
    }

    @Override
    public void onViewRecycled(@NonNull RecyclerView.ViewHolder holder) {
        super.onViewRecycled(holder);
        if (holder instanceof Holder) {
            Holder h = (Holder) holder;
            Context ctx = h.itemView.getContext();
            if (isContextAlive(ctx)) {
                Glide.with(ctx).clear(h.thumb);
            }
            h.boundVideo = null;
        }
    }

    /** The "Chapters" label + horizontal strip of chapter cards. */
    static class ChaptersHolder extends RecyclerView.ViewHolder {
        final ChapterCardAdapter adapter = new ChapterCardAdapter();
        int boundVersion = -1;

        ChaptersHolder(View v) {
            super(v);
            RecyclerView list = v.findViewById(R.id.chapters_list);
            list.setHasFixedSize(true);
            list.setLayoutManager(new LinearLayoutManager(v.getContext(), LinearLayoutManager.HORIZONTAL, false));
            list.setAdapter(adapter);
        }

        void bind(List<Video> chapters, int version, OnVideo click) {
            if (boundVersion != version) {
                boundVersion = version;
                adapter.set(chapters, click);
            }
        }
    }

    static class ChapterCardAdapter extends RecyclerView.Adapter<ChapterCardAdapter.CardHolder> {
        private final List<Video> mItems = new ArrayList<>();
        private OnVideo mClick;

        void set(List<Video> items, OnVideo click) {
            mItems.clear();
            mItems.addAll(items);
            mClick = click;
            notifyDataSetChanged();
        }

        @Override
        public int getItemCount() {
            return mItems.size();
        }

        @NonNull
        @Override
        public CardHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            CardHolder h = new CardHolder(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.mobile_up_next_chapter_card, parent, false));
            h.itemView.setOnClickListener(v -> {
                if (mClick != null && h.boundChapter != null) {
                    mClick.onVideo(h.boundChapter);
                }
            });
            return h;
        }

        @Override
        public void onBindViewHolder(@NonNull CardHolder h, int position) {
            Video chapter = mItems.get(position);
            h.boundChapter = chapter;
            h.title.setText(chapter.getTitle() != null ? chapter.getTitle() : "");
            h.time.setText(chapter.badge != null ? chapter.badge : "");
            Context ctx = h.itemView.getContext();
            if (isContextAlive(ctx)) {
                Glide.with(ctx)
                        .load(chapter.getCardImageUrl())
                        .apply(thumbOptions(ctx))
                        .into(h.thumb);
            }
        }

        @Override
        public void onViewRecycled(@NonNull CardHolder holder) {
            super.onViewRecycled(holder);
            Context ctx = holder.itemView.getContext();
            if (isContextAlive(ctx)) {
                Glide.with(ctx).clear(holder.thumb);
            }
            holder.boundChapter = null;
        }

        static class CardHolder extends RecyclerView.ViewHolder {
            final ImageView thumb;
            final TextView time;
            final TextView title;
            Video boundChapter;

            CardHolder(View v) {
                super(v);
                thumb = v.findViewById(R.id.chapter_thumb);
                time = v.findViewById(R.id.chapter_time);
                title = v.findViewById(R.id.chapter_title);
            }
        }
    }

    private static final class HeaderHolder extends RecyclerView.ViewHolder {
        final FrameLayout container;

        HeaderHolder(FrameLayout container) {
            super(container);
            this.container = container;
        }
    }

    static class Holder extends RecyclerView.ViewHolder {
        final ImageView thumb;
        final TextView duration;
        final ProgressBar progress;
        final TextView title;
        final TextView subtitle;
        Video boundVideo;

        Holder(View v) {
            super(v);
            View thumbFrame = v.findViewById(R.id.row_thumb_frame);
            if (thumbFrame != null) {
                KakashiMotion.clipRounded(thumbFrame, 10f);
            }
            thumb = v.findViewById(R.id.row_thumb);
            duration = v.findViewById(R.id.row_duration);
            progress = v.findViewById(R.id.row_progress);
            title = v.findViewById(R.id.row_title);
            subtitle = v.findViewById(R.id.row_subtitle);
        }
    }
}
