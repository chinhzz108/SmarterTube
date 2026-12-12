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
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.leanback.widget.Action;
import androidx.leanback.widget.ArrayObjectAdapter;
import androidx.leanback.widget.ObjectAdapter;
import androidx.leanback.widget.PlaybackControlsRow;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers.SponsorBlockController;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.manager.PlayerConstants;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.settings.SponsorBlockSettingsPresenter;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;
import com.liskovsoft.smartyoutubetv2.common.prefs.SponsorBlockData;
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
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobilePlayerStylePrefs;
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
    private static final int POLL_VISIBLE_MS = 200;
    private static final int POLL_HIDDEN_MS = 2_500;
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
    private final View mLockOverlay;
    private final View mUnlockPill;
    private boolean mScreenLocked;
    private final Runnable mHideUnlockPill = this::hideUnlockPill;
    private boolean mSheetShowsUpNext;
    private boolean mChromeShown;
    private boolean mSheetClosing;
    private String mHealedBlackVideoId;
    private String mBoundVideoId;

    private boolean mPolling;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mPoll = new Runnable() {
        @Override
        public void run() {
            if (!mPolling) {
                return;
            }
            sync();
            if (mPolling) {
                mHandler.postDelayed(this, mChromeShown ? POLL_VISIBLE_MS : POLL_HIDDEN_MS);
            }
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
        mLockOverlay = activity.findViewById(R.id.mobile_screen_lock_overlay);
        mUnlockPill = activity.findViewById(R.id.mobile_screen_unlock_pill);
        if (mUnlockPill != null) {
            mUnlockPill.setOnClickListener(v -> setScreenLocked(false));
        }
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
        mLike.setOnClickListener(v -> {
            mHost.noteUserLikeInteraction();
            clickAction(R.id.action_thumbs_up);
        });
        mDislike.setOnClickListener(v -> {
            mHost.noteUserLikeInteraction();
            clickAction(R.id.action_thumbs_down);
        });
        mRoot.findViewById(R.id.modern_comments).setOnClickListener(v -> clickAction(R.id.action_chat));
        mRoot.findViewById(R.id.modern_save).setOnClickListener(v -> clickAction(R.id.action_playlist_add));
        mRoot.findViewById(R.id.modern_share).setOnClickListener(v -> MobileShareDialog.show(mActivity)); // "start at" option (#83)
        mRoot.findViewById(R.id.modern_more_videos).setOnClickListener(v -> openUpNextSheet());

        mSeek.setMax(SEEK_MAX);
        mSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private long mLastDragTickleMs;
            private String mLastPreviewChapter;

            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    long duration = mHost.getDurationMs();
                    long pos = duration * progress / SEEK_MAX;
                    mTime.setText(timeWithChapter(pos, duration));
                    updatePreview(progress, pos, duration);
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - mLastDragTickleMs >= 300L) {
                        mLastDragTickleMs = now;
                        mHost.tickle(); // keep the controls up while dragging without 120Hz View thrash
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                mUserSeeking = true;
                mLastDragTickleMs = android.os.SystemClock.uptimeMillis();
                mLastPreviewChapter = null;
                showPreview(true);
                long duration = mHost.getDurationMs();
                int progress = seekBar.getProgress();
                updatePreview(progress, duration * progress / SEEK_MAX, duration);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (!mUserSeeking) {
                    showPreview(false);
                    return;
                }
                long duration = mHost.getDurationMs();
                if (duration > 0) {
                    mHost.setPositionMs(duration * seekBar.getProgress() / SEEK_MAX);
                }
                mUserSeeking = false;
                mLastPreviewChapter = null;
                showPreview(false);
                mHost.tickle();
            }

            private void updatePreview(int progress, long position, long duration) {
                mPreviewTime.setText(format(position));

                String chapter = chapterTitleAt(position);
                if (!android.text.TextUtils.equals(chapter, mLastPreviewChapter)) {
                    mLastPreviewChapter = chapter;
                    mPreviewChapter.setText(chapter != null ? chapter : "");
                    mPreviewChapter.setVisibility(chapter != null ? View.VISIBLE : View.GONE);
                }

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
        });
    }

    // ---- Seek bar extras -----------------------------------------------------------------------

    /** Upstream's loadStoryboard(): the video and its length are known, fetch the storyboard. */
    void loadStoryboard(Video video, long durationMs) {
        mStoryboard.init(video, durationMs);
    }

    /** Upstream's setSeekBarSegments(): null clears SponsorBlock range marks, a list adds marks. */
    void setSeekBarSegments(List<SeekBarSegment> segments) {
        if (segments == null) {
            mSeek.clearRangeSegments();
        } else {
            mSeek.addSegments(segments);
        }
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
        mPolling = true;
        mHandler.removeCallbacks(mPoll);
        mHandler.post(mPoll);
    }

    /** Cancels any active SeekBar scrub cleanly without issuing a seek. */
    private void cancelSeeking() {
        if (mUserSeeking || (mPreview != null && mPreview.getVisibility() == View.VISIBLE)) {
            mUserSeeking = false;
            mLastPreviewChapter = null;
            showPreview(false);
        }
    }

    /** Stop following (player paused / backgrounded). */
    void stop() {
        mPolling = false;
        mHandler.removeCallbacks(mPoll);
        mHandler.removeCallbacks(mHideUnlockPill);
        mSheetDrag.cancel();
        cancelSeeking();
    }

    /** Full teardown when the fragment view is destroyed. */
    void destroy() {
        mPolling = false;
        mHandler.removeCallbacksAndMessages(null);
        mSheetDrag.cancel();
        dismissSheetImmediate();
        mStoryboard.init(null, 0);
        mScreenLocked = false;
    }

    /** Show the chrome with smooth fade transitions when the Leanback overlay state toggles. */
    void sync() {
        boolean allowed = mHost.modernChromeAllowed();
        if (!allowed && mScreenLocked) {
            setScreenLocked(false, true); // entering PiP or Shorts must never stay locked
        }
        boolean show = mHost.style().isModern() && allowed && mHost.isOverlayShown();
        if (!show && mSheet.getVisibility() == View.VISIBLE && !allowed) {
            closeSheet(); // e.g. entering PIP or switching to a Short
        }
        if (!show) {
            cancelSeeking();
        }
        if (show != mChromeShown) {
            mChromeShown = show;
            if (show) {
                KakashiMotion.fadeIn(mRoot, 150);
                // Immediately switch back to 200ms smooth seekbar polling when controls become visible.
                if (mPolling) {
                    mHandler.removeCallbacks(mPoll);
                    mHandler.postDelayed(mPoll, POLL_VISIBLE_MS);
                }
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
        } else {
            // Keep the portrait cyan Quality pill accurate even while controls are auto-hidden,
            // and auto-heal if ExoPlayer ever ended up with NO_VIDEO while playing audio.
            mHost.refreshPortraitQualityBadge(currentQualityBadgeLabel());
        }
        healActiveBlackVideoIfNeeded();
    }

    /** Runtime safety net: if audio is playing with NO_VIDEO selected in foreground, restore video. */
    private void healActiveBlackVideoIfNeeded() {
        if (mHost.isBackgroundAudioOnly()) {
            return;
        }
        if (mHost.hasPendingVideoRestore()) {
            mHost.retryPendingVideoRestore();
            return;
        }
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        if (player == null || !player.isEngineInitialized() || !player.containsMedia()) {
            return;
        }
        Video video = player.getVideo();
        String videoId = video != null ? video.videoId : null;
        if (videoId == null || videoId.equals(mHealedBlackVideoId)) {
            return;
        }
        FormatItem active = player.getVideoFormat();
        if (active != null && active.isDefault()) {
            List<FormatItem> available = player.getVideoFormats();
            if (available != null && available.size() > 1) {
                mHealedBlackVideoId = videoId;
                FormatItem safeAuto = MobilePlayerStylePrefs.resolveSafeAutoVideoFormat(mActivity);
                PlayerData pd = PlayerData.instance(mActivity);
                pd.setTempVideoFormat(null);
                pd.setFormat(safeAuto);
                pd.persistNow();
                MobilePlayerStylePrefs.setAutoVideoQuality(mActivity, true);
                player.setFormat(safeAuto);
                android.util.Log.w("TubeTubePlayback", "Auto-healed active NO_VIDEO track for " + videoId);
            }
        }
    }

    /** Portrait strip vs landscape / upright full screen. */
    void applyOrientation(boolean landscape) {
        mLandscape = landscape;
        boolean fullscreen = landscape || mHost.isUprightFullscreen();
        // Never leave top/centre controls hidden if orientation flipped mid-scrub.
        cancelSeeking();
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
        int sideSize = dp(fullscreen ? 60 : 50);
        int sidePad = dp(fullscreen ? 14 : 12);
        int playSize = dp(fullscreen ? 80 : 66);
        int playPad = dp(fullscreen ? 17 : 14);
        int playMargin = dp(fullscreen ? 50 : 34);
        int seekHeight = dp(fullscreen ? 26 : 24);
        int fsSize = dp(fullscreen ? 38 : 36);
        int fsPad = dp(fullscreen ? 8 : 7);

        resizeButton(mPrevious, sideSize, sidePad, 0);
        resizeButton(mPlayPause, playSize, playPad, playMargin);
        resizeButton(mNext, sideSize, sidePad, 0);
        resizeButton(mFill, fsSize, fsPad, -1);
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
            int topPad = Math.max(dp(10), mCutoutBands.top + dp(4));
            int bottomPad = Math.max(dp(10), mCutoutBands.bottom + dp(4));
            mTopBar.setPadding(padH, topPad, padH, dp(14));
            mBottom.setPadding(padH, dp(10), padH, bottomPad);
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
        String videoId = video != null ? video.videoId : null;
        if (!TextUtils.equals(videoId, mBoundVideoId)) {
            mBoundVideoId = videoId;
            cancelSeeking();
            mSeek.setSecondaryProgress(0);
            mSeek.addSegments(null);
        }
        mTitle.setText(video != null && video.getTitle() != null ? video.getTitle() : "");
        mChannel.setText(video != null && video.getAuthor() != null ? video.getAuthor() : "");
        if (mSheetShowsUpNext) {
            closeSheet(); // a video picked from More videos is now playing
        }
    }

    /** Refresh the play/pause icon, time, seek bar (played + buffered) and toggle states. */
    void update() {
        if (mRoot.getVisibility() != View.VISIBLE) {
            return;
        }
        mPlayPause.setImageResource(mHost.getPlayWhenReady() ? R.drawable.ic_shorts_pause : R.drawable.ic_shorts_play);
        long duration = mHost.getDurationMs();
        long position = mHost.getPositionMs();
        if (!mUserSeeking) {
            mTime.setText(timeWithChapter(position, duration));
            mSeek.setProgress(duration > 0 ? (int) (Math.max(0L, position) * SEEK_MAX / duration) : 0);
        }
        mSeek.setSecondaryProgress(ModernSeekBar.computeBufferedProgress(
                position, mHost.getBufferedPositionMs(), duration, SEEK_MAX));
        mCc.setAlpha(isOn(R.id.lb_control_closed_captioning) ? 1f : 0.6f);
        tint(mLike, isOn(R.id.action_thumbs_up));
        tint(mDislike, isOn(R.id.action_thumbs_down));
        updateFillButton();
        mHost.refreshPortraitQualityBadge(currentQualityBadgeLabel());
    }

    // ---- Screen Lock ---------------------------------------------------------------------------

    boolean isScreenLocked() {
        return mScreenLocked;
    }

    void setScreenLocked(boolean locked) {
        setScreenLocked(locked, false);
    }

    private void setScreenLocked(boolean locked, boolean quiet) {
        if (mLockOverlay == null) {
            mScreenLocked = false;
            return;
        }
        mScreenLocked = locked;
        mHandler.removeCallbacks(mHideUnlockPill);
        if (locked) {
            closeSheet();
            mHost.hideControlsOverlay(false);
            mLockOverlay.setVisibility(View.VISIBLE);
            mLockOverlay.bringToFront();
            revealUnlockPill();
        } else {
            mLockOverlay.setVisibility(View.GONE);
            if (!quiet) {
                Toast.makeText(mActivity, R.string.mobile_screen_unlocked_toast, Toast.LENGTH_SHORT).show();
                mHost.tickle();
            }
        }
    }

    private void hideUnlockPill() {
        if (mUnlockPill != null && mScreenLocked) {
            mUnlockPill.animate().alpha(0f).setDuration(260).start();
        }
    }

    void revealUnlockPill() {
        if (mUnlockPill == null) {
            return;
        }
        mHandler.removeCallbacks(mHideUnlockPill);
        mUnlockPill.animate().cancel();
        mUnlockPill.setAlpha(1f);
        mHandler.postDelayed(mHideUnlockPill, 2800);
    }

    boolean handleLockedTouch(MotionEvent event) {
        if (!mScreenLocked) {
            return false;
        }
        if (mUnlockPill != null && mUnlockPill.getAlpha() > 0.15f) {
            int[] loc = new int[2];
            mUnlockPill.getLocationOnScreen(loc);
            boolean onPill = event.getRawX() >= loc[0] && event.getRawX() <= loc[0] + mUnlockPill.getWidth()
                    && event.getRawY() >= loc[1] && event.getRawY() <= loc[1] + mUnlockPill.getHeight();
            if (onPill) {
                if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    KakashiMotion.hapticTick(mUnlockPill);
                    setScreenLocked(false);
                }
                return true;
            }
        }
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            revealUnlockPill();
        }
        return true;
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
            // Hand the up-next adapter back to the portrait panel's list with its scrollable header.
            mSheetList.setAdapter(null);
            UpNextRowAdapter adapter = mHost.upNextAdapter();
            if (adapter != null) adapter.setShowHeader(true);
            RecyclerView panelList = mHost.upNextList();
            if (panelList != null) panelList.setAdapter(adapter);
            mSheetShowsUpNext = false;
        } else {
            mSheetList.setAdapter(null);
        }
    }

    private void openActionsSheet() {
        List<Action> actions = new ArrayList<>();
        // Row #1: YouTube-style Video Quality picker (144p -> 4K + Auto).
        Action videoQuality = new Action(R.id.action_mobile_video_quality,
                mActivity.getString(R.string.mobile_player_quality_row, currentQualitySummary()));
        videoQuality.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_video_quality));
        actions.add(videoQuality);

        // The CC button is an on/off toggle once a track was chosen; its language picker is a long-press,
        // undiscoverable on a phone. This row (always present, independent of the "Setup player buttons"
        // list) opens the picker.
        Action subtitles = new Action(R.id.lb_control_closed_captioning, mActivity.getString(R.string.subtitle_category_title));
        subtitles.setIcon(mCc.getDrawable());
        actions.add(subtitles);
        // YouTube phone parity rows right at the top: Quick Speed, Loop, Chapters, Sleep Timer, Lock Screen.
        String speedLabel = formatSpeed(mHost.getSpeed());
        Action quickSpeed = new Action(R.id.action_mobile_quick_speed,
                mActivity.getString(R.string.mobile_player_speed_row, speedLabel));
        quickSpeed.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_quick_speed));
        actions.add(quickSpeed);

        boolean looping = PlayerData.instance(mActivity).getPlaybackMode() == PlayerConstants.PLAYBACK_MODE_ONE;
        Action quickLoop = new Action(R.id.action_mobile_quick_loop,
                mActivity.getString(looping ? R.string.mobile_player_loop_on : R.string.mobile_player_loop_off));
        quickLoop.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_quick_loop));
        actions.add(quickLoop);

        boolean autoSkipOn = isAutoSkipEnabledForCurrentVideo();
        Action autoSkip = new Action(R.id.action_mobile_auto_skip,
                mActivity.getString(autoSkipOn ? R.string.mobile_player_auto_skip_on : R.string.mobile_player_auto_skip_off));
        autoSkip.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_auto_skip));
        actions.add(autoSkip);

        List<Video> chapters = mHost.chapters();
        if (chapters != null && !chapters.isEmpty()) {
            Action chaptersRow = new Action(R.id.action_mobile_chapters,
                    mActivity.getString(R.string.mobile_player_chapters_row, chapters.size()));
            chaptersRow.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_chapters));
            actions.add(chaptersRow);
        }

        Action sleepTimer = new Action(R.id.action_mobile_sleep_timer,
                mActivity.getString(R.string.mobile_sleep_timer_row, SleepTimerController.statusLabel(mActivity)));
        sleepTimer.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_sleep_timer));
        actions.add(sleepTimer);

        Action lockScreen = new Action(R.id.action_mobile_lock_screen,
                mActivity.getString(R.string.mobile_screen_lock_row));
        lockScreen.setIcon(ContextCompat.getDrawable(mActivity, R.drawable.ic_player_lock));
        actions.add(lockScreen);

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

    private static final class VideoQualityAction extends Action {
        final FormatItem format;
        final String displayLabel;
        final boolean isAuto;

        VideoQualityAction(FormatItem format, String rowLabel, String displayLabel, boolean isAuto) {
            super(R.id.action_mobile_video_quality_item, rowLabel);
            this.format = format;
            this.displayLabel = displayLabel;
            this.isAuto = isAuto;
        }
    }

    private static final class ChapterAction extends Action {
        final long startTimeMs;

        ChapterAction(long startTimeMs, String rowLabel) {
            super(R.id.action_mobile_chapter_item, rowLabel);
            this.startTimeMs = startTimeMs;
        }
    }

    /** Short active quality label (e.g. "1080p60", "720p"). */
    String currentQualityShortLabel() {
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        FormatItem active = player != null && player.isEngineInitialized() ? player.getVideoFormat() : null;
        return VideoQualitySelector.shortLabel(active);
    }

    /** Compact label for the portrait Quality pill ("Auto · 720p" in adaptive mode, or "1080p60"). */
    String currentQualityBadgeLabel() {
        String activeLabel = currentQualityShortLabel();
        if (activeLabel == null) {
            return null;
        }
        return isVideoQualityAutoMode() ? ("Auto · " + activeLabel) : activeLabel;
    }

    private boolean isVideoQualityAutoMode() {
        PlayerData pd = PlayerData.instance(mActivity);
        FormatItem temp = pd.getTempVideoFormat();
        if (temp != null && VideoQualitySelector.isSafeToPersist(temp)) {
            return false;
        }
        FormatItem saved = pd.getFormat(FormatItem.TYPE_VIDEO);
        if (VideoQualitySelector.isVideoDisabledOrCorrupted(saved)) {
            return true;
        }
        return MobilePlayerStylePrefs.isAutoVideoQuality(mActivity);
    }

    private String currentQualitySummary() {
        String activeLabel = currentQualityShortLabel();
        if (isVideoQualityAutoMode()) {
            return activeLabel != null
                    ? mActivity.getString(R.string.mobile_player_quality_auto_active, activeLabel)
                    : mActivity.getString(R.string.mobile_player_quality_auto);
        }
        return activeLabel != null ? activeLabel : mActivity.getString(R.string.mobile_player_quality_auto);
    }

    /** Opens the clean phone-style Video Quality picker (Auto + 4K down to 144p + Advanced). */
    void openVideoQualitySheet() {
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        List<FormatItem> allFormats = player != null && player.isEngineInitialized() ? player.getVideoFormats() : null;
        FormatItem active = player != null && player.isEngineInitialized() ? player.getVideoFormat() : null;
        List<VideoQualitySelector.Choice> choices = VideoQualitySelector.buildChoices(allFormats, active);
        if (choices.isEmpty()) {
            Toast.makeText(mActivity, R.string.mobile_player_quality_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }
        boolean autoMode = isVideoQualityAutoMode();
        String activeShort = VideoQualitySelector.shortLabel(active);
        String autoText = activeShort != null
                ? mActivity.getString(R.string.mobile_player_quality_auto_active, activeShort)
                : mActivity.getString(R.string.mobile_player_quality_auto);

        List<Action> rows = new ArrayList<>();
        rows.add(new Action(R.id.action_mobile_back, mActivity.getString(R.string.mobile_player_back_to_settings)));
        rows.add(new VideoQualityAction(null,
                autoMode ? "✓  " + autoText : autoText,
                mActivity.getString(R.string.mobile_player_quality_auto),
                true));
        for (VideoQualitySelector.Choice c : choices) {
            boolean selected = !autoMode && VideoQualitySelector.matchesActive(c, active);
            rows.add(new VideoQualityAction(c.format, selected ? "✓  " + c.label : c.label, c.label, false));
        }
        if (allFormats != null && allFormats.size() > choices.size()) {
            rows.add(new Action(R.id.action_mobile_video_quality_all,
                    mActivity.getString(R.string.mobile_player_quality_advanced)));
        }
        mSheetTitle.setText(R.string.mobile_player_quality_title);
        mSheetList.setAdapter(new ActionAdapter(rows));
        showSheet(Math.min(rows.size() * dp(SHEET_ROW_HEIGHT_DP), maxSheetListHeight()));
    }

    private void openAllVideoFormatsSheet() {
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        List<FormatItem> allFormats = player != null && player.isEngineInitialized() ? player.getVideoFormats() : null;
        FormatItem active = player != null && player.isEngineInitialized() ? player.getVideoFormat() : null;
        String activeId = active != null ? active.getFormatId() : null;
        List<Action> rows = new ArrayList<>();
        rows.add(new Action(R.id.action_mobile_video_quality, "‹  " + mActivity.getString(R.string.mobile_player_quality_title)));
        if (allFormats != null) {
            for (FormatItem fmt : allFormats) {
                if (fmt == null || fmt.getFormatId() == null || fmt.getHeight() <= 0) {
                    continue;
                }
                String title = fmt.getTitle() != null && fmt.getTitle().length() > 0
                        ? fmt.getTitle().toString()
                        : (VideoQualitySelector.shortLabel(fmt) != null ? VideoQualitySelector.shortLabel(fmt) : fmt.getFormatId());
                boolean selected = activeId != null && activeId.equals(fmt.getFormatId());
                rows.add(new VideoQualityAction(fmt, selected ? "✓  " + title : title, title, false));
            }
        }
        mSheetTitle.setText(R.string.mobile_player_quality_advanced);
        mSheetList.setAdapter(new ActionAdapter(rows));
        showSheet(Math.min(rows.size() * dp(SHEET_ROW_HEIGHT_DP), maxSheetListHeight()));
    }

    private void applyVideoQuality(FormatItem format, String displayLabel, boolean isAuto) {
        PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
        if (player == null) {
            return;
        }
        PlayerData pd = PlayerData.instance(mActivity);
        FormatItem target;
        FormatItem applyTarget;
        if (isAuto) {
            // Never persist FormatItem.VIDEO_AUTO (empty id+codecs deserializes as NO_VIDEO
            // in ExoFormatItem.from(spec), turning all future videos pitch-black!).
            target = MobilePlayerStylePrefs.resolveSafeAutoVideoFormat(mActivity);
            MobilePlayerStylePrefs.setAutoVideoQuality(mActivity, true);
            pd.setTempVideoFormat(null);
            pd.setFormat(target);
            pd.persistNow();
            FormatItem fastAuto = mHost.resolveInitialAutoFormat();
            applyTarget = (fastAuto != null && VideoQualitySelector.isSafeToPersist(fastAuto))
                    ? fastAuto : target;
        } else {
            if (!VideoQualitySelector.isSafeToPersist(format)) {
                return;
            }
            target = format;
            applyTarget = format;
            MobilePlayerStylePrefs.setAutoVideoQuality(mActivity, false);
            FormatItem saved = pd.getFormat(FormatItem.TYPE_VIDEO);
            if (saved != null && saved.isPreset()) {
                pd.setTempVideoFormat(target);
            } else {
                pd.setFormat(target);
                pd.persistNow();
            }
        }
        player.setFormat(applyTarget);
        mHost.onQualityModeChanged(isAuto);
        if (!player.containsMedia()) {
            player.reloadPlayback();
        }
        mHost.refreshPortraitQualityBadge(isAuto ? currentQualityBadgeLabel() : displayLabel);
        mHandler.postDelayed(() -> mHost.refreshPortraitQualityBadge(currentQualityBadgeLabel()), 450);
        Toast.makeText(mActivity,
                mActivity.getString(R.string.mobile_player_quality_set, displayLabel),
                Toast.LENGTH_SHORT).show();
        mHost.hideControlsOverlay(false);
    }

    private void openChaptersSheet() {
        List<Video> chapters = mHost.chapters();
        if (chapters == null || chapters.isEmpty()) {
            return;
        }
        long posMs = mHost.getPositionMs();
        int activeIdx = 0;
        for (int i = 0; i < chapters.size(); i++) {
            if (chapters.get(i).startTimeMs <= posMs) {
                activeIdx = i;
            } else {
                break;
            }
        }
        List<Action> rows = new ArrayList<>();
        rows.add(new Action(R.id.action_mobile_back, mActivity.getString(R.string.mobile_player_back_to_settings)));
        for (int i = 0; i < chapters.size(); i++) {
            Video ch = chapters.get(i);
            String title = ch.getTitle() != null ? ch.getTitle() : "";
            String text = format(ch.startTimeMs) + "  ·  " + title;
            rows.add(new ChapterAction(ch.startTimeMs, i == activeIdx ? "✓  " + text : text));
        }
        mSheetTitle.setText(R.string.mobile_player_chapters_title);
        mSheetList.setAdapter(new ActionAdapter(rows));
        showSheet(Math.min(rows.size() * dp(SHEET_ROW_HEIGHT_DP), maxSheetListHeight()));
    }

    private static final class QuickSpeedAction extends Action {
        final float speed;

        QuickSpeedAction(float speed, String label) {
            super(R.id.action_mobile_quick_speed_item, label);
            this.speed = speed;
        }
    }

    private static final class SleepTimerAction extends Action {
        final int minutesOrMode;
        final String displayLabel;

        SleepTimerAction(int minutesOrMode, String label, String displayLabel) {
            super(R.id.action_mobile_sleep_timer_item, label);
            this.minutesOrMode = minutesOrMode;
            this.displayLabel = displayLabel;
        }
    }

    private void openQuickSpeedSheet() {
        float current = mHost.getSpeed();
        float[] speeds = {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f};
        List<Action> rows = new ArrayList<>();
        rows.add(new Action(R.id.action_mobile_back, mActivity.getString(R.string.mobile_player_back_to_settings)));
        for (float sp : speeds) {
            boolean selected = Math.abs(current - sp) < 0.03f;
            String base = sp == 1.0f ? mActivity.getString(R.string.mobile_player_speed_normal) : formatSpeed(sp);
            rows.add(new QuickSpeedAction(sp, selected ? "✓  " + base : base));
        }
        mSheetTitle.setText(R.string.mobile_player_speed_title);
        mSheetList.setAdapter(new ActionAdapter(rows));
        showSheet(Math.min(rows.size() * dp(SHEET_ROW_HEIGHT_DP), maxSheetListHeight()));
    }

    private void openSleepTimerSheet() {
        int[][] options = {
                {SleepTimerController.MODE_OFF, R.string.mobile_sleep_timer_off},
                {15, R.string.mobile_sleep_timer_15m},
                {30, R.string.mobile_sleep_timer_30m},
                {45, R.string.mobile_sleep_timer_45m},
                {60, R.string.mobile_sleep_timer_60m},
                {SleepTimerController.MODE_END_OF_VIDEO, R.string.mobile_sleep_timer_end_of_video}
        };
        List<Action> rows = new ArrayList<>();
        rows.add(new Action(R.id.action_mobile_back, mActivity.getString(R.string.mobile_player_back_to_settings)));
        for (int[] opt : options) {
            String raw = mActivity.getString(opt[1]);
            boolean selected = (opt[0] == SleepTimerController.MODE_OFF && !SleepTimerController.isActive())
                    || (opt[0] == SleepTimerController.MODE_END_OF_VIDEO && SleepTimerController.isEndOfVideo());
            rows.add(new SleepTimerAction(opt[0], selected ? "✓  " + raw : raw, raw));
        }
        mSheetTitle.setText(R.string.mobile_sleep_timer_title);
        mSheetList.setAdapter(new ActionAdapter(rows));
        showSheet(Math.min(rows.size() * dp(SHEET_ROW_HEIGHT_DP), maxSheetListHeight()));
    }

    private static String formatSpeed(float speed) {
        if (Math.abs(speed - Math.round(speed)) < 0.01f) {
            return Math.round(speed) + "x";
        }
        return String.format(java.util.Locale.US, "%.2fx", speed).replace("0x", "x");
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
        adapter.setShowHeader(false);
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
        mSheet.animate().cancel();
        mSheetCard.animate().cancel();
        mSheet.setVisibility(View.VISIBLE);
        mSheet.bringToFront();
        if (!alreadyOpen) {
            mSheet.setAlpha(0f);
            mSheet.animate().alpha(1f).setDuration(180).setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN).start();
            mSheetCard.post(() -> {
                if (mSheetClosing || mSheet.getVisibility() != View.VISIBLE || mActivity.isFinishing()) {
                    return;
                }
                int h = mSheetCard.getHeight() > 0 ? mSheetCard.getHeight() : dp(320);
                mSheetCard.setTranslationY(h);
                mSheetCard.animate()
                        .translationY(0f)
                        .setDuration(240)
                        .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                        .start();
            });
        } else {
            // Re-opening or switching sub-sheet mid-close: restore full visibility immediately.
            mSheet.setAlpha(1f);
            mSheetCard.setTranslationY(0f);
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
        // Handled directly by our phone-native Modern sheet rows above (avoid duplicate TV entries).
        if (id == R.id.lb_control_closed_captioning
                || id == R.id.lb_control_high_quality
                || id == R.id.action_video_speed
                || id == R.id.action_repeat
                || id == R.id.action_content_block) {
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

    private boolean isAutoSkipEnabledForCurrentVideo() {
        SponsorBlockData sb = SponsorBlockData.instance(mActivity);
        Video video = PlaybackPresenter.instance(mActivity).getVideo();
        String channelId = video != null ? video.channelId : null;
        return AutoSkipPolicy.isEffectivelyEnabled(
                sb.isSponsorBlockEnabled(),
                channelId != null && sb.isChannelExcluded(channelId),
                sb.isActionsEnabled());
    }

    private boolean toggleAutoSkipForCurrentVideo() {
        SponsorBlockData sb = SponsorBlockData.instance(mActivity);
        boolean next = AutoSkipPolicy.nextStateOnTap(isAutoSkipEnabledForCurrentVideo());
        sb.setSponsorBlockEnabled(next);
        if (next) {
            Video video = PlaybackPresenter.instance(mActivity).getVideo();
            if (video != null && video.channelId != null) {
                sb.stopExcludingChannel(video.channelId);
            }
            if (AutoSkipPolicy.shouldRestoreDefaultActions(true, sb.isActionsEnabled())) {
                for (String category : AutoSkipPolicy.CORE_SKIP_CATEGORIES) {
                    sb.setAction(category, SponsorBlockData.ACTION_SKIP_WITH_TOAST);
                }
            }
            if (AutoSkipPolicy.shouldRestoreDefaultColorMarkers(true, sb.isColorMarkersEnabled())) {
                for (String category : AutoSkipPolicy.CORE_SKIP_CATEGORIES) {
                    sb.enableColorMarker(category);
                }
            }
        }
        refreshSponsorBlockController();
        return next;
    }

    private void refreshSponsorBlockController() {
        SponsorBlockController controller =
                PlaybackPresenter.instance(mActivity).getController(SponsorBlockController.class);
        if (controller != null) {
            controller.refreshCurrentVideo();
        }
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
            boolean highlightToggle = (action.getId() == R.id.action_mobile_auto_skip && isAutoSkipEnabledForCurrentVideo())
                    || (action.getId() == R.id.action_mobile_quick_loop
                        && PlayerData.instance(mActivity).getPlaybackMode() == PlayerConstants.PLAYBACK_MODE_ONE);
            tint(holder.icon, highlightToggle);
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
                if (action.getId() == R.id.action_mobile_video_quality) {
                    openVideoQualitySheet();
                    return;
                }
                if (action.getId() == R.id.action_mobile_video_quality_all) {
                    openAllVideoFormatsSheet();
                    return;
                }
                if (action instanceof VideoQualityAction) {
                    VideoQualityAction qa = (VideoQualityAction) action;
                    closeSheet();
                    applyVideoQuality(qa.format, qa.displayLabel, qa.isAuto);
                    return;
                }
                if (action.getId() == R.id.action_mobile_chapters) {
                    openChaptersSheet();
                    return;
                }
                if (action instanceof ChapterAction) {
                    closeSheet();
                    mHost.setPositionMs(((ChapterAction) action).startTimeMs);
                    mHost.setPlayWhenReady(true);
                    mHost.tickle();
                    return;
                }
                if (action.getId() == R.id.action_mobile_audio_track) {
                    openAudioTrackSheet();
                    return;
                }
                if (action.getId() == R.id.action_mobile_quick_speed) {
                    openQuickSpeedSheet();
                    return;
                }
                if (action instanceof QuickSpeedAction) {
                    closeSheet();
                    mHost.setSpeed(((QuickSpeedAction) action).speed);
                    mHost.tickle();
                    return;
                }
                if (action.getId() == R.id.action_mobile_quick_loop) {
                    PlayerData pd = PlayerData.instance(mActivity);
                    boolean nextLoop = pd.getPlaybackMode() != PlayerConstants.PLAYBACK_MODE_ONE;
                    pd.setPlaybackMode(nextLoop ? PlayerConstants.PLAYBACK_MODE_ONE : PlayerConstants.PLAYBACK_MODE_ALL);
                    closeSheet();
                    Toast.makeText(mActivity,
                            nextLoop ? R.string.mobile_player_loop_on : R.string.mobile_player_loop_off,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (action.getId() == R.id.action_mobile_auto_skip) {
                    boolean nextAutoSkip = toggleAutoSkipForCurrentVideo();
                    closeSheet();
                    Toast.makeText(mActivity,
                            nextAutoSkip ? R.string.mobile_player_auto_skip_toast_on
                                    : R.string.mobile_player_auto_skip_toast_off,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (action.getId() == R.id.action_mobile_sleep_timer) {
                    openSleepTimerSheet();
                    return;
                }
                if (action instanceof SleepTimerAction) {
                    SleepTimerAction st = (SleepTimerAction) action;
                    PlaybackView player = PlaybackPresenter.instance(mActivity).getPlayer();
                    Video video = player != null ? player.getVideo() : null;
                    SleepTimerController.setTimer(mActivity, st.minutesOrMode, video != null ? video.videoId : null);
                    closeSheet();
                    Toast.makeText(mActivity,
                            mActivity.getString(R.string.mobile_sleep_timer_set, st.displayLabel),
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (action.getId() == R.id.action_mobile_lock_screen) {
                    setScreenLocked(true);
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
                if (action.getId() == R.id.action_mobile_auto_skip) {
                    SponsorBlockSettingsPresenter.instance(mActivity)
                            .show(ModernPlayerChrome.this::refreshSponsorBlockController);
                    return true;
                }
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
