package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.app.Activity;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.leanback.widget.Action;
import androidx.leanback.widget.ArrayObjectAdapter;
import androidx.leanback.widget.ObjectAdapter;
import androidx.leanback.widget.PlaybackControlsRow;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.mobile.offline.OfflineDownloads;
import com.liskovsoft.smartyoutubetv2.mobile.offline.OfflineSupport;
import com.liskovsoft.smartyoutubetv2.mobile.cast.CastController;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.manager.PlayerUI;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.SeekBarSegment;
import android.text.TextUtils;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.views.PlaybackView;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.track.SubtitleTrack;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.KakashiMotion;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.SheetDragDismissHelper;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.liskovsoft.smartyoutubetv2.tv.ui.playback.other.VideoPlayerGlue;
import com.liskovsoft.smartyoutubetv2.tv.ui.playback.previewtimebar.StoryboardManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Phone-style player controls for regular videos (#46, the Modern and Tap to pause player styles).
 *
 * The Leanback control rows stay alive but hidden (their action set, state and auto-hide timer keep
 * working); this class draws its own chrome over the video and routes every button through the
 * same glue actions the Leanback buttons use, so behaviour is identical to Classic. Its visibility
 * follows one source of truth, the Leanback overlay state ({@link MobilePlaybackFragment#isOverlayShown()}),
 * checked on every show/hide and on a short poll, so no code path can leave the two out of step.
 *
 * Portrait: top bar (close, CC, settings), centre previous / play-pause / next, time + fullscreen,
 * seek bar along the bottom edge. Landscape adds the title and channel, and an action row (like,
 * dislike, comments, save, share, more) with a More videos button. Everything else the player can
 * do is in the settings sheet, built from the user's own player-button list, so nothing needs a
 * rotation to reach.
 *
 * The seek bar matches the Classic transport row: SponsorBlock and chapter marks
 * ({@link ModernSeekBar}), and while dragging a preview bubble above the thumb with the storyboard
 * frame (upstream's {@link StoryboardManager}), the chapter title and the time.
 */
final class ModernPlayerChrome {
    private static final int POLL_MS = 200;
    private static final int SEEK_MAX = 1000;
    private static final int ACTIVE_TINT = 0xFF38BDF8; // Kakashi Chidori cyan active tint
    private static final int SHEET_MAX_WIDTH_DP = 560;
    private static final int SHEET_ROW_HEIGHT_DP = 52;
    private static final int PREVIEW_WIDTH_DP = 160;
    private static final int PREVIEW_WIDTH_LANDSCAPE_DP = 208;

    private final MobilePlaybackFragment mHost;
    private final Activity mActivity;
    private final View mRoot;
    private final View mTitleBlock;
    private final TextView mTitle;
    private final TextView mChannel;
    private final ImageButton mCc;
    private final ImageButton mPrevious;
    private final ImageButton mPlayPause;
    private final ImageButton mNext;
    private final TextView mTime;
    private final ImageButton mFill;
    private final ImageButton mFullscreen;
    private final ModernSeekBar mSeek;
    private final View mTopBar;
    private final View mCentre;
    private final View mBottom;
    private final View mPreview;
    private final ImageView mPreviewImage;
    private final TextView mPreviewChapter;
    private final TextView mPreviewTime;
    private final StoryboardManager mStoryboard;
    private int mPreviewIndex = -1;
    private final View mActions;
    private final ImageButton mLike;
    private final ImageButton mDislike;

    private final View mSheet;
    private final View mSheetCard;
    private final TextView mSheetTitle;
    private final RecyclerView mSheetList;
    private final SheetDragDismissHelper mSheetDrag;
    private boolean mSheetShowsUpNext;
    private boolean mChromeShown;
    private boolean mSheetClosing;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mPoll = new Runnable() {
        @Override
        public void run() {
            sync();
            mHandler.postDelayed(this, POLL_MS);
        }
    };
    private boolean mLandscape;
    private List<Action> mMoreActions = new ArrayList<>();
    private boolean mUserSeeking;
    private androidx.core.graphics.Insets mCutoutBands = androidx.core.graphics.Insets.NONE;

    /** Returns null if the chrome views aren't in the player layout. */
    static ModernPlayerChrome create(MobilePlaybackFragment host, Activity activity) {
        return activity.findViewById(R.id.mobile_modern_chrome) != null
                && activity.findViewById(R.id.mobile_modern_sheet) != null
                ? new ModernPlayerChrome(host, activity) : null;
    }

    private ModernPlayerChrome(MobilePlaybackFragment host, Activity activity) {
        mHost = host;
        mActivity = activity;
        mRoot = activity.findViewById(R.id.mobile_modern_chrome);
        mTitleBlock = mRoot.findViewById(R.id.modern_title_block);
        mTitle = mRoot.findViewById(R.id.modern_title);
        mChannel = mRoot.findViewById(R.id.modern_channel);
        mCc = mRoot.findViewById(R.id.modern_cc);
        mPrevious = mRoot.findViewById(R.id.modern_previous);
        mPlayPause = mRoot.findViewById(R.id.modern_play_pause);
        mNext = mRoot.findViewById(R.id.modern_next);
        mTime = mRoot.findViewById(R.id.modern_time);
        mFill = mRoot.findViewById(R.id.modern_fill);
        mFullscreen = mRoot.findViewById(R.id.modern_fullscreen);
        mSeek = mRoot.findViewById(R.id.modern_seek);
        mTopBar = mRoot.findViewById(R.id.modern_top_bar);
        mCentre = mRoot.findViewById(R.id.modern_centre);
        mBottom = mRoot.findViewById(R.id.modern_bottom);
        mPreview = mRoot.findViewById(R.id.modern_seek_preview);
        mPreviewImage = mRoot.findViewById(R.id.modern_seek_preview_image);
        mPreviewChapter = mRoot.findViewById(R.id.modern_seek_preview_chapter);
        mPreviewTime = mRoot.findViewById(R.id.modern_seek_preview_time);
        mStoryboard = new StoryboardManager(activity);
        mActions = mRoot.findViewById(R.id.modern_actions);
        mLike = mRoot.findViewById(R.id.modern_like);
        mDislike = mRoot.findViewById(R.id.modern_dislike);

        mSheet = activity.findViewById(R.id.mobile_modern_sheet);
        mSheetCard = mSheet.findViewById(R.id.modern_sheet_card);
        mSheetTitle = mSheet.findViewById(R.id.modern_sheet_title);
        mSheetList = mSheet.findViewById(R.id.modern_sheet_list);
        mSheetList.setLayoutManager(new LinearLayoutManager(activity));
        mSheetDrag = SheetDragDismissHelper.create(
                mSheetCard,
                mSheet,
                () -> mSheetList.canScrollVertically(-1),
                this::finishCloseSheet);

        mRoot.findViewById(R.id.modern_collapse).setOnClickListener(v -> mActivity.onBackPressed());
        mCc.setOnClickListener(v -> clickAction(R.id.lb_control_closed_captioning));
        mCc.setOnLongClickListener(v -> longClickAction(R.id.lb_control_closed_captioning));
        mRoot.findViewById(R.id.modern_settings).setOnClickListener(v -> openActionsSheet());
        mRoot.findViewById(R.id.modern_more).setOnClickListener(v -> openVideoActionsSheet());
        mRoot.findViewById(R.id.modern_previous).setOnClickListener(v -> {
            VideoPlayerGlue glue = mHost.glue();
            if (glue != null) glue.previous();
            mHost.tickle();
        });
        mRoot.findViewById(R.id.modern_next).setOnClickListener(v -> {
            VideoPlayerGlue glue = mHost.glue();
            if (glue != null) glue.next();
            mHost.tickle();
        });
        mPlayPause.setOnClickListener(v -> {
            if (mHost.style().tapTogglesPlayback()) {
                mHost.togglePlaybackFromTap();
            } else {
                mHost.setPlayWhenReady(!mHost.getPlayWhenReady());
                mHost.tickle(); // restart the auto-hide timer
            }
            update();
        });
        if (mFill != null) {
            mFill.setOnClickListener(v -> {
                mHost.toggleFillScreen();
                updateFillButton();
                mHost.tickle();
            });
        }
        mFullscreen.setOnClickListener(v -> {
            if (mActivity instanceof MobilePlaybackActivity) {
                ((MobilePlaybackActivity) mActivity).toggleFullscreen();
            }
        });
        mChannel.setOnClickListener(v -> clickAction(R.id.action_channel));
        mLike.setOnClickListener(v -> clickAction(R.id.action_thumbs_up));
        mDislike.setOnClickListener(v -> clickAction(R.id.action_thumbs_down));
        mRoot.findViewById(R.id.modern_comments).setOnClickListener(v -> clickAction(R.id.action_chat));
        mRoot.findViewById(R.id.modern_save).setOnClickListener(v -> clickAction(R.id.action_playlist_add));
        mRoot.findViewById(R.id.modern_share).setOnClickListener(v -> MobileShareDialog.show(mActivity)); // "start at" option (#83)
        mRoot.findViewById(R.id.modern_more_videos).setOnClickListener(v -> openUpNextSheet());

        mSeek.setMax(SEEK_MAX);
        mSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    long duration = mHost.getDurationMs();
                    mTime.setText(timeWithChapter(duration * progress / SEEK_MAX, duration));
                    updatePreview(progress);
                    mHost.tickle(); // keep the controls up while dragging
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                mUserSeeking = true;
                showPreview(true);
                updatePreview(seekBar.getProgress());
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                long duration = mHost.getDurationMs();
                if (duration > 0) {
                    mHost.setPositionMs(duration * seekBar.getProgress() / SEEK_MAX);
                }
                mUserSeeking = false;
                showPreview(false);
                mHost.tickle();
            }
        });
    }

    // ---- Seek bar extras -----------------------------------------------------------------------

    /** Upstream's loadStoryboard(): the video and its length are known, fetch the storyboard. */
    void loadStoryboard(Video video, long durationMs) {
        mStoryboard.init(video, durationMs);
    }

    /** Upstream's setSeekBarSegments(): null clears (new video), a list adds marks. */
    void setSeekBarSegments(List<SeekBarSegment> segments) {
        mSeek.addSegments(segments);
    }

    private void showPreview(boolean show) {
        if (show) {
            // YouTube-style: the other controls step aside so the preview reads over the video.
            mTopBar.setVisibility(View.INVISIBLE);
            mCentre.setVisibility(View.INVISIBLE);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mPreview.getLayoutParams();
            lp.bottomMargin = mRoot.getHeight() - (mBottom.getTop() + mSeek.getTop());
            mPreview.setLayoutParams(lp);
            mPreviewIndex = -1;
            mPreviewImage.setImageDrawable(null);
            mPreviewImage.setVisibility(mStoryboard.getSeekPositions() != null ? View.VISIBLE : View.GONE);
            mPreview.setVisibility(View.VISIBLE);
        } else {
            mTopBar.setVisibility(View.VISIBLE);
            mCentre.setVisibility(View.VISIBLE);
            mPreview.setVisibility(View.GONE);
            mPreviewIndex = -1;
        }
    }

    private void updatePreview(int progress) {
        long duration = mHost.getDurationMs();
        long position = duration * progress / SEEK_MAX;
        mPreviewTime.setText(format(position));

        String chapter = chapterTitleAt(position);
        mPreviewChapter.setText(chapter != null ? chapter : "");
        mPreviewChapter.setVisibility(chapter != null ? View.VISIBLE : View.GONE);

        // Keep the bubble centred over the thumb, inside the bottom bar's symmetric safe bounds.
        int width = dp(mLandscape ? PREVIEW_WIDTH_LANDSCAPE_DP : PREVIEW_WIDTH_DP);
        int padL = mBottom.getPaddingLeft();
        int padR = mBottom.getPaddingRight();
        int trackWidth = mSeek.getWidth() - mSeek.getPaddingLeft() - mSeek.getPaddingRight();
        float thumbX = mBottom.getLeft() + mSeek.getLeft() + mSeek.getPaddingLeft() + trackWidth * (float) progress / SEEK_MAX;
        float left = Math.max(padL, Math.min(thumbX - width / 2f, mRoot.getWidth() - padR - width));
        mPreview.setTranslationX(left);

        long[] positions = mStoryboard.getSeekPositions();
        if (positions == null || duration <= 0) {
            return;
        }
        mPreviewImage.setVisibility(View.VISIBLE); // the storyboard may have arrived mid-drag
        int index = (int) Math.min(positions.length - 1, position * positions.length / duration);
        if (index == mPreviewIndex) {
            return;
        }
        mPreviewIndex = index;
        mStoryboard.getBitmap(index, bitmap -> {
            // Frames arrive async: drop ones for a position the finger has already left.
            if (mUserSeeking && index == mPreviewIndex) {
                mPreviewImage.setImageBitmap(bitmap);
            }
        });
    }

    /** "1:17 / 19:06 • Chapter title" (YouTube-style), or just the times without chapters. */
    private String timeWithChapter(long positionMs, long durationMs) {
        String chapter = chapterTitleAt(positionMs);
        return chapter != null ? formatTime(positionMs, durationMs) + "  •  " + chapter : formatTime(positionMs, durationMs);
    }

    /** Title of the chapter containing the position, or null if the video has no chapters. */
    private String chapterTitleAt(long positionMs) {
        String title = null;
        for (Video chapter : mHost.chapters()) {
            if (chapter.startTimeMs > positionMs) {
                break;
            }
            title = chapter.getTitle();
        }
        return title;
    }

    /** Start following the overlay state (player resumed). */
    void start() {
        mHandler.removeCallbacks(mPoll);
        mHandler.post(mPoll);
    }

    /** Stop following (player paused / backgrounded). */
    void stop() {
        mHandler.removeCallbacks(mPoll);
    }

    /** Show the chrome with smooth fade transitions when the Leanback overlay state toggles. */
    void sync() {
        boolean show = mHost.style().isModern() && mHost.modernChromeAllowed() && mHost.isOverlayShown();
        if (!show && mSheet.getVisibility() == View.VISIBLE && !mHost.modernChromeAllowed()) {
            closeSheet(); // e.g. entering PIP or switching to a Short
        }
        if (!show && mPreview.getVisibility() == View.VISIBLE) {
            mUserSeeking = false; // hidden mid-drag (rotation, PIP): no stop-tracking callback follows
            showPreview(false);
        }
        if (show != mChromeShown) {
            mChromeShown = show;
            if (show) {
                KakashiMotion.fadeIn(mRoot, 150);
            } else {
                KakashiMotion.fadeOut(mRoot, View.GONE, 190);
            }
        } else if (show && (mRoot.getVisibility() != View.VISIBLE || mRoot.getAlpha() < 0.99f)) {
            mRoot.animate().cancel();
            mRoot.setAlpha(1f);
            mRoot.setVisibility(View.VISIBLE);
        }
        if (show) {
            update();
        }
    }

    /** Portrait strip vs landscape / upright full screen. */
    void applyOrientation(boolean landscape) {
        mLandscape = landscape;
        boolean fullscreen = landscape || mHost.isUprightFullscreen();
        // Never leave top/centre controls hidden if orientation flipped mid-scrub.
        if (mUserSeeking || mPreview.getVisibility() == View.VISIBLE) {
            mUserSeeking = false;
            showPreview(false);
        }
        // Portrait strip keeps the title block's space (it pushes CC/settings to the right) but not its text.
        mTitleBlock.setVisibility(fullscreen ? View.VISIBLE : View.INVISIBLE);
        mActions.setVisibility(fullscreen ? View.VISIBLE : View.GONE);
        if (mFill != null) {
            mFill.setVisibility(fullscreen ? View.VISIBLE : View.GONE);
            updateFillButton();
        }
        applyTransportSizing(fullscreen);
        int previewWidth = dp(landscape ? PREVIEW_WIDTH_LANDSCAPE_DP : PREVIEW_WIDTH_DP);
        ViewGroup.LayoutParams imageLp = mPreviewImage.getLayoutParams();
        imageLp.width = previewWidth;
        imageLp.height = previewWidth * 9 / 16;
        mPreviewImage.setLayoutParams(imageLp);
        ViewGroup.LayoutParams chapterLp = mPreviewChapter.getLayoutParams();
        chapterLp.width = previewWidth;
        mPreviewChapter.setLayoutParams(chapterLp);
        applySidePadding();
        mFullscreen.setImageResource(fullscreen ? R.drawable.ic_modern_fullscreen_exit : R.drawable.ic_modern_fullscreen);
        // Dismiss any open sheet immediately on rotation so the Up-Next adapter returns straight to
        // the portrait RecyclerView without waiting for a 190ms slide-out animation.
        if (mSheet.getVisibility() == View.VISIBLE || mSheetClosing) {
            dismissSheetImmediate();
        }
    }

    /**
     * Scales transport controls & seek bar cleanly between spacious cinema fullscreen and compact
     * portrait 16:9 strip so centre buttons never collide with the bottom timestamp/seek bar.
     */
    private void applyTransportSizing(boolean fullscreen) {
        int sideSize = dp(fullscreen ? 48 : 40);
        int sidePad = dp(fullscreen ? 12 : 10);
        int playSize = dp(fullscreen ? 64 : 52);
        int playPad = dp(fullscreen ? 16 : 13);
        int playMargin = dp(fullscreen ? 44 : 28);
        int seekHeight = dp(fullscreen ? 32 : 24);
        int fsSize = dp(fullscreen ? 42 : 36);
        int fsPad = dp(fullscreen ? 9 : 7);

        resizeButton(mPrevious, sideSize, sidePad, 0);
        resizeButton(mPlayPause, playSize, playPad, playMargin);
        resizeButton(mNext, sideSize, sidePad, 0);
        resizeButton(mFullscreen, fsSize, fsPad, -1);

        ViewGroup.LayoutParams seekLp = mSeek.getLayoutParams();
        if (seekLp != null && seekLp.height != seekHeight) {
            seekLp.height = seekHeight;
            mSeek.setLayoutParams(seekLp);
        }
    }

    private static void resizeButton(View btn, int sizePx, int padPx, int horizMarginPx) {
        if (btn == null) return;
        ViewGroup.LayoutParams lp = btn.getLayoutParams();
        boolean changed = false;
        if (lp != null) {
            if (lp.width != sizePx || lp.height != sizePx) {
                lp.width = sizePx;
                lp.height = sizePx;
                changed = true;
            }
            if (horizMarginPx >= 0 && lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                if (mlp.leftMargin != horizMarginPx || mlp.rightMargin != horizMarginPx) {
                    mlp.leftMargin = horizMarginPx;
                    mlp.rightMargin = horizMarginPx;
                    changed = true;
                }
            }
            if (changed) {
                btn.setLayoutParams(lp);
            }
        }
        if (btn.getPaddingLeft() != padPx || btn.getPaddingTop() != padPx
                || btn.getPaddingRight() != padPx || btn.getPaddingBottom() != padPx) {
            btn.setPadding(padPx, padPx, padPx, padPx);
        }
    }

    /** Cutout bands to keep clear of (#47); only the landscape sides matter here. */
    void setCutoutBands(androidx.core.graphics.Insets bands) {
        mCutoutBands = bands;
        applySidePadding();
    }

    private void applySidePadding() {
        // Root stays full-bleed (0 padding) so top/bottom cinema gradients reach all 4 physical
        // edges and modern_centre stays at the exact geometric centre of the screen.
        // Only the inner header and bottom bar receive symmetric horizontal cutout safe padding
        // so controls look balanced and never collide with a punch-hole camera or edge gestures.
        mRoot.setPadding(0, 0, 0, 0);
        boolean fullscreen = mLandscape || mHost.isUprightFullscreen();
        if (mLandscape) {
            int maxSideCutout = Math.max(mCutoutBands.left, mCutoutBands.right);
            int padH = Math.max(dp(24), maxSideCutout + dp(8));
            int topPad = Math.max(dp(12), mCutoutBands.top + dp(4));
            int bottomPad = Math.max(dp(12), mCutoutBands.bottom + dp(4));
            mTopBar.setPadding(padH, topPad, padH, dp(20));
            mBottom.setPadding(padH, dp(20), padH, bottomPad);
        } else if (fullscreen) {
            int padH = dp(14);
            int topPad = Math.max(dp(24), mCutoutBands.top + dp(8));
            int bottomPad = Math.max(dp(18), mCutoutBands.bottom + dp(8));
            mTopBar.setPadding(padH, topPad, padH, dp(18));
            mBottom.setPadding(padH, dp(20), padH, bottomPad);
        } else {
            mTopBar.setPadding(dp(8), dp(4), dp(8), dp(6));
            mBottom.setPadding(dp(10), dp(4), dp(10), dp(2));
        }
    }

    private void updateFillButton() {
        if (mFill == null) {
            return;
        }
        boolean filled = mHost.isFillScreen();
        mFill.setImageResource(filled ? R.drawable.ic_modern_fit : R.drawable.ic_modern_fill);
        tint(mFill, filled);
    }

    void bindVideo(Video video) {
        mTitle.setText(video != null && video.getTitle() != null ? video.getTitle() : "");
        mChannel.setText(video != null && video.getAuthor() != null ? video.getAuthor() : "");
        if (mSheetShowsUpNext) {
            closeSheet(); // a video picked from More videos is now playing
        }
    }

    /** Refresh the play/pause icon, time, seek bar and toggle states. */
    void update() {
        if (mRoot.getVisibility() != View.VISIBLE) {
            return;
        }
        mPlayPause.setImageResource(mHost.getPlayWhenReady() ? R.drawable.ic_shorts_pause : R.drawable.ic_shorts_play);
        long duration = mHost.getDurationMs();
        if (!mUserSeeking) {
            long position = mHost.getPositionMs();
            mTime.setText(timeWithChapter(position, duration));
            mSeek.setProgress(duration > 0 ? (int) (position * SEEK_MAX / duration) : 0);
        }
        mCc.setAlpha(isOn(R.id.lb_control_closed_captioning) ? 1f : 0.6f);
        tint(mLike, isOn(R.id.action_thumbs_up));
        tint(mDislike, isOn(R.id.action_thumbs_down));
        updateFillButton();
    }

    // ---- Sheet ---------------------------------------------------------------------------------

    boolean isSheetOpen() {
        return mSheet.getVisibility() == View.VISIBLE;
    }

    /** Touch routing while the sheet is open: supports swipe-down-to-dismiss + tap outside. */
    boolean handleSheetTouch(MotionEvent event) {
        if (mSheetClosing) {
            return true;
        }
        int[] loc = new int[2];
        mSheetCard.getLocationOnScreen(loc);
        boolean inside = event.getRawX() >= loc[0] && event.getRawX() <= loc[0] + mSheetCard.getWidth()
                && event.getRawY() >= loc[1] && event.getRawY() <= loc[1] + mSheetCard.getHeight();
        if (inside || mSheetDrag.isDragging()) {
            int[] listLoc = new int[2];
            mSheetList.getLocationOnScreen(listLoc);
            boolean onHeader = event.getRawY() < listLoc[1];
            if (mSheetDrag.onTouchEvent(event, onHeader)) {
                return true;
            }
            return false;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            closeSheet();
        }
        return true;
    }

    /** Animates the sheet down and hides it; returns whether it was open (for Back). */
    boolean closeSheet() {
        if (mSheet.getVisibility() != View.VISIBLE || mSheetClosing) {
            return false;
        }
        mSheetClosing = true;
        int h = mSheetCard.getHeight() > 0 ? mSheetCard.getHeight() : dp(320);
        mSheet.animate().cancel();
        mSheetCard.animate().cancel();
        mSheet.animate().alpha(0f).setDuration(170).setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN).start();
        mSheetCard.animate()
                .translationY(h)
                .setDuration(190)
                .setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN)
                .withEndAction(this::finishCloseSheet)
                .start();
        return true;
    }

    private void dismissSheetImmediate() {
        mSheet.animate().cancel();
        mSheetCard.animate().cancel();
        finishCloseSheet();
    }

    private void finishCloseSheet() {
        mSheetClosing = false;
        mSheet.setVisibility(View.GONE);
        mSheet.setAlpha(1f);
        mSheetCard.setTranslationY(0f);
        if (mSheetShowsUpNext) {
            // Hand the up-next adapter back to the portrait panel's list.
            mSheetList.setAdapter(null);
            RecyclerView panelList = mHost.upNextList();
            if (panelList != null) panelList.setAdapter(mHost.upNextAdapter());
            mSheetShowsUpNext = false;
        } else {
            mSheetList.setAdapter(null);
        }
    }

    private void openActionsSheet() {
        List<Action> actions = new ArrayList<>();
        // The CC button is an on/off toggle once a track was chosen; its language picker is a long-press,
        // undiscoverable on a phone. This row (always present, independent of the "Setup player buttons"
        // list) opens the picker.
        Action subtitles = new Action(R.id.lb_control_closed_captioning, mActivity.getString(R.string.subtitle_category_title));
        subtitles.setIcon(mCc.getDrawable());
        actions.add(subtitles);
        if (audioTrackChoices().size() > 1) { // dubbed / multi-language audio only
            actions.add(new Action(R.id.action_mobile_audio_track, mActivity.getString(R.string.mobile_player_audio_track)));
        }
        List<Action> more = new ArrayList<>();
        for (Action action : rowActions()) {
            // AFR is a TV feature; the video actions have the landscape "..." button (portrait: the panel).
            if (isOnScreen(action) || action.getId() == R.id.action_afr || isVideoAction(action)) {
                continue;
            }
            (isRarelyUsed(action) ? more : actions).add(action);
        }
        // Like YouTube's sheet: the everyday settings first, the rest one level down.
        if (!more.isEmpty()) {
            Action moreRow = new Action(R.id.action_mobile_more, mActivity.getString(R.string.mobile_player_more));
            moreRow.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_modern_more));
            actions.add(moreRow);
            mMoreActions = more;
        }
        if (OfflineSupport.isSupported() && canSaveOffline()) {
            Action saveOffline = new Action(R.id.action_mobile_save_offline, mActivity.getString(R.string.mobile_offline_player_row));
            saveOffline.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_modern_save));
            actions.add(saveOffline);
        }
        // Send this video to a SmartTube TV on the same Wi-Fi; hidden when there is no Wi-Fi/Ethernet.
        CastController cast = CastController.instance(mActivity);
        if (cast.isConnected() || CastController.isAvailable(mActivity)) {
            Action playOnTv = new Action(R.id.action_mobile_play_on_tv, cast.isConnected()
                    ? mActivity.getString(R.string.mobile_cast_playing_on, cast.tvName())
                    : mActivity.getString(R.string.mobile_cast_play_on_tv));
            playOnTv.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_cast));
            actions.add(playOnTv);
        }
        // The app's Settings screen, opened over the player so Back returns to this video.
        Action appSettings = new Action(R.id.action_mobile_app_settings, mActivity.getString(R.string.mobile_app_settings));
        appSettings.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_modern_settings));
        actions.add(appSettings);
        mSheetTitle.setText(R.string.mobile_player_settings);
        mSheetList.setAdapter(new ActionAdapter(actions));
        showSheet(Math.min(actions.size() * dp(SHEET_ROW_HEIGHT_DP), maxSheetListHeight()));
    }

    /** Offline saving needs a regular (not live) video with an id. */
    private boolean canSaveOffline() {
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        Video video = player != null ? player.getVideo() : null;
        return video != null && video.videoId != null && !video.isLive;
    }

    private void saveCurrentOffline() {
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        Video video = player != null ? player.getVideo() : null;
        if (video != null) {
            OfflineDownloads.saveWithNotice(mActivity, video.videoId, video.title, video.author);
        }
    }

    /** One entry per audio language of the current video (best-sorted track of each), selected one flagged. */
    private List<FormatItem> audioTrackChoices() {
        List<FormatItem> result = new ArrayList<>();
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        List<FormatItem> formats = player != null && player.isEngineInitialized() ? player.getAudioFormats() : null;
        if (formats == null) {
            return result;
        }
        List<String> seen = new ArrayList<>();
        for (FormatItem format : formats) {
            if (format == null || format.getFormatId() == null) { // skips the fake "disabled" entry
                continue;
            }
            String key = SubtitleTrack.trim(format.getLanguage());
            key = key == null ? "" : key;
            if (!seen.contains(key)) {
                seen.add(key);
                result.add(format);
            }
        }
        return result;
    }

    private void openAudioTrackSheet() {
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        FormatItem current = player != null ? player.getAudioFormat() : null;
        String currentKey = current != null && current.getLanguage() != null ? SubtitleTrack.trim(current.getLanguage()) : "";
        List<Action> rows = new ArrayList<>();
        rows.add(new Action(R.id.action_mobile_back, mActivity.getString(R.string.mobile_player_back_to_settings)));
        for (FormatItem format : audioTrackChoices()) {
            String language = SubtitleTrack.trim(format.getLanguage());
            String name = TextUtils.isEmpty(language) ? mActivity.getString(R.string.original_lang) : language;
            boolean selected = (language == null ? "" : language).equals(currentKey);
            rows.add(new AudioTrackAction(format, selected ? "✓  " + name : name));
        }
        mSheetTitle.setText(R.string.mobile_player_audio_track);
        mSheetList.setAdapter(new ActionAdapter(rows));
        showSheet(Math.min(rows.size() * dp(SHEET_ROW_HEIGHT_DP), maxSheetListHeight()));
    }

    /** Applies for this video only; the persisted audio preference (Video settings) is left alone. */
    private void applyAudioTrack(FormatItem format) {
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        if (player == null) {
            return;
        }
        player.setFormat(format);
        if (!player.containsMedia()) {
            player.reloadPlayback();
        }
    }

    private static final class AudioTrackAction extends Action {
        final FormatItem format;

        AudioTrackAction(FormatItem format, String label) {
            super(R.id.action_mobile_audio_track_item, label);
            this.format = format;
        }
    }

    /** The landscape "..." button: things to do with this video, as opposed to the gear's player settings. */
    private void openVideoActionsSheet() {
        List<Action> actions = new ArrayList<>();
        for (Action action : rowActions()) {
            if (isVideoAction(action) && !isOnScreen(action)) {
                actions.add(action);
            }
        }
        if (actions.isEmpty()) {
            openActionsSheet(); // none of them enabled in "Setup player buttons"
            return;
        }
        mSheetTitle.setText(R.string.mobile_player_more);
        mSheetList.setAdapter(new ActionAdapter(actions));
        showSheet(Math.min(actions.size() * dp(SHEET_ROW_HEIGHT_DP), maxSheetListHeight()));
    }

    private void openMoreSheet() {
        mSheetTitle.setText(R.string.mobile_player_more);
        // First row leads back to the gear sheet this list was opened from.
        List<Action> rows = new ArrayList<>();
        rows.add(new Action(R.id.action_mobile_back, mActivity.getString(R.string.mobile_player_back_to_settings)));
        rows.addAll(mMoreActions);
        mSheetList.setAdapter(new ActionAdapter(rows));
        showSheet(Math.min(rows.size() * dp(SHEET_ROW_HEIGHT_DP), maxSheetListHeight()));
    }

    private void openUpNextSheet() {
        UpNextRowAdapter adapter = mHost.upNextAdapter();
        if (adapter == null) {
            return;
        }
        // One adapter, one list at a time: borrow it from the (hidden in landscape) portrait panel.
        RecyclerView panelList = mHost.upNextList();
        if (panelList != null) panelList.setAdapter(null);
        mSheetShowsUpNext = true;
        mSheetTitle.setText(R.string.mobile_player_more_videos);
        mSheetList.setAdapter(adapter);
        showSheet(maxSheetListHeight());
    }

    private void showSheet(int listHeight) {
        mSheetClosing = false;
        ViewGroup.LayoutParams listLp = mSheetList.getLayoutParams();
        listLp.height = listHeight;
        mSheetList.setLayoutParams(listLp);
        ViewGroup.LayoutParams cardLp = mSheetCard.getLayoutParams();
        int screenWidth = mSheet.getWidth() > 0
                ? mSheet.getWidth()
                : mActivity.getResources().getDisplayMetrics().widthPixels;
        cardLp.width = mLandscape ? Math.min(dp(SHEET_MAX_WIDTH_DP), screenWidth) : ViewGroup.LayoutParams.MATCH_PARENT;
        mSheetCard.setLayoutParams(cardLp);
        mSheetList.scrollToPosition(0);

        boolean alreadyOpen = mSheet.getVisibility() == View.VISIBLE;
        mSheet.setVisibility(View.VISIBLE);
        mSheet.bringToFront();
        if (!alreadyOpen) {
            mSheet.animate().cancel();
            mSheetCard.animate().cancel();
            mSheet.setAlpha(0f);
            mSheet.animate().alpha(1f).setDuration(180).setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN).start();
            mSheetCard.post(() -> {
                int h = mSheetCard.getHeight() > 0 ? mSheetCard.getHeight() : dp(320);
                mSheetCard.setTranslationY(h);
                mSheetCard.animate()
                        .translationY(0f)
                        .setDuration(240)
                        .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                        .start();
            });
        }
    }

    private int maxSheetListHeight() {
        View parent = (View) mSheet.getParent();
        int height = parent != null && parent.getHeight() > 0
                ? parent.getHeight() : mActivity.getResources().getDisplayMetrics().heightPixels;
        return (int) (height * (mLandscape ? 0.7f : 0.55f));
    }

    /** Actions shown as their own buttons in this orientation don't need a sheet row. */
    private boolean isOnScreen(Action action) {
        if (action instanceof PlaybackControlsRow.PlayPauseAction
                || action instanceof PlaybackControlsRow.SkipPreviousAction
                || action instanceof PlaybackControlsRow.SkipNextAction) {
            return true;
        }
        long id = action.getId();
        if (id == R.id.lb_control_closed_captioning) {
            return true;
        }
        // Like/dislike are on screen in both orientations (portrait: the panel under the video).
        if (id == R.id.action_thumbs_up || id == R.id.action_thumbs_down) {
            return true;
        }
        // Comments, save and share: the landscape action row, or the portrait panel under the video.
        // Channel: the landscape title block, or the portrait panel's channel row.
        if (id == R.id.action_chat || id == R.id.action_playlist_add || id == R.id.action_share
                || id == R.id.action_channel) {
            return true;
        }
        // Portrait only: the panel has Subscribe and Queue buttons, and the title opens the description.
        return !mLandscape && (id == R.id.action_subscribe || id == R.id.action_playback_queue
                || id == R.id.action_info);
    }

    private static boolean isVideoAction(Action action) {
        long id = action.getId();
        return id == R.id.action_subscribe || id == R.id.action_playback_queue || id == R.id.action_info;
    }

    /** Actions that go behind the sheet's "More" row. */
    private static boolean isRarelyUsed(Action action) {
        long id = action.getId();
        return id == R.id.action_video_zoom || id == R.id.action_seek_interval || id == R.id.action_sound_off
                || id == R.id.action_screen_dimming || id == R.id.action_pip || id == R.id.action_rotate
                || id == R.id.action_flip || id == R.id.action_video_stats || id == R.id.action_search;
    }

    // ---- Actions -------------------------------------------------------------------------------

    /** The glue's full action set (the user's "Setup player buttons" list), in row order. */
    private List<Action> rowActions() {
        List<Action> result = new ArrayList<>();
        VideoPlayerGlue glue = mHost.glue();
        if (glue == null || glue.getControlsRow() == null) {
            return result;
        }
        addActions(result, glue.getControlsRow().getPrimaryActionsAdapter());
        addActions(result, glue.getControlsRow().getSecondaryActionsAdapter());
        return result;
    }

    private static void addActions(List<Action> result, ObjectAdapter adapter) {
        if (!(adapter instanceof ArrayObjectAdapter)) {
            return;
        }
        ArrayObjectAdapter array = (ArrayObjectAdapter) adapter;
        for (int i = 0; i < array.size(); i++) {
            if (array.get(i) instanceof Action) {
                result.add((Action) array.get(i));
            }
        }
    }

    private Action findAction(int id) {
        for (Action action : rowActions()) {
            if (action.getId() == id) {
                return action;
            }
        }
        return null;
    }

    /**
     * Same path as tapping the Leanback button (multi-state actions step their state there). If the
     * user removed that button from their player-button list, fall back to the presenter directly.
     */
    private void clickAction(int id) {
        VideoPlayerGlue glue = mHost.glue();
        Action action = findAction(id);
        if (glue != null && action != null) {
            glue.onActionClicked(action);
        } else {
            PlaybackPresenter.instance(mActivity).onButtonClicked(id, isOn(id) ? PlayerUI.BUTTON_ON : PlayerUI.BUTTON_OFF);
        }
        mHost.tickle();
        update();
    }

    private boolean longClickAction(int id) {
        VideoPlayerGlue glue = mHost.glue();
        Action action = findAction(id);
        if (glue != null && action != null) {
            return glue.onActionLongClicked(action);
        }
        return false;
    }

    private boolean isOn(int id) {
        return mHost.getButtonState(id) == PlayerUI.BUTTON_ON;
    }

    private static void tint(ImageView view, boolean active) {
        if (active) {
            view.setColorFilter(ACTIVE_TINT);
        } else {
            view.clearColorFilter();
        }
    }

    private int dp(int value) {
        return (int) (value * mActivity.getResources().getDisplayMetrics().density);
    }

    private static String formatTime(long positionMs, long durationMs) {
        return format(positionMs) + " / " + (durationMs > 0 ? format(durationMs) : "--:--");
    }

    private static String format(long ms) {
        long total = Math.max(0, ms / 1000);
        long hours = total / 3600;
        long minutes = (total % 3600) / 60;
        long seconds = total % 60;
        return hours > 0
                ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
                : String.format(java.util.Locale.ROOT, "%d:%02d", minutes, seconds);
    }

    /** Rows of the settings sheet: every player action not already on screen. */
    private final class ActionAdapter extends RecyclerView.Adapter<ActionAdapter.Holder> {
        private final List<Action> mItems;

        ActionAdapter(List<Action> items) {
            mItems = items;
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.mobile_modern_sheet_row, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder holder, int position) {
            Action action = mItems.get(position);
            Drawable icon = action.getIcon();
            holder.icon.setImageDrawable(icon != null ? icon.getConstantState() != null
                    ? icon.getConstantState().newDrawable().mutate() : icon : null);
            CharSequence label = action.getLabel1() != null ? action.getLabel1() : action.getLabel2();
            holder.label.setText(label != null ? label : "");
            holder.itemView.setOnClickListener(v -> {
                if (action.getId() == R.id.action_mobile_back) {
                    openActionsSheet();
                    return;
                }
                if (action.getId() == R.id.action_mobile_more) {
                    openMoreSheet(); // swap the list in place
                    return;
                }
                if (action.getId() == R.id.action_mobile_audio_track) {
                    openAudioTrackSheet();
                    return;
                }
                if (action instanceof AudioTrackAction) {
                    closeSheet();
                    applyAudioTrack(((AudioTrackAction) action).format);
                    return;
                }
                closeSheet();
                if (action.getId() == R.id.lb_control_closed_captioning) {
                    // Subtitle language picker, not the on/off toggle.
                    PlaybackPresenter.instance(mActivity).onButtonLongClicked(R.id.lb_control_closed_captioning,
                            isOn(R.id.lb_control_closed_captioning) ? PlayerUI.BUTTON_ON : PlayerUI.BUTTON_OFF);
                    return;
                }
                if (action.getId() == R.id.action_mobile_save_offline) {
                    saveCurrentOffline();
                    return;
                }
                if (action.getId() == R.id.action_mobile_app_settings) {
                    mHost.openAppSettings();
                    return;
                }
                if (action.getId() == R.id.action_mobile_play_on_tv) {
                    mHost.playOnTv();
                    return;
                }
                VideoPlayerGlue glue = mHost.glue();
                if (glue != null) glue.onActionClicked(action);
            });
            holder.itemView.setOnLongClickListener(v -> {
                closeSheet();
                VideoPlayerGlue glue = mHost.glue();
                return glue != null && glue.onActionLongClicked(action);
            });
        }

        @Override
        public int getItemCount() {
            return mItems.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            final ImageView icon;
            final TextView label;

            Holder(View view) {
                super(view);
                icon = view.findViewById(R.id.modern_sheet_row_icon);
                label = view.findViewById(R.id.modern_sheet_row_label);
            }
        }
    }
}
