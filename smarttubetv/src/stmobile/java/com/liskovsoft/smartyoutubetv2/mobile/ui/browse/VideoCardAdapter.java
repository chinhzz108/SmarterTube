package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.RequestOptions;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.ChannelPresenter;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.KakashiMotion;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileCardAvatarPrefs;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Flat list of video cards. Used both for grid sections and (horizontally) inside shelves.
 * The card width is fixed per adapter; the thumbnail keeps a 16:9 ratio.
 *
 * Public so the phone Search screen ({@code mobile.ui.search}) can reuse the same card.
 */
public class VideoCardAdapter extends RecyclerView.Adapter<VideoCardAdapter.ViewHolder> {
    public interface OnVideoAction {
        void onVideo(Video video);
    }

    /** Standard 16:9 video card. */
    public static final int STYLE_VIDEO = 0;
    /** Vertical 9:16 Shorts card with the title overlaid on the thumbnail. */
    public static final int STYLE_SHORT = 1;
    /** Playlist card: stacked-thumbnail look plus a video-count badge. */
    public static final int STYLE_PLAYLIST = 2;

    private int mCardWidth;
    private final OnVideoAction mClick;
    private final OnVideoAction mLongClick;
    private final List<Video> mVideos = new ArrayList<>();
    private final Set<ChannelAvatarLoader.Callback> mActiveCallbacks = new HashSet<>();
    private boolean mAdaptiveStyles;
    private boolean mVerticalShorts;
    private RequestOptions mThumbOptsVideo;
    private RequestOptions mThumbOptsShort;
    private RequestOptions mThumbOptsPlaylist;
    private RequestOptions mAvatarOpts;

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

    public VideoCardAdapter(int cardWidth, OnVideoAction click, OnVideoAction longClick) {
        mCardWidth = cardWidth;
        mClick = click;
        mLongClick = longClick;
    }

    /**
     * Update the per-card width (e.g. after an orientation change, where the grid span
     * and therefore the column width change). The host activities declare
     * {@code configChanges="orientation|..."} so they are NOT recreated on rotation -
     * the fragment re-reads the span and calls this to keep card width == column width.
     */
    public void setCardWidth(int cardWidth) {
        if (mCardWidth != cardWidth) {
            mCardWidth = cardWidth;
            mThumbOptsVideo = null;
            mThumbOptsShort = null;
            mThumbOptsPlaylist = null;
            notifyDataSetChanged();
        }
    }

    private RequestOptions thumbOptionsFor(int style) {
        RequestOptions opts = style == STYLE_SHORT ? mThumbOptsShort
                : style == STYLE_PLAYLIST ? mThumbOptsPlaylist : mThumbOptsVideo;
        if (opts == null) {
            int thumbH = thumbHeight(style, mCardWidth);
            opts = new RequestOptions()
                    .format(DecodeFormat.PREFER_RGB_565)
                    .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                    .override(Math.max(1, mCardWidth), Math.max(1, thumbH))
                    .dontAnimate();
            if (style == STYLE_SHORT) mThumbOptsShort = opts;
            else if (style == STYLE_PLAYLIST) mThumbOptsPlaylist = opts;
            else mThumbOptsVideo = opts;
        }
        return opts;
    }

    private RequestOptions avatarOptions(Context context) {
        if (mAvatarOpts == null) {
            int px = Math.max(36, Math.round(40 * context.getResources().getDisplayMetrics().density));
            mAvatarOpts = new RequestOptions()
                    .circleCrop()
                    .placeholder(R.drawable.mobile_avatar_placeholder)
                    .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                    .override(px, px)
                    .dontAnimate();
        }
        return mAvatarOpts;
    }

    /**
     * Opt in to per-item card styles (a 9:16 card for Shorts, a playlist card for playlists)
     * instead of the uniform 16:9 card. Used by the channel tabs; Home/Search keep the default.
     */
    public void setAdaptiveStyles(boolean adaptive) {
        if (mAdaptiveStyles != adaptive) {
            mAdaptiveStyles = adaptive;
            notifyDataSetChanged();
        }
    }

    /**
     * With adaptive styles on, draw Shorts as vertical 9:16 cards. Only for an all-Shorts grid:
     * one tall card in a mixed grid (e.g. search results) leaves ragged rows.
     */
    public void setVerticalShorts(boolean vertical) {
        if (mVerticalShorts != vertical) {
            mVerticalShorts = vertical;
            notifyDataSetChanged();
        }
    }

    public static int styleOf(Video video) {
        if (video == null) {
            return STYLE_VIDEO;
        }
        if (video.isShorts) {
            return STYLE_SHORT;
        }
        if (video.isPlaylistAsChannel() || video.isBadgePlaylistInChannel()
                || (video.videoId == null && video.hasPlaylist())) {
            return STYLE_PLAYLIST;
        }
        return STYLE_VIDEO;
    }

    private static int thumbHeight(int style, int cardWidth) {
        return style == STYLE_SHORT ? cardWidth * 16 / 9 : cardWidth * 9 / 16;
    }

    public void setVideos(List<Video> videos) {
        mVideos.clear();
        if (videos != null) {
            mVideos.addAll(videos);
        }
        notifyDataSetChanged();
    }

    /**
     * Replaces cached/off-heap Video stubs with live network-hydrated Video instances (restoring
     * {@code mediaItem} and {@code group} back-references for pagination & context menus) without
     * firing {@code notifyDataSetChanged()}, eliminating thumbnail flicker on SWR refreshes.
     */
    public boolean replaceVideoRefsInPlace(List<Video> live) {
        if (live == null || live.size() != mVideos.size()) {
            return false;
        }
        for (int i = 0; i < live.size(); i++) {
            Video cur = mVideos.get(i);
            Video fresh = live.get(i);
            if (cur == null || fresh == null) {
                return false;
            }
            if (cur.videoId != null || fresh.videoId != null) {
                if (cur.videoId == null || !cur.videoId.equals(fresh.videoId)) {
                    return false;
                }
            } else if (!cur.equals(fresh)) {
                return false;
            }
        }
        for (int i = 0; i < live.size(); i++) {
            mVideos.set(i, live.get(i));
        }
        return true;
    }

    static boolean sameVideoIdentity(@Nullable Video a, @Nullable Video b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.videoId != null || b.videoId != null) {
            return a.videoId != null && a.videoId.equals(b.videoId);
        }
        if (a.playlistId != null || b.playlistId != null) {
            return a.playlistId != null && a.playlistId.equals(b.playlistId);
        }
        if (a.channelId != null || b.channelId != null) {
            return a.channelId != null && a.channelId.equals(b.channelId);
        }
        return a.equals(b);
    }

    /**
     * Resolves which {@link Video} should open on tap. Protects against background SWR live feed
     * refreshes swapping slot {@code pos} underneath the user's finger between ACTION_DOWN and
     * ACTION_UP: if the adapter slot was replaced by a different video mid-tap, returns the exact
     * video the user visually touched ({@code pressedVideo}/{@code boundVideo}); if the slot still
     * holds the same video (possibly freshly hydrated with live {@code mediaItem}), returns the
     * hydrated {@code adapterVideo}.
     */
    static Video resolveClickedVideo(@Nullable Video pressedVideo,
                                     @Nullable Video boundVideo,
                                     @Nullable Video adapterVideo) {
        Video visual = pressedVideo != null ? pressedVideo : boundVideo;
        if (adapterVideo != null) {
            if (visual == null || sameVideoIdentity(visual, adapterVideo)) {
                return adapterVideo;
            }
            return visual;
        }
        return visual;
    }

    /** True when {@code full} starts with the exact same video IDs currently held in this adapter. */
    public boolean matchesPrefix(@Nullable List<Video> full) {
        if (full == null || full.size() < mVideos.size()) {
            return false;
        }
        for (int i = 0; i < mVideos.size(); i++) {
            if (!sameVideoIdentity(mVideos.get(i), full.get(i))) {
                return false;
            }
        }
        return true;
    }

    private Video currentVideoFor(ViewHolder holder) {
        int pos = holder.getAdapterPosition();
        Video atPos = (pos >= 0 && pos < mVideos.size()) ? mVideos.get(pos) : null;
        return resolveClickedVideo(holder.pressedVideo, holder.boundVideo, atPos);
    }

    /**
     * Append a continuation's new tail with a range-insert instead of a full
     * {@code notifyDataSetChanged}. Used by shelves so a horizontally-scrolled row keeps
     * its scroll position when more items page in — a full reset (or re-setting the
     * adapter on the row) would snap the shelf back to the start.
     */
    public void appendVideos(List<Video> videos) {
        if (videos == null || videos.isEmpty()) {
            return;
        }
        int start = mVideos.size();
        mVideos.addAll(videos);
        notifyItemRangeInserted(start, videos.size());
    }

    public List<Video> snapshotVideos() {
        return new ArrayList<>(mVideos);
    }

    public void clear() {
        mVideos.clear();
        notifyDataSetChanged();
    }

    public void remove(List<Video> videos) {
        if (videos != null && mVideos.removeAll(videos)) {
            notifyDataSetChanged();
        }
    }

    /**
     * Apply a presenter {@code ACTION_SYNC} (e.g. updated percent-watched after returning from
     * the player) to matching cards in place. Mirrors TV's {@code VideoGroupObjectAdapter.sync}:
     * every position is checked since a list (History) can hold the same video more than once.
     */
    public void sync(List<Video> changed) {
        if (changed == null || changed.isEmpty() || mVideos.isEmpty()) {
            return;
        }
        if (changed.size() == 1) {
            Video target = changed.get(0);
            if (target == null) return;
            for (int i = 0; i < mVideos.size(); i++) {
                Video origin = mVideos.get(i);
                if (origin.equals(target)) {
                    origin.sync(target);
                    notifyItemChanged(i);
                }
            }
            return;
        }
        Map<Video, Video> lookup = new HashMap<>(changed.size() * 2);
        for (Video v : changed) {
            if (v != null) {
                lookup.put(v, v);
            }
        }
        for (int i = 0; i < mVideos.size(); i++) {
            Video origin = mVideos.get(i);
            Video updated = lookup.get(origin);
            if (updated != null) {
                origin.sync(updated);
                notifyItemChanged(i);
            }
        }
    }

    public Video getLast() {
        return mVideos.isEmpty() ? null : mVideos.get(mVideos.size() - 1);
    }

    @Override
    public int getItemCount() {
        return mVideos.size();
    }

    @Override
    public int getItemViewType(int position) {
        if (!mAdaptiveStyles) {
            return STYLE_VIDEO;
        }
        int style = styleOf(mVideos.get(position));
        return style == STYLE_SHORT && !mVerticalShorts ? STYLE_VIDEO : style;
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        int layout = viewType == STYLE_SHORT ? R.layout.mobile_short_card
                : viewType == STYLE_PLAYLIST ? R.layout.mobile_playlist_card : R.layout.mobile_video_card;
        View view = LayoutInflater.from(parent.getContext()).inflate(layout, parent, false);
        if (view.getLayoutParams() != null) {
            view.getLayoutParams().width = mCardWidth;
        }
        ViewHolder holder = new ViewHolder(view, viewType);
        holder.thumbFrame.getLayoutParams().height = thumbHeight(viewType, mCardWidth);
        KakashiMotion.clipRounded(holder.thumbFrame, viewType == STYLE_SHORT ? 16f : 14f);
        View.OnTouchListener capturePressed = (v, event) -> {
            if (event != null) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    holder.touchDown = true;
                    holder.touchSeq++;
                    holder.pressedVideo = holder.boundVideo;
                } else if (action == MotionEvent.ACTION_CANCEL) {
                    holder.touchDown = false;
                    holder.touchSeq++;
                    holder.pressedVideo = null;
                } else if (action == MotionEvent.ACTION_UP) {
                    holder.touchDown = false;
                    final int seq = holder.touchSeq;
                    // Double-post runs strictly after Android's single-posted PerformClick so
                    // fast taps retain mid-tap SWR protection while horizontal drags self-clear.
                    v.post(() -> v.post(() -> {
                        if (holder.touchSeq == seq) {
                            holder.pressedVideo = null;
                        }
                    }));
                }
            }
            return false;
        };
        holder.itemView.setOnTouchListener(capturePressed);
        holder.itemView.setOnClickListener(v -> {
            Video current = currentVideoFor(holder);
            holder.pressedVideo = null;
            if (mClick != null && current != null) {
                mClick.onVideo(current);
            }
        });
        holder.itemView.setOnLongClickListener(v -> {
            Video current = currentVideoFor(holder);
            holder.pressedVideo = null;
            if (mLongClick != null && current != null) {
                mLongClick.onVideo(current);
            }
            return true;
        });
        if (holder.more != null) {
            holder.more.setOnTouchListener(capturePressed);
            holder.more.setOnClickListener(v -> {
                KakashiMotion.hapticTick(v);
                Video current = currentVideoFor(holder);
                holder.pressedVideo = null;
                if (mLongClick != null && current != null) {
                    mLongClick.onVideo(current);
                }
            });
        }
        if (holder.avatar != null) {
            holder.avatar.setOnClickListener(v -> {
                String key = holder.avatarChannelId;
                if (key == null) return;
                Context ctx = v.getContext();
                String id = ChannelAvatarLoader.instance().channelIdFor(ctx, key);
                if (id != null) {
                    ChannelPresenter presenter = ChannelPresenter.instance(ctx);
                    // Clear any previous ChannelPresenter.mChannel so openChannel(String) never
                    // reads a stale channelId / title from an earlier Channel A visit.
                    presenter.setChannel(null);
                    presenter.openChannel(id);
                }
            });
        }
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        // Re-apply width only when changed (e.g. rotation) to avoid redundant requestLayout() on scroll.
        ViewGroup.LayoutParams itemLp = holder.itemView.getLayoutParams();
        if (itemLp != null && itemLp.width != mCardWidth) {
            itemLp.width = mCardWidth;
            holder.itemView.setLayoutParams(itemLp);
        }
        int thumbH = thumbHeight(holder.style, mCardWidth);
        ViewGroup.LayoutParams thumbLp = holder.thumbFrame.getLayoutParams();
        if (thumbLp != null && thumbLp.height != thumbH) {
            thumbLp.height = thumbH;
            holder.thumbFrame.setLayoutParams(thumbLp);
        }

        Video video = mVideos.get(position);
        holder.boundVideo = video;
        if (!holder.touchDown) {
            holder.pressedVideo = null;
        }
        holder.title.setText(video.getTitle());
        String rawAuthor = video.getAuthor();
        String author = rawAuthor;
        if (holder.style != STYLE_VIDEO && (author == null || author.isEmpty())) {
            // Shorts/playlist tiles often carry no author; show their secondary line
            // (view count / "View full playlist") instead.
            CharSequence second = video.getSecondTitle();
            author = second != null ? second.toString() : null;
        }
        if (holder.style == STYLE_VIDEO && author != null && !author.isEmpty()) {
            // Second line: "196K views • 2 wk ago" (the published time was missing on cards).
            String stats = video.getSecondTitleAfterAuthor();
            if (stats != null) {
                author = author + "\n" + stats;
            }
        }
        holder.author.setText(author != null ? author : "");

        // Duration/length badge overlaid on the thumbnail (YouTube-style). video.badge holds
        // the duration text ("12:34") for normal videos and occasionally a label ("LIVE").
        // Explicit GONE branch matters: cards are recycled, so a badge-less video must clear
        // a badge left over from a recycled holder.
        String badge = video.badge;
        if (badge != null && !badge.isEmpty()) {
            holder.duration.setText(badge);
            holder.duration.setVisibility(View.VISIBLE);
        } else {
            holder.duration.setVisibility(View.GONE);
        }

        bindWatchedBar(holder.progress, holder.duration, video);

        Context thumbCtx = holder.itemView.getContext();
        if (isContextAlive(thumbCtx)) {
            Glide.with(thumbCtx)
                    .load(video.getCardImageUrl())
                    .apply(thumbOptionsFor(holder.style))
                    .into(holder.thumb);
        }

        bindAvatar(holder, video, rawAuthor);

        if (holder.more != null) {
            holder.more.setVisibility(mLongClick != null ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * Channel avatar beside the title on standard cards. The avatar is not in the feed payload, so
     * {@link ChannelAvatarLoader} resolves it per channel; until then (or on failure / when the
     * setting is off) the slot stays GONE and the card looks as before. Tapping it opens the channel.
     */
    private void bindAvatar(ViewHolder holder, Video video, @Nullable String precomputedAuthor) {
        if (holder.avatar == null) {
            return;
        }
        ChannelAvatarLoader loader = ChannelAvatarLoader.instance();
        if (holder.avatarCallback != null) {
            mActiveCallbacks.remove(holder.avatarCallback);
            loader.cancel(holder.avatarChannelId, holder.avatarCallback);
            holder.avatarCallback = null;
        }
        holder.avatar.setClickable(false);
        Context context = holder.itemView.getContext();
        String channelId = ChannelAvatarLoader.keyOf(video, precomputedAuthor);
        holder.avatarChannelId = channelId;
        if (holder.style != STYLE_VIDEO || channelId == null || video.videoId == null
                || !MobileCardAvatarPrefs.isEnabled(context)) {
            // No avatar possible (playlist/chart/channel tiles without a video id, Shorts/playlist
            // styles, setting off): collapse the slot so the text starts at the card edge.
            holder.avatar.setImageDrawable(null);
            holder.avatar.setVisibility(View.GONE);
            return;
        }
        String cached = loader.peek(context, channelId);
        if (cached != null) {
            showAvatar(holder, cached);
            return;
        }
        // Placeholder circle keeps the text from reflowing when the avatar arrives.
        if (isContextAlive(context)) {
            Glide.with(context).clear(holder.avatar);
        }
        holder.avatar.setImageResource(R.drawable.mobile_avatar_placeholder);
        holder.avatar.setVisibility(View.VISIBLE);
        holder.avatarCallback = (id, url) -> {
            mActiveCallbacks.remove(holder.avatarCallback);
            if (id.equals(holder.avatarChannelId) && isContextAlive(holder.itemView.getContext())) {
                showAvatar(holder, url);
            }
        };
        mActiveCallbacks.add(holder.avatarCallback);
        loader.request(context, video, holder.avatarCallback);
    }

    private void showAvatar(ViewHolder holder, String url) {
        Context context = holder.itemView.getContext();
        if (!isContextAlive(context)) {
            return;
        }
        holder.avatar.setVisibility(View.VISIBLE);
        holder.avatar.setClickable(true);
        Glide.with(context).load(url).apply(avatarOptions(context)).into(holder.avatar);
    }

    @Override
    public void onViewRecycled(@NonNull ViewHolder holder) {
        if (holder.avatarCallback != null) {
            mActiveCallbacks.remove(holder.avatarCallback);
            ChannelAvatarLoader.instance().cancel(holder.avatarChannelId, holder.avatarCallback);
            holder.avatarCallback = null;
        }
        Context ctx = holder.itemView.getContext();
        if (isContextAlive(ctx)) {
            Glide.with(ctx).clear(holder.thumb);
            if (holder.avatar != null) {
                Glide.with(ctx).clear(holder.avatar);
            }
        }
        holder.avatarChannelId = null;
        holder.boundVideo = null;
        holder.pressedVideo = null;
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onDetachedFromRecyclerView(recyclerView);
        if (!mActiveCallbacks.isEmpty()) {
            ChannelAvatarLoader loader = ChannelAvatarLoader.instance();
            for (ChannelAvatarLoader.Callback cb : new ArrayList<>(mActiveCallbacks)) {
                loader.cancel(cb);
            }
            mActiveCallbacks.clear();
        }
    }

    /**
     * YouTube-style red "watched" bar along the thumbnail's bottom edge. Same semantics as the
     * TV card ({@code VideoCardPresenter}): tiny progress is rounded up to 1% so it stays visible.
     * Hidden when unknown/unwatched and on Shorts (YouTube shows no bar on Shorts tiles). When
     * shown, the duration badge is lifted above the bar so they don't overlap.
     * Shared with the up-next row ({@code UpNextRowAdapter}).
     */
    public static void bindWatchedBar(ProgressBar bar, TextView badge, Video video) {
        float percent = video.percentWatched;
        boolean show = percent > 0 && !video.isShorts;
        // Explicit GONE branch: views are recycled.
        if (show) {
            bar.setProgress(percent < 1 ? 1 : Math.min(100, Math.round(percent)));
            bar.setVisibility(View.VISIBLE);
        } else {
            bar.setVisibility(View.GONE);
        }

        if (badge.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) badge.getLayoutParams();
            float density = badge.getResources().getDisplayMetrics().density;
            int bottom = Math.round((show ? 4 + 3 : 4) * density);
            if (lp.bottomMargin != bottom) {
                lp.bottomMargin = bottom;
                badge.setLayoutParams(lp);
            }
        }
    }

    static class ViewHolder extends RecyclerView.ViewHolder {
        final int style;
        final View thumbFrame;
        final ImageView thumb;
        final TextView duration;
        final ProgressBar progress;
        final TextView title;
        final TextView author;
        final ImageView avatar; // null on Shorts/playlist cards
        final ImageView more;   // 3-dot overflow button on standard cards
        Video boundVideo;
        Video pressedVideo;
        boolean touchDown;
        int touchSeq;
        String avatarChannelId;
        ChannelAvatarLoader.Callback avatarCallback;

        ViewHolder(View itemView, int style) {
            super(itemView);
            this.style = style;
            thumbFrame = itemView.findViewById(R.id.card_thumb_frame);
            thumb = itemView.findViewById(R.id.card_thumb);
            duration = itemView.findViewById(R.id.card_duration);
            progress = itemView.findViewById(R.id.card_progress);
            title = itemView.findViewById(R.id.card_title);
            author = itemView.findViewById(R.id.card_author);
            avatar = itemView.findViewById(R.id.card_avatar);
            more = itemView.findViewById(R.id.card_more);
        }
    }
}
