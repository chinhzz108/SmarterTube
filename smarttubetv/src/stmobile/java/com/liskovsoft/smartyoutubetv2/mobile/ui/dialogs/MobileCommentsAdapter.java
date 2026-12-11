package com.liskovsoft.smartyoutubetv2.mobile.ui.dialogs;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.PorterDuff;
import android.os.Build;
import android.text.TextUtils;
import android.text.style.ClickableSpan;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.request.RequestOptions;
import com.liskovsoft.mediaserviceinterfaces.data.CommentItem;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.TextLinks;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Phone-native comments list. Renders {@link CommentItem}s YouTube-style (avatar, author, date,
 * message, like and reply counts). Replies expand inline, indented under their parent comment.
 *
 * Pre-scans incoming batches of comments through ONE native Rust {@code scanRichLinksBatch} call
 * and caches the linked {@link CharSequence} directly on each {@link Entry} (plain String with
 * zero Spannable allocation when a comment has no URLs/hashtags/timestamps).
 */
public class MobileCommentsAdapter extends RecyclerView.Adapter<MobileCommentsAdapter.Holder> {
    public interface OnComment {
        void onComment(CommentItem item);
    }

    /** A row: either a top-level comment or an inline-expanded reply under one. */
    private static final class Entry {
        final CommentItem item;
        final boolean isReply;
        final boolean isServerReply;
        CharSequence linkedMessage;

        Entry(CommentItem item, boolean isReply, boolean isServerReply) {
            this.item = item;
            this.isReply = isReply;
            this.isServerReply = isServerReply;
        }
    }

    private final List<Entry> mItems = new ArrayList<>();
    private final OnComment mReplyClick;
    private final OnComment mLikeClick;
    private final OnComment mReplyComposeClick;
    private final TextLinks.TimestampHandler mTimestampHandler;
    private Context mAppContext;
    private int mAccentColor;
    private int mSecondaryColor;
    private int mPadReplyPx;
    private int mPadNormalPx;
    private RequestOptions mAvatarOpts;

    public MobileCommentsAdapter(OnComment replyClick, OnComment likeClick) {
        this(replyClick, likeClick, null, null);
    }

    public MobileCommentsAdapter(OnComment replyClick,
                                 OnComment likeClick,
                                 OnComment replyComposeClick,
                                 TextLinks.TimestampHandler timestampHandler) {
        mReplyClick = replyClick;
        mLikeClick = likeClick;
        mReplyComposeClick = replyComposeClick;
        mTimestampHandler = timestampHandler;
    }

    @Override
    public void onAttachedToRecyclerView(@NonNull RecyclerView recyclerView) {
        super.onAttachedToRecyclerView(recyclerView);
        ensureResources(recyclerView.getContext());
        // Pre-scan any comments queued before attach.
        if (!mItems.isEmpty()) {
            prelinkEntries(mItems, 0, mItems.size());
        }
    }

    private void ensureResources(Context context) {
        if (mAppContext != null || context == null) {
            return;
        }
        mAppContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        mAccentColor = ContextCompat.getColor(context, R.color.mobile_accent);
        mSecondaryColor = ContextCompat.getColor(context, R.color.mobile_text_secondary);
        float density = context.getResources().getDisplayMetrics().density;
        mPadReplyPx = (int) (60 * density);
        mPadNormalPx = (int) (16 * density);
        int avatarPx = Math.max(32, Math.round(36 * density));
        mAvatarOpts = new RequestOptions()
                .circleCrop()
                .format(DecodeFormat.PREFER_RGB_565)
                .override(avatarPx, avatarPx)
                .dontAnimate();
    }

    /** Batch-scans [from, to) entries with ONE Rust JNI call so scroll binds do zero scanning. */
    private void prelinkEntries(List<Entry> list, int from, int to) {
        int count = to - from;
        if (count <= 0 || mAppContext == null) {
            return;
        }
        boolean includeTs = mTimestampHandler != null;
        if (count == 1) {
            Entry e = list.get(from);
            if (e.linkedMessage == null) {
                String msg = e.item.getMessage();
                if (msg == null || msg.isEmpty()) {
                    e.linkedMessage = "";
                } else {
                    int[] matches = TubeTubeRustBridge.scanRichLinks(msg, includeTs);
                    e.linkedMessage = matches.length == 0 ? msg : TextLinks.linkifyMatches(mAppContext, msg, matches, mTimestampHandler);
                }
            }
            return;
        }
        List<String> texts = new ArrayList<>(count);
        List<Entry> targets = new ArrayList<>(count);
        for (int i = from; i < to; i++) {
            Entry e = list.get(i);
            if (e.linkedMessage == null) {
                String msg = e.item.getMessage();
                texts.add(msg != null ? msg : "");
                targets.add(e);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        int[] batch = TubeTubeRustBridge.scanRichLinksBatch(
                TubeTubeRustBridge.packTextsForBatch(texts), includeTs);
        int cursor = 0;
        for (int idx = 0; idx < targets.size(); idx++) {
            int startCursor = cursor;
            while (cursor + 4 < batch.length && batch[cursor] == idx) {
                cursor += 5;
            }
            String text = texts.get(idx);
            targets.get(idx).linkedMessage = startCursor == cursor
                    ? text
                    : TextLinks.linkifyBatchItem(mAppContext, text, batch, startCursor, cursor, mTimestampHandler);
        }
    }

    /** Inserts a newly posted user comment right at the top of the list. */
    public void prependTopLevelComment(CommentItem comment) {
        if (!hasContent(comment)) {
            return;
        }
        mItems.add(0, new Entry(comment, false, false));
        prelinkEntries(mItems, 0, 1);
        notifyItemInserted(0);
    }

    /** Inserts a newly posted user reply directly beneath its parent comment. */
    public void insertUserReply(CommentItem parent, CommentItem reply) {
        if (!hasContent(reply)) {
            return;
        }
        int parentIndex = indexOf(parent);
        if (parentIndex < 0) {
            prependTopLevelComment(reply);
            return;
        }
        int insertAt = parentIndex + 1;
        // Mark isServerReply=false so tapping parent still expands remote replies instead of deleting this reply.
        mItems.add(insertAt, new Entry(reply, true, false));
        prelinkEntries(mItems, insertAt, insertAt + 1);
        notifyItemInserted(insertAt);
    }

    /** Append a page of top-level comments. Returns the number actually added. */
    public int addComments(List<CommentItem> comments) {
        if (comments == null) {
            return 0;
        }
        int start = mItems.size();
        int added = 0;
        for (CommentItem item : comments) {
            if (hasContent(item)) {
                mItems.add(new Entry(item, false, false));
                added++;
            }
        }
        if (added > 0) {
            prelinkEntries(mItems, start, start + added);
            notifyItemRangeInserted(start, added);
        }
        return added;
    }

    /** Replace the whole list with top-level comments (backup restore). */
    public void setComments(List<CommentItem> comments) {
        mItems.clear();
        if (comments != null) {
            for (CommentItem item : comments) {
                if (hasContent(item)) {
                    mItems.add(new Entry(item, false, false));
                }
            }
        }
        if (!mItems.isEmpty()) {
            prelinkEntries(mItems, 0, mItems.size());
        }
        notifyDataSetChanged();
    }

    /** Top-level comments only (expanded replies are re-fetched on demand after a restore). */
    public List<CommentItem> getComments() {
        List<CommentItem> result = new ArrayList<>();
        for (Entry entry : mItems) {
            if (!entry.isReply) {
                result.add(entry.item);
            }
        }
        return result;
    }

    /** Insert replies indented under their parent (after any already-expanded ones). */
    public int insertReplies(CommentItem parent, List<CommentItem> replies) {
        if (replies == null) {
            return 0;
        }
        int parentIndex = indexOf(parent);
        if (parentIndex < 0) {
            return 0;
        }
        // Skip past replies already inserted under this parent.
        int insertAt = parentIndex + 1;
        while (insertAt < mItems.size() && mItems.get(insertAt).isReply) {
            insertAt++;
        }
        int added = 0;
        for (CommentItem reply : replies) {
            if (hasContent(reply)) {
                mItems.add(insertAt + added, new Entry(reply, true, true));
                added++;
            }
        }
        if (added > 0) {
            prelinkEntries(mItems, insertAt, insertAt + added);
            notifyItemRangeInserted(insertAt, added);
        }
        return added;
    }

    public boolean hasExpandedReplies(CommentItem parent) {
        int parentIndex = indexOf(parent);
        if (parentIndex < 0) {
            return false;
        }
        int i = parentIndex + 1;
        while (i < mItems.size() && mItems.get(i).isReply) {
            if (mItems.get(i).isServerReply) {
                return true;
            }
            i++;
        }
        return false;
    }

    public void collapseReplies(CommentItem parent) {
        int parentIndex = indexOf(parent);
        if (parentIndex < 0) {
            return;
        }
        int count = 0;
        while (parentIndex + 1 + count < mItems.size() && mItems.get(parentIndex + 1 + count).isReply) {
            count++;
        }
        if (count > 0) {
            mItems.subList(parentIndex + 1, parentIndex + 1 + count).clear();
            notifyItemRangeRemoved(parentIndex + 1, count);
        }
    }

    /** Replace an item in place (e.g. after a like toggle) and refresh its row. */
    public void update(CommentItem item) {
        if (item == null) {
            return;
        }
        for (int i = 0; i < mItems.size(); i++) {
            Entry entry = mItems.get(i);
            if (sameComment(entry.item, item)) {
                Entry updated = new Entry(item, entry.isReply, entry.isServerReply);
                if (TextUtils.equals(entry.item.getMessage(), item.getMessage())) {
                    updated.linkedMessage = entry.linkedMessage;
                }
                mItems.set(i, updated);
                if (updated.linkedMessage == null) {
                    prelinkEntries(mItems, i, i + 1);
                }
                notifyItemChanged(i);
                return;
            }
        }
    }

    private int indexOf(CommentItem item) {
        if (item == null) {
            return -1;
        }
        for (int i = 0; i < mItems.size(); i++) {
            Entry e = mItems.get(i);
            if (!e.isReply && sameComment(e.item, item)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean sameComment(CommentItem a, CommentItem b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        String idA = a.getId();
        return idA != null && idA.equals(b.getId());
    }

    private static boolean isContextAlive(Context context) {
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
        return c != null;
    }

    /**
     * Some items in a comments response carry no renderable fields at all (ghost rows whose
     * renderer sits at a JSON path the parser doesn't read). Skip those; do NOT use
     * {@code isEmpty()} here — it means "has no replies", which describes every nested reply.
     */
    private static boolean hasContent(CommentItem item) {
        return item != null && (item.getMessage() != null || item.getAuthorName() != null);
    }

    @Override
    public int getItemCount() {
        return mItems.size();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        ensureResources(parent.getContext());
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.mobile_comment_item, parent, false);
        Holder h = new Holder(view);
        // Hoist touch & click listeners once per ViewHolder (zero per-bind allocations).
        h.message.setOnTouchListener((v, ev) -> {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                h.downSpan = TextLinks.spanAt(h.message, ev);
                return h.downSpan != null;
            }
            if (h.downSpan == null) {
                return false;
            }
            if (action == MotionEvent.ACTION_UP && h.downSpan == TextLinks.spanAt(h.message, ev)) {
                h.downSpan.onClick(h.message);
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                h.downSpan = null;
            }
            return true;
        });
        h.itemView.setOnClickListener(v -> {
            if (mReplyClick != null && h.boundHasReplies && h.boundEntry != null && !h.boundEntry.isReply) {
                mReplyClick.onComment(h.boundEntry.item);
            }
        });
        if (h.replyAction != null) {
            h.replyAction.setOnClickListener(v -> {
                if (mReplyComposeClick != null && h.boundEntry != null && !h.boundEntry.isReply
                        && !TextUtils.isEmpty(h.boundEntry.item.getId())) {
                    mReplyComposeClick.onComment(h.boundEntry.item);
                }
            });
        }
        View.OnClickListener likeClick = v -> {
            if (mLikeClick != null && h.boundEntry != null && h.boundEntry.item.getNestedCommentsKey() != null) {
                mLikeClick.onComment(h.boundEntry.item);
            }
        };
        h.likeIcon.setOnClickListener(likeClick);
        h.likeCount.setOnClickListener(likeClick);
        return h;
    }

    @Override
    public void onBindViewHolder(@NonNull Holder h, int position) {
        Entry entry = mItems.get(position);
        CommentItem item = entry.item;
        h.boundEntry = entry;
        h.downSpan = null;

        // Replies indent under their parent (only call setPaddingRelative when value changes).
        int startPad = entry.isReply ? mPadReplyPx : mPadNormalPx;
        if (h.itemView.getPaddingStart() != startPad || h.itemView.getPaddingEnd() != mPadNormalPx) {
            h.itemView.setPaddingRelative(startPad, h.itemView.getPaddingTop(),
                    mPadNormalPx, h.itemView.getPaddingBottom());
        }

        String author = item.getAuthorName() != null ? item.getAuthorName() : "";
        String date = item.getPublishedDate();
        h.authorDate.setText(TextUtils.isEmpty(date) ? author : author + "  ·  " + date);

        if (entry.linkedMessage == null) {
            prelinkEntries(mItems, position, position + 1);
        }
        h.message.setText(entry.linkedMessage != null ? entry.linkedMessage : "");

        String likeCount = item.getLikeCount();
        h.likeCount.setText(likeCount != null ? likeCount : "");

        int likeTint = item.isLiked() ? mAccentColor : mSecondaryColor;
        h.likeIcon.setColorFilter(likeTint, PorterDuff.Mode.SRC_IN);
        h.likeCount.setTextColor(likeTint);

        String replyCount = item.getReplyCount();
        boolean hasReplies = !TextUtils.isEmpty(replyCount) && item.getNestedCommentsKey() != null;
        h.boundHasReplies = hasReplies;
        if (hasReplies) {
            h.replyCount.setVisibility(View.VISIBLE);
            h.replyCount.setText(replyCount);
        } else {
            h.replyCount.setVisibility(View.GONE);
        }

        Context ctx = h.itemView.getContext();
        if (isContextAlive(ctx)) {
            Glide.with(ctx)
                    .load(item.getAuthorPhoto())
                    .apply(mAvatarOpts)
                    .into(h.avatar);
        }

        if (h.replyAction != null) {
            boolean canReply = !entry.isReply && mReplyComposeClick != null && !TextUtils.isEmpty(item.getId());
            h.replyAction.setVisibility(canReply ? View.VISIBLE : View.GONE);
        }

        boolean canLike = item.getNestedCommentsKey() != null;
        h.likeIcon.setClickable(canLike);
        h.likeCount.setClickable(canLike);
    }

    @Override
    public void onViewRecycled(@NonNull Holder holder) {
        super.onViewRecycled(holder);
        holder.boundEntry = null;
        holder.downSpan = null;
        Context ctx = holder.itemView.getContext();
        if (isContextAlive(ctx)) {
            Glide.with(ctx).clear(holder.avatar);
        } else {
            holder.avatar.setImageDrawable(null);
        }
    }

    static class Holder extends RecyclerView.ViewHolder {
        final ImageView avatar;
        final TextView authorDate;
        final TextView message;
        final ImageView likeIcon;
        final TextView likeCount;
        final TextView replyAction;
        final TextView replyCount;
        Entry boundEntry;
        boolean boundHasReplies;
        ClickableSpan downSpan;

        Holder(View v) {
            super(v);
            avatar = v.findViewById(R.id.comment_avatar);
            authorDate = v.findViewById(R.id.comment_author_date);
            message = v.findViewById(R.id.comment_message);
            likeIcon = v.findViewById(R.id.comment_like_icon);
            likeCount = v.findViewById(R.id.comment_like_count);
            replyAction = v.findViewById(R.id.comment_reply_action);
            replyCount = v.findViewById(R.id.comment_reply_count);
        }
    }
}
