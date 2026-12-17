package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Build.VERSION;
import android.os.Build.VERSION_CODES;
import android.os.Handler;
import android.support.v4.media.session.MediaSessionCompat;
import android.text.TextUtils;
import android.text.style.ClickableSpan;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.constraintlayout.widget.ConstraintSet;
import androidx.core.graphics.Insets;
import androidx.core.view.DisplayCutoutCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.liskovsoft.mediaserviceinterfaces.MediaItemService;
import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemMetadata;
import com.liskovsoft.mediaserviceinterfaces.data.NotificationState;
import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers.ErrorFixerController;
import com.liskovsoft.mediaserviceinterfaces.data.PlaylistInfo;
import com.liskovsoft.mediaserviceinterfaces.oauth.Account;
import com.liskovsoft.sharedutils.helpers.Helpers;
import com.liskovsoft.sharedutils.rx.RxHelper;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.ChatReceiver;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.SeekBarSegment;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers.SuggestionsController;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.manager.PlayerUI;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.BrowsePresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.ChannelPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.misc.MediaServiceManager;
import com.liskovsoft.smartyoutubetv2.mobile.cast.CastPicker;
import com.liskovsoft.smartyoutubetv2.mobile.notifications.MediaNotificationService;
import com.liskovsoft.smartyoutubetv2.mobile.offline.OfflineDownloads;
import com.liskovsoft.smartyoutubetv2.mobile.offline.OfflineSupport;
import com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer.MiniPlayerState;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;
import com.liskovsoft.smartyoutubetv2.common.utils.AppDialogUtil;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.CutoutGuard;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.KakashiMotion;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.SheetDragDismissHelper;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.SwipePhysicsPolicy;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.TextLinks;
import com.liskovsoft.smartyoutubetv2.mobile.ui.browse.MobileSettingsActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.main.MobileApplication;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobilePlayerStylePrefs;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileShortsPrefs;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.liskovsoft.smartyoutubetv2.tv.ui.playback.PlaybackFragment;
import com.liskovsoft.smartyoutubetv2.tv.ui.playback.other.VideoPlayerGlue;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

import java.util.ArrayList;
import java.util.List;

import io.reactivex.disposables.Disposable;

/**
 * Phone player fragment: adds the upright/portrait layout on top of the shared
 * {@link PlaybackFragment}. Swapped in via the stmobile override of {@code fragment_playback.xml}
 * (the activity looks the fragment up by tag and only checks {@code instanceof PlaybackFragment},
 * so the TV code is untouched).
 *
 * In portrait with a regular (non-Shorts) video the player is constrained to a 16:9 strip at the
 * top and a below-video panel (title + description + channel/stats + up-next) fills the rest; in
 * landscape, for Shorts, and in PiP the player stays full-screen exactly like the TV build. While
 * in the strip the control rows are trimmed to the core actions ({@link
 * VideoPlayerGlue#setCompactControls}) — the full set returns in landscape. The up-next list
 * mirrors the same {@link VideoGroup}s the Leanback suggestions rows receive, and a row tap goes
 * through the standard {@link PlaybackPresenter#onSuggestionItemClicked(Video)} path.
 */
public class MobilePlaybackFragment extends PlaybackFragment {
    private ConstraintLayout mRoot;
    private LinearLayout mPanel;
    private TextView mTitleView;
    private TextView mExpandView;
    private TextView mDescriptionView;
    private TextView mInfoView;
    private ImageView mBellBtn;
    private LinearLayout mLinkCards;
    private String mLinkCardsKey;
    private final List<Disposable> mLinkCardsActions = new ArrayList<>();
    /** Exact view count + absolute upload date, fetched with the avatar metadata (expanded view). */
    private String mExactViews;
    private String mUploadDate;
    private TextView mChannelView;
    private TextView mSubsView;
    private TextView mViewsView;
    private RecyclerView mUpNextList;
    private UpNextRowAdapter mUpNextAdapter;
    private boolean mStripMode;
    // Vertical-video upright full-screen (VerticalFullscreenPolicy): portrait without the strip.
    private boolean mUprightFullscreen;
    private int mVideoWidth;
    private int mVideoHeight;
    private int mLastFormatW;
    private int mLastFormatH;
    /** Applied layout: 0 = full-screen, 1 = regular 16:9 strip, 2 = Shorts 9:16 strip. */
    private int mLayoutState;
    /** Shorts strip sized from the available height and centred (wide portrait screens, #30). */
    private boolean mShortsFit;
    private String mLastVideoId;
    private VideoPlayerGlue mLastGlue;
    private boolean mLastCompact;

    // Shorts-specific chrome (action rail + back button + info bar below video).
    private View mShortsActionRail;
    private ImageButton mShortsBackBtn;
    private LinearLayout mShortsInfoBar;
    private TextView mShortsTitleView;
    private TextView mShortsChannelView;
    // Portrait meta-block like/dislike buttons (TextViews showing thumb + count) and channel avatar.
    private TextView mPortraitLikeBtn;
    private TextView mPortraitDislikeBtn;
    private TextView mPortraitSubscribeBtn;
    private TextView mPortraitDownloadBtn;
    private TextView mPortraitQualityBtn;
    private View mPortraitHeaderBlock;
    private ImageView mPortraitAvatarView;
    private String mRawLikeCount;
    private String mRawDislikeCount;
    private boolean mUserTouchedLike;
    private boolean mServerInitialLiked;
    private boolean mServerInitialDisliked;
    // Independent metadata fetch for the avatar — must NOT use the shared
    // MediaServiceManager singleton, whose single disposable is constantly disposed by the
    // player's own metadata loads (which would cancel our avatar request before it resolves).
    private Disposable mAvatarAction;
    private String mAvatarVideoId;

    // Action rail buttons — resolved lazily from within the included layout.
    private ImageView mShortsLikeBtn;
    private TextView mShortsLikeCount;
    private ImageView mShortsDislikeBtn;
    private ImageView mShortsCommentsBtn;
    private TextView mShortsCommentsCount;
    private ImageView mShortsChannelBtn;

    // Centred play/pause indicator (Shorts only — visual only, not a button).
    private ImageView mShortsPlayPauseBtn;

    // Bottom navigation bar and "You" profile sheet (Shorts only).
    private View mShortsNavBar;
    private View mShortsProfileScrim;
    private LinearLayout mShortsProfileSheet;

    // "Save to playlist" panel (Shorts only).
    private View mShortsPlaylistScrim;
    private LinearLayout mShortsPlaylistSheet;
    private ScrollView mShortsPlaylistScroll;
    private LinearLayout mShortsPlaylistList;
    private TextView mShortsPlaylistEmpty;
    private Disposable mPlaylistsAction;
    private String mPlaylistsVideoId;

    // Full-page swipe pager: all views that translate together as one Shorts page.
    // Nav bar is intentionally excluded — it stays fixed at the bottom like YT Shorts.
    private View[] mVideoPageViews;
    // Filmstrip posters: full-screen thumbnails of the prev/next Short, parked one screen above
    // / below and slid in with the drag so the adjacent video is visible while scrolling.
    private ImageView mShortsNextPoster;
    private ImageView mShortsPrevPoster;
    // +1 = swipe-up / next, -1 = swipe-down / prev, 0 = no pending animation.
    private int mLastSwipeDirection;

    // Raw touch drag tracking for the Shorts pager (ACTION_DOWN/MOVE/UP in interceptPlayerTouch).
    private float   mSwipeRawStartY;
    private float   mSwipeRawStartX;
    private long    mTouchDownTime;
    // Double-tap to like: a single tap waits one double-tap window for a second tap before it
    // toggles pause. mLastShortsTapTime also chains further quick taps into more hearts.
    private long    mLastShortsTapTime;
    private final Runnable mPendingShortsTap = () -> {
        onShortsTap();
        revealShortsChrome();
    };
    private boolean mShortsSwipeDragging;
    private float   mShortsDragOriginY;
    private boolean mShortsHasNext = true;
    private boolean mShortsHasPrev = true;
    private VelocityTracker mShortsVelocity;
    private int     mDragThresholdPx; // initialised to scaled touchSlop in initShortsViews
    private SheetDragDismissHelper mProfileSheetDrag;
    private SheetDragDismissHelper mPlaylistSheetDrag;
    // Non-Shorts: the current gesture started on empty video while the controls were showing.
    private boolean mOverlayTapCandidate;

    // While committing a swipe, the incoming poster stays on screen covering the (loading) surface
    // until the new video is actually rendering — eliminates the black flash. A timeout is the
    // safety net in case the play signal never arrives (e.g. unplayable video).
    private boolean mAwaitingShortsFrame;
    private boolean mAwaitingShortsLoop;  // true while covering a PLAYBACK_MODE_ONE loop-restart
    private String  mSwipeFromVideoId;
    private static final int SHORTS_FRAME_POLL_MS = 50;
    private static final int SHORTS_FRAME_TIMEOUT_MS = 2500;
    // Tint applied to active like/dislike buttons (Kakashi Chidori cyan).
    /** Room kept above the nav bar for the Shorts seek bar (and its thumb). */
    private static final int SHORTS_SEEK_BAR_CLEARANCE_DP = 14;
    private static final int SHORTS_ACTIVE_TINT = 0xFF38BDF8;
    // Height kept below a fitted Shorts strip for the info bar (padding + 2-line title + channel).
    private static final int SHORTS_INFO_BAR_RESERVE_DP = 112;

    // Held so we can re-send the lockscreen notification when the video changes.
    private MediaSessionCompat.Token mSessionToken;

    // Auto-hide for the Shorts overlay chrome (rail + back button).
    private final Handler mChromeHandler = new Handler();

    // Player style (#46): Classic / Modern / Tap to pause, re-read on every resume.
    private MobilePlayerStylePrefs.Style mStyle = MobilePlayerStylePrefs.Style.CLASSIC;
    private MobilePlayerStylePrefs.Style mLastStyle;
    // Phone-style controls for the Modern and Tap to pause styles.
    private ModernPlayerChrome mModernChrome;
    private View mSettingsBtn;
    private View mFullscreenBtn;
    private boolean mResumeAfterSettings;
    // Tap to pause: our own tap detector while the controls are hidden (single tap = play/pause,
    // double tap = seek), replacing upstream's tickle-on-touch-down there.
    private GestureDetector mTapDetector;
    // Lets our own "resume → hide the controls" through the paused-controls hold in hideControlsOverlay.
    private boolean mForceHideControls;
    // Swipe gestures in the landscape player (#48): volume right, brightness left.
    private SwipeGestures mSwipe;
    private boolean mSwipeEnabled;
    private boolean mHoldSpeedEnabled = true;
    private HoldSpeed mHoldSpeed;
    // Pinch / Fill to zoom in the fullscreen player (#85): fit <-> zoom fill / free pinch.
    private PinchZoom mPinch;
    private boolean mFillScreen;
    /** Tracks the last videoId whose display scale/zoom was reset so new videos always start Fit. */
    private String mScaleResetVideoId;
    // Set once a pinch changed the resize mode, so leaving the landscape player puts the saved one back.
    // Set while SwipeGestures replays a held touch through the normal path, so it isn't re-captured.
    private boolean mReplayingTouch;
    // Display-cutout bands that cover the ends of an edge (#47, see CutoutGuard).
    private Insets mCutoutBands = Insets.NONE;
    // Explicit orientation synced from onConfigurationChanged/Activity so rotation never lags.
    private int mOrientation = Configuration.ORIENTATION_UNDEFINED;
    private boolean mSurfaceSyncAttached;
    private View mSurfaceRootView;
    private View.OnLayoutChangeListener mRootLayoutChangeListener;
    private View.OnLayoutChangeListener mSurfaceLayoutChangeListener;
    private android.view.ViewTreeObserver.OnGlobalLayoutListener mGlobalLayoutListener;
    // Hides the Shorts chrome (action rail + back button + seek bar). Only ever scheduled when
    // the auto-hide setting is on, so firing always means "hide now".
    private final Runnable mHideShortsChr = () -> setShortsChrome(false);

    /**
     * Suggestion groups in arrival order. In strip mode the Leanback suggestion rows are kept out
     * of the rows adapter entirely (they render inside the 16:9 strip and their cards remain
     * hit-testable under the video), so this cache replays them into the rows when the player
     * returns to full-screen.
     */
    private final List<VideoGroup> mSuggestionGroups = new ArrayList<>();

    /** Resumes from the same position when the network returns after a drop. See NetworkResumeHelper. */
    private final NetworkResumeHelper mNetworkResume = new NetworkResumeHelper(new NetworkResumeHelper.Host() {
        @Override public Context getContext() { return MobilePlaybackFragment.this.getContext(); }
        @Override public boolean isEngineActive() { return isEngineInitialized(); }
        @Override public boolean getPlayWhenReady() { return isEngineInitialized() && MobilePlaybackFragment.this.getPlayWhenReady(); }
        @Override public boolean isPlaying() { return isEngineInitialized() && MobilePlaybackFragment.this.isPlaying(); }
        @Override public boolean isErrorSkipped() { return ErrorFixerController.isErrorSkippedOffline(); }
        @Override public void pause() { MobilePlaybackFragment.this.setPlayWhenReady(false); }
        @Override public void restartEngine() { MobilePlaybackFragment.this.restartEngine(); }
        @Override public void showHint(int stringResId) {
            Context ctx = MobilePlaybackFragment.this.getContext();
            if (ctx != null) MessageHelpers.showMessage(ctx, ctx.getString(stringResId));
        }
    });

    /** In-memory audio-only ("MP3") state while player UI is hidden (background / screen off / Mini-Player). */
    private boolean mBackgroundAudioOnly;
    private boolean mExitedBgAudioSincePause;
    private FormatItem mDeferredVideoFormat;
    private FormatItem mPendingVideoRestoreFormat;
    private long mLastRestoreRetryMs;
    private final Runnable mRetryVideoRestore = this::retryPendingVideoRestore;

    /** Real-time network-adaptive video quality controller (Auto mode). */
    private final AdaptiveQualityController mAdaptiveQuality = new AdaptiveQualityController(new AdaptiveQualityController.Host() {
        @Override public Context getContext() { return MobilePlaybackFragment.this.getContext(); }
        @Override public boolean isEngineInitialized() { return MobilePlaybackFragment.this.isEngineInitialized(); }
        @Override public boolean containsMedia() { return MobilePlaybackFragment.this.containsMedia(); }
        @Override public boolean isBackgroundAudioOnly() { return mBackgroundAudioOnly; }
        @Override public boolean getPlayWhenReady() { return MobilePlaybackFragment.this.getPlayWhenReady(); }
        @Override public boolean isPlaying() { return MobilePlaybackFragment.this.isPlaying(); }
        @Override public boolean isLoading() { return MobilePlaybackFragment.this.isLoading(); }
        @Override public long getPositionMs() { return MobilePlaybackFragment.this.getPositionMs(); }
        @Override public long getDurationMs() { return MobilePlaybackFragment.this.getDurationMs(); }
        @Override public long getBufferedPositionMs() { return MobilePlaybackFragment.this.getBufferedPositionMs(); }
        @Override public long getRamBufferedPositionMs() { return MobilePlaybackFragment.this.getRamBufferedPositionMs(); }
        @Override public float getSpeed() { return MobilePlaybackFragment.this.getSpeed(); }
        @Override public Video getVideo() { return MobilePlaybackFragment.this.getVideo(); }
        @Override public List<FormatItem> getVideoFormats() { return MobilePlaybackFragment.this.getVideoFormats(); }
        @Override public FormatItem getVideoFormat() { return MobilePlaybackFragment.this.getVideoFormat(); }
        @Override public void applyAdaptiveVideoFormat(FormatItem target) {
            if (!mBackgroundAudioOnly && VideoQualitySelector.isSafeToPersist(target)) {
                MobilePlaybackFragment.super.setFormat(target);
            }
        }
        @Override public void onAdaptiveQualityChanged(String tierLabel) {
            if (mModernChrome != null) {
                refreshPortraitQualityBadge(mModernChrome.currentQualityBadgeLabel());
            } else {
                refreshPortraitQualityBadge(tierLabel);
            }
        }
    });

    private final Runnable mAppBackgroundCallback = this::onAppEnteredBackground;

    @Override
    public void onCreate(android.os.Bundle savedInstanceState) {
        healDisabledVideoFormatPref();
        resetPersistedVideoScaleForFreshSession();
        super.onCreate(savedInstanceState);
    }

    @Override
    public void onStart() {
        healDisabledVideoFormatPref();
        super.onStart();
        MobileApplication.setAppBackgroundListener(mAppBackgroundCallback);
        mNetworkResume.start();
        exitBackgroundAudioOnlyIfVisible("onStart");
        if (mSessionToken != null && isEngineInitialized() && getContext() != null) {
            // Keep the mediaPlayback foreground service healthy while in foreground so leaving the
            // app later (even after dismissing an earlier notification) always preserves audio.
            MediaNotificationService.start(getContext(), mSessionToken);
        }
        SingleVideoDiskCache.onPlayerForegroundChanged(!mBackgroundAudioOnly && !MiniPlayerState.isMinimised(), "onStart");
    }

    /**
     * Invoked by {@link MobileApplication} the instant ALL TubeTube activities stop (user pressed
     * Home, switched apps, or locked the screen). Never fires during in-app Mini-Player browsing
     * or Description/Comments/Channel/Settings screens, keeping return playback 0ms instant!
     */
    private void onAppEnteredBackground() {
        Activity act = getActivity();
        Context ctx = getContext();
        boolean inPip = isInPIPMode();
        boolean finishing = act == null || act.isFinishing();
        boolean changingConfig = act != null && act.isChangingConfigurations();
        boolean screenOff = act != null && Utils.isHardScreenOff(act);
        boolean engineInit = isEngineInitialized();
        boolean playWhenReady = engineInit && getPlayWhenReady();
        boolean bgSound = ctx != null
                && PlayerData.instance(ctx).getBackgroundMode() == PlayerData.BACKGROUND_MODE_SOUND;
        if (BackgroundAudioPolicy.shouldBlockEngineOnStop(
                bgSound, engineInit, playWhenReady, inPip, finishing, changingConfig)) {
            blockEngine(true);
        }
        if (BackgroundAudioPolicy.shouldEnterAudioOnlyOnAppBackground(
                bgSound, engineInit, playWhenReady, inPip, finishing, changingConfig,
                MiniPlayerState.isMinimised(), screenOff)) {
            if (MiniPlayerState.isMinimised() && !bgSound && playWhenReady) {
                // User explicitly disabled Background Playback: pause Mini-Player audio on leaving the app.
                setPlayWhenReady(false);
            }
            enterBackgroundAudioOnly(MiniPlayerState.isMinimised()
                    ? "mini_player_bg" : (screenOff ? "screen_off" : "background_home"));
        } else if (!inPip && !MiniPlayerState.isMinimised() && !isEngineBlocked() && engineInit) {
            // App left foreground with background audio disabled or video paused: release idle engine cleanly.
            super.maybeReleasePlayer();
        }
    }

    /**
     * Ensures stale resize/zoom/aspect choices from a previous video session never bleed into
     * PlayerUIController.onInit() when a new video starts.
     */
    private void resetPersistedVideoScaleForFreshSession() {
        Context ctx = getContext();
        if (ctx == null) {
            return;
        }
        Video current = PlaybackPresenter.instance(ctx).getVideo();
        String currentId = current != null ? current.videoId : null;
        if (mScaleResetVideoId == null || VideoScaleResetPolicy.shouldResetScaleForVideo(mScaleResetVideoId, currentId)) {
            resetPersistedVideoScalePrefs(ctx);
        }
    }

    private void resetPersistedVideoScalePrefs(Context ctx) {
        if (ctx == null) {
            return;
        }
        PlayerData pd = PlayerData.instance(ctx);
        if (VideoScaleResetPolicy.hasNonDefaultPersistedScale(
                pd.getResizeMode(), pd.getZoomPercents(), pd.getAspectRatio(),
                PlayerData.RESIZE_MODE_DEFAULT, PlayerData.ASPECT_RATIO_DEFAULT)) {
            pd.setResizeMode(PlayerData.RESIZE_MODE_DEFAULT);
            pd.setZoomPercents(-1);
            pd.setAspectRatio(PlayerData.ASPECT_RATIO_DEFAULT);
            pd.persistNow();
        }
    }

    /**
     * Resets all video sizing overrides (Fill screen, Pinch zoom, custom resize/zoom/aspect) back
     * to crisp default Original/Fit so every newly opened video displays undistorted and centered.
     */
    private void resetVideoScaleToDefault(boolean resetPersistedPrefs) {
        mFillScreen = false;
        if (mPinch != null) {
            mPinch.reset(false);
        }
        View root = getView();
        View surfaceRoot = root != null ? root.findViewById(R.id.surface_root) : null;
        if (surfaceRoot != null) {
            if (surfaceRoot.getScaleX() >= 0f) {
                surfaceRoot.setScaleX(1f);
            }
            surfaceRoot.setScaleY(1f);
            surfaceRoot.setTranslationX(0f);
            surfaceRoot.setTranslationY(0f);
            if (VERSION.SDK_INT >= 28) {
                surfaceRoot.resetPivot();
            }
        }
        if (resetPersistedPrefs) {
            resetPersistedVideoScalePrefs(getContext());
        }
        if (root != null) {
            super.setResizeMode(com.google.android.exoplayer2.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT);
            super.setZoomPercents(-1);
            super.setAspectRatio(PlayerData.ASPECT_RATIO_DEFAULT);
            syncSurfaceLayout();
            root.post(this::syncSurfaceLayout);
        }
        if (mModernChrome != null) {
            mModernChrome.update();
        }
    }

    @Override
    public void setFormat(FormatItem formatItem) {
        if (formatItem != null && formatItem.getType() == FormatItem.TYPE_VIDEO) {
            if (mBackgroundAudioOnly) {
                // Background audio-only: stash the intended video format for foreground restore
                // and keep ExoPlayer audio-only so autoplayed tracks skip video chunks completely.
                if (VideoQualitySelector.isSafeToPersist(formatItem)) {
                    mDeferredVideoFormat = formatItem;
                }
                super.setFormat(FormatItem.NO_VIDEO);
                return;
            }
            Context ctx = getContext();
            if (ctx != null && !containsMedia() && AdaptiveQualityController.isAutoModeActive(ctx)) {
                FormatItem fastStart = mAdaptiveQuality.resolveInitialAutoPreset(ctx);
                if (fastStart != null && VideoQualitySelector.isSafeToPersist(fastStart)) {
                    super.setFormat(fastStart);
                    return;
                }
            }
        }
        super.setFormat(formatItem);
    }

    boolean isBackgroundAudioOnly() {
        return mBackgroundAudioOnly;
    }

    boolean hasPendingVideoRestore() {
        return mPendingVideoRestoreFormat != null;
    }

    void onQualityModeChanged(boolean autoMode) {
        mAdaptiveQuality.onQualityModeChanged(autoMode);
    }

    FormatItem resolveInitialAutoFormat() {
        Context ctx = getContext();
        return ctx != null ? mAdaptiveQuality.resolveInitialAutoPreset(ctx) : null;
    }

    // Cached single-pass Rust NEON description scan result to avoid scanning 3x per metadata load.
    private String mLastDescKey;
    private String mLastDescHashtagsAll;
    private java.util.List<String[]> mLastDescYtLinks = java.util.Collections.emptyList();
    // Detached TextureView held while in background audio-only mode to free 3x1080p GPU GraphicBuffers (~16-24 MB).
    private View mDetachedTextureView;

    private void enterBackgroundAudioOnly(String reason) {
        if (mBackgroundAudioOnly || !isEngineInitialized()) {
            return;
        }
        FormatItem active = getVideoFormat();
        if (VideoQualitySelector.isSafeToPersist(active)) {
            mDeferredVideoFormat = active;
        } else if (!VideoQualitySelector.isSafeToPersist(mDeferredVideoFormat)) {
            Context ctx = getContext();
            if (ctx != null) {
                PlayerData pd = PlayerData.instance(ctx);
                FormatItem candidate = pd.getTempVideoFormat();
                if (!VideoQualitySelector.isSafeToPersist(candidate)) {
                    candidate = pd.getFormat(FormatItem.TYPE_VIDEO);
                }
                if (VideoQualitySelector.isSafeToPersist(candidate)) {
                    mDeferredVideoFormat = candidate;
                }
            }
        }
        mAdaptiveQuality.stop();
        mPendingVideoRestoreFormat = null;
        mChromeHandler.removeCallbacks(mRetryVideoRestore);
        mBackgroundAudioOnly = true;
        SingleVideoDiskCache.onBackgroundAudioOnlyChanged(true, reason);
        // Strictly in-memory: never writes NO_VIDEO to PlayerData.
        super.setFormat(FormatItem.NO_VIDEO);
        detachTextureViewForBackground();
        trimBackgroundPlaybackViews();
        android.util.Log.i("TubeTubeBgAudio", "ENTER audio-only (" + reason + ") saved="
                + VideoQualitySelector.shortLabel(mDeferredVideoFormat));
    }

    /** Detaches TextureView on background MP3 so Android destroys its SurfaceTexture & GPU buffers. */
    private void detachTextureViewForBackground() {
        if (isInPIPMode() || mDetachedTextureView != null) {
            return;
        }
        View sv = getSurfaceView();
        if (sv instanceof android.view.TextureView && sv.getParent() instanceof ViewGroup) {
            ((ViewGroup) sv.getParent()).removeView(sv);
            mDetachedTextureView = sv;
        }
    }

    /** Re-attaches detached TextureView at index 0 so TextureViewWrapper auto-recreates its Surface. */
    private void reattachTextureViewIfNeeded() {
        View sv = mDetachedTextureView;
        if (sv == null) {
            return;
        }
        mDetachedTextureView = null;
        View root = getView();
        if (root != null && sv.getParent() == null) {
            View surfaceRoot = root.findViewById(R.id.surface_root);
            if (surfaceRoot instanceof ViewGroup) {
                ((ViewGroup) surfaceRoot).addView(sv, 0);
            }
        }
    }

    /** Releases offscreen RecyclerView caches & full-screen posters while hidden in background MP3. */
    private void trimBackgroundPlaybackViews() {
        hideShortsPosters();
        if (mUpNextList != null) {
            mUpNextList.setItemViewCacheSize(0);
            mUpNextList.getRecycledViewPool().clear();
        }
    }

    void exitBackgroundAudioOnlyIfVisible(String reason) {
        Activity act = getActivity();
        boolean screenOff = act != null && Utils.isHardScreenOff(act);
        boolean finishing = act != null && act.isFinishing();
        if (BackgroundAudioPolicy.shouldRestoreVideo(
                mBackgroundAudioOnly, isEngineInitialized(), isInPIPMode(),
                finishing, MiniPlayerState.isMinimised(), screenOff)) {
            exitBackgroundAudioOnly(reason);
        }
    }

    private void exitBackgroundAudioOnly(String reason) {
        if (!mBackgroundAudioOnly) {
            return;
        }
        mBackgroundAudioOnly = false;
        mExitedBgAudioSincePause = true;
        SingleVideoDiskCache.onBackgroundAudioOnlyChanged(false, reason);
        SingleVideoDiskCache.onPlayerForegroundChanged(true, "exit_bg_audio:" + reason);
        reattachTextureViewIfNeeded();
        if (mUpNextList != null) {
            mUpNextList.setItemViewCacheSize(2);
        }
        if (!isEngineInitialized()) {
            mPendingVideoRestoreFormat = null;
            return;
        }
        FormatItem restore = resolveRestoreVideoFormat();
        mPendingVideoRestoreFormat = restore;
        mLastRestoreRetryMs = android.os.SystemClock.elapsedRealtime();
        super.setFormat(restore);
        ensureVideoSurfaceVisible();
        syncSurfaceLayout();
        mChromeHandler.removeCallbacks(mRetryVideoRestore);
        mChromeHandler.postDelayed(mRetryVideoRestore, 650L);
        mChromeHandler.postDelayed(mRetryVideoRestore, 1600L);
        mChromeHandler.postDelayed(mRetryVideoRestore, 3200L);
        mAdaptiveQuality.start();
        android.util.Log.i("TubeTubeBgAudio", "EXIT audio-only (" + reason + ") -> restore="
                + VideoQualitySelector.shortLabel(restore));
    }

    void retryPendingVideoRestore() {
        if (mBackgroundAudioOnly || mPendingVideoRestoreFormat == null
                || !isEngineInitialized() || !containsMedia()) {
            return;
        }
        FormatItem active = getVideoFormat();
        if (active != null && !active.isDefault() && active.getHeight() > 0) {
            mPendingVideoRestoreFormat = null;
            return;
        }
        List<FormatItem> available = getVideoFormats();
        if (available != null && available.size() > 1) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - mLastRestoreRetryMs < 600L) {
                return;
            }
            mLastRestoreRetryMs = now;
            FormatItem restore = mPendingVideoRestoreFormat;
            super.setFormat(restore);
            ensureVideoSurfaceVisible();
            syncSurfaceLayout();
            android.util.Log.i("TubeTubeBgAudio", "Retried foreground video restore -> "
                    + VideoQualitySelector.shortLabel(restore));
        }
    }

    private FormatItem resolveRestoreVideoFormat() {
        Context ctx = getContext();
        if (ctx != null) {
            PlayerData pd = PlayerData.instance(ctx);
            if (!AdaptiveQualityController.isAutoModeActive(ctx)) {
                FormatItem temp = pd.getTempVideoFormat();
                if (VideoQualitySelector.isSafeToPersist(temp)) {
                    return temp;
                }
                if (VideoQualitySelector.isSafeToPersist(mDeferredVideoFormat)) {
                    return mDeferredVideoFormat;
                }
                FormatItem saved = pd.getFormat(FormatItem.TYPE_VIDEO);
                if (VideoQualitySelector.isSafeToPersist(saved)) {
                    return saved;
                }
            } else if (VideoQualitySelector.isSafeToPersist(mDeferredVideoFormat)) {
                return mDeferredVideoFormat;
            }
            return MobilePlayerStylePrefs.resolveSafeAutoVideoFormat(ctx);
        }
        return VideoQualitySelector.isSafeToPersist(mDeferredVideoFormat)
                ? mDeferredVideoFormat : FormatItem.VIDEO_FHD_AVC_60;
    }

    /** Ensures PlayerData never feeds NO_VIDEO / VIDEO_AUTO into ExoPlayer on start or resume. */
    private void healDisabledVideoFormatPref() {
        Context ctx = getContext();
        if (ctx == null) {
            return;
        }
        PlayerData pd = PlayerData.instance(ctx);
        FormatItem saved = pd.getFormat(FormatItem.TYPE_VIDEO);
        FormatItem temp = pd.getTempVideoFormat();
        boolean healed = false;
        FormatItem safeAuto = null;
        if (VideoQualitySelector.isVideoDisabledOrCorrupted(saved)) {
            safeAuto = MobilePlayerStylePrefs.resolveSafeAutoVideoFormat(ctx);
            pd.setFormat(safeAuto);
            MobilePlayerStylePrefs.setAutoVideoQuality(ctx, true);
            healed = true;
        }
        if (temp != null && VideoQualitySelector.isVideoDisabledOrCorrupted(temp)) {
            pd.setTempVideoFormat(null);
            healed = true;
        }
        if (healed) {
            pd.persistNow();
            if (safeAuto != null && isEngineInitialized()) {
                setFormat(safeAuto);
            }
        }
    }

    @Override
    public void setPlayWhenReady(boolean play) {
        if (play) {
            mNetworkResume.onPlayRequested(); // offline hint / revive a player that died offline
        }
        super.setPlayWhenReady(play);
    }

    @Override
    public void onDestroy() {
        // Not onStop: background audio / mini-player must keep recovering while stopped.
        MobileApplication.clearAppBackgroundListener(mAppBackgroundCallback);
        mAdaptiveQuality.stop();
        Activity act = getActivity();
        Context ctx = getContext();
        boolean isActiveView = ctx == null || PlaybackPresenter.instance(ctx).getView() == this;
        if ((act == null || !act.isChangingConfigurations()) && isActiveView) {
            SingleVideoDiskCache.onPlayerDestroyed();
        }
        mBackgroundAudioOnly = false;
        mExitedBgAudioSincePause = false;
        mDeferredVideoFormat = null;
        mPendingVideoRestoreFormat = null;
        mNetworkResume.stop();
        mChromeHandler.removeCallbacksAndMessages(null);
        disposeAllMetadataActions();
        super.onDestroy();
    }

    private void disposeAllMetadataActions() {
        RxHelper.disposeActions(mAvatarAction);
        mAvatarAction = null;
        RxHelper.disposeActions(mPlaylistsAction);
        mPlaylistsAction = null;
        disposeLinkCardsActions();
    }

    private void disposeLinkCardsActions() {
        for (Disposable d : mLinkCardsActions) {
            RxHelper.disposeActions(d);
        }
        mLinkCardsActions.clear();
    }

    @Override
    public void onResume() {
        healDisabledVideoFormatPref();
        super.onResume();
        // PiP across lock/unlock (#69): the shared onResume clears the engine block, but unlocking
        // the phone resumes this fragment while the PiP window is still up, so the next lock's
        // onStop released the player and the video stopped. Keep the block while in PiP;
        // onPIPChanged drops it when the window expands back to the app.
        if (isInPIPMode()) {
            blockEngine(true);
        }
        boolean wasBgAudio = mBackgroundAudioOnly || mExitedBgAudioSincePause;
        mExitedBgAudioSincePause = false;
        exitBackgroundAudioOnlyIfVisible("onResume");
        mExitedBgAudioSincePause = false;
        int newOrientation = getResources().getConfiguration().orientation;
        MobilePlayerStylePrefs.Style newStyle = MobilePlayerStylePrefs.getStyle(requireContext());
        boolean needsFullLayoutReapply = mLayoutState == 2
                || mLayoutState <= 0
                || mOrientation != newOrientation
                || mStyle != newStyle
                || mLastGlue != getPlayerGlue()
                || mDetachedTextureView != null
                || wasBgAudio;
        if (needsFullLayoutReapply) {
            // Returning from another screen (e.g. channel opened from a Short), rotation, style
            // change, or background MP3: force a clean layout/chrome re-apply.
            mLayoutState = -1;
        }
        mOrientation = newOrientation;
        // The player style may have changed in Settings while we were away (#46).
        mStyle = newStyle;
        mSwipeEnabled = MobilePlayerStylePrefs.isSwipeGesturesEnabled(requireContext());
        mHoldSpeedEnabled = MobilePlayerStylePrefs.isHoldSpeedEnabled(requireContext());
        ensureSurfaceLayoutSyncAttached();
        if (!mBackgroundAudioOnly) {
            reattachTextureViewIfNeeded();
            if (mUpNextList != null) {
                mUpNextList.setItemViewCacheSize(2);
            }
        }
        if (needsFullLayoutReapply) {
            applyMobileLayout();
            syncSurfaceLayout();
            ensureVideoSurfaceVisible();
        }
        if (mModernChrome != null) mModernChrome.start();
        if (!mBackgroundAudioOnly && !MiniPlayerState.isMinimised()) {
            mAdaptiveQuality.start();
            SingleVideoDiskCache.onPlayerForegroundChanged(true, "onResume");
        } else {
            SingleVideoDiskCache.onPlayerForegroundChanged(false, "onResume_hidden");
        }
        updateSettingsButton();
        if (mResumeAfterSettings) {
            // Back from the Settings screen that openAppSettings() paused us for.
            mResumeAfterSettings = false;
            setPlayWhenReady(true);
        }
    }

    /**
     * Pause, open the app's Settings screen over the player, and resume when the user comes back
     * (onResume). Entry points: the Modern gear sheet, the Classic portrait panel's gear, and the
     * Shorts "You" sheet.
     */
    void openAppSettings() {
        mResumeAfterSettings = getPlayWhenReady();
        setPlayWhenReady(false);
        MobileSettingsActivity.start(requireActivity(), true);
    }

    /**
     * "Play on TV": send the current video and position to a SmartTube TV, then pause here (only once the
     * TV has it, so a failed connect leaves this player running). Already casting: reopens the remote screen.
     */
    void playOnTv() {
        Video video = getVideo();
        if (video == null || video.videoId == null) {
            return;
        }
        long position = getPositionMs();
        CastPicker.show(requireActivity(), video.videoId, video.getTitle(), position, () -> setPlayWhenReady(false));
    }

    /** Classic has no gear sheet, so its portrait panel carries the Settings shortcut. */
    private void updateSettingsButton() {
        if (mSettingsBtn != null) {
            mSettingsBtn.setVisibility(mStyle.isModern() ? View.GONE : View.VISIBLE);
        }
        if (mFullscreenBtn != null) {
            mFullscreenBtn.setVisibility(mStyle.isModern() ? View.GONE : View.VISIBLE);
        }
    }

    @Override
    protected void onMediaSessionCreated(MediaSessionCompat session) {
        mSessionToken = session != null ? session.getSessionToken() : null;
        Context ctx = getContext();
        if (ctx == null) return;
        if (session != null) {
            // Tapping the notification (or the lockscreen / carousel player) reopens the player.
            session.setSessionActivity(MediaNotificationService.createActivityIntent(ctx));
            MediaNotificationService.start(ctx, mSessionToken);
        } else if (isRestartingEngine()) {
            // Keep MediaNotificationService alive in-place across restartEngine() so Android 12+
            // background recovery never hits ForegroundServiceStartNotAllowedException.
            MediaNotificationService.prepareForRebind();
        } else if (PlaybackPresenter.instance(ctx).getView() == this) {
            // Session released by active player: drop notification rather than leaving a dead card.
            MediaNotificationService.stop(ctx);
        }
    }

    /** Mini-player (#96): log engine blocking so a failed minimise can be read from logcat. */
    @Override
    public void blockEngine(boolean block) {
        super.blockEngine(block);
        android.util.Log.d("MiniPlayer", "blockEngine(" + block + ") minimised="
                + MiniPlayerState.isMinimised());
    }

    /**
     * Keep ExoPlayer alive across in-app transitions (Mini-Player browsing Home, Description /
     * Video Info, Comments, Channel, Settings) so returning never destroys & reloads the video!
     */
    @Override
    public void maybeReleasePlayer() {
        Activity act = getActivity();
        boolean minimised = MiniPlayerState.isMinimised();
        boolean appForeground = MobileApplication.isAppInForeground();
        boolean finishing = act == null || act.isFinishing();
        boolean changingConfig = act != null && act.isChangingConfigurations();
        boolean keepAlive = BackgroundAudioPolicy.shouldKeepPlayerAliveOnStop(
                minimised, appForeground, finishing, changingConfig);
        android.util.Log.d("MiniPlayer", "maybeReleasePlayer(): minimised=" + minimised
                + " appFg=" + appForeground + " blocked=" + isEngineBlocked()
                + (keepAlive ? " -> kept" : ""));
        if (keepAlive) {
            return;
        }
        super.maybeReleasePlayer();
    }

    @Override
    public void onPause() {
        super.onPause();
        mAdaptiveQuality.stop();
        mChromeHandler.removeCallbacks(mHideShortsChr);
        mChromeHandler.removeCallbacks(mPendingShortsTap);
        mChromeHandler.removeCallbacks(mShortsFramePoll);
        mChromeHandler.removeCallbacks(mShortsFrameTimeout);
        mChromeHandler.removeCallbacks(mShortsLoopPoll);
        mChromeHandler.removeCallbacks(mShortsLoopTimeout);
        if (mModernChrome != null) mModernChrome.stop();
        if (mHoldSpeed != null) mHoldSpeed.release();
        if (mSwipe != null) mSwipe.cancel();
        if (mPinch != null) mPinch.cancelGesture();
        if (mProfileSheetDrag != null) mProfileSheetDrag.cancel();
        if (mPlaylistSheetDrag != null) mPlaylistSheetDrag.cancel();
        mStripDownInVideo = false;
        mStripDownInHeader = false;
        mStripAllowUp = false;
        mStripDragging = false;
        mStripDragDir = 0;
        mShortsSwipeDragging = false;
        recycleVelocityTrackers();
        mAwaitingShortsFrame = false;
        mAwaitingShortsLoop = false;
    }

    @Override
    public void onStop() {
        mAdaptiveQuality.stop();
        SingleVideoDiskCache.onPlayerForegroundChanged(false, "onStop");
        mChromeHandler.removeCallbacks(mRetryVideoRestore);
        super.onStop();
        Activity act = getActivity();
        Context ctx = getContext();
        boolean inPip = isInPIPMode();
        boolean finishing = act == null || act.isFinishing();
        boolean changingConfig = act != null && act.isChangingConfigurations();
        boolean screenOff = act != null && Utils.isHardScreenOff(act);
        boolean appInForeground = MobileApplication.isAppInForeground();
        boolean engineInit = isEngineInitialized();
        boolean playWhenReady = engineInit && getPlayWhenReady();
        boolean bgSound = ctx != null
                && PlayerData.instance(ctx).getBackgroundMode() == PlayerData.BACKGROUND_MODE_SOUND;
        // While TubeTube itself stays in foreground (Mini-Player, Description/Video Info, Comments,
        // Channel, Settings), NEVER drop video track or detach TextureView. Full app backgrounding
        // triggers enterBackgroundAudioOnly via MobileApplication's mAppBackgroundCallback.
        if (BackgroundAudioPolicy.shouldEnterAudioOnly(
                engineInit, inPip, finishing, changingConfig,
                MiniPlayerState.isMinimised(), true, screenOff, appInForeground)
                && (MiniPlayerState.isMinimised() || (bgSound && playWhenReady))) {
            enterBackgroundAudioOnly(screenOff ? "screen_off" : "background_home");
        }
    }

    private void recycleVelocityTrackers() {
        if (mShortsVelocity != null) {
            mShortsVelocity.recycle();
            mShortsVelocity = null;
        }
        if (mStripVelocity != null) {
            mStripVelocity.recycle();
            mStripVelocity = null;
        }
    }

    // ---- Live chat (read-only) -------------------------------------------------------------

    private final MobileLiveChat mLiveChat = new MobileLiveChat();
    /** Survives the fragment being destroyed by the mini-player, so the chat can be re-attached. */
    private static ChatReceiver sLiveChatReceiver;
    private static String sLiveChatVideoId;
    private boolean mLiveChatEntry;

    /** Prefers the player's latest setVideo() over PlaybackPresenter.getVideo() (which updates after onNewVideo dispatch). */
    @androidx.annotation.Nullable
    private Video currentVideo() {
        Video v = getVideo();
        if (v != null) {
            return v;
        }
        Context ctx = getContext();
        return ctx != null ? PlaybackPresenter.instance(ctx).getVideo() : null;
    }

    /** ChatController hands us the chat feed; the phone shows it in its own panel, not the TV overlay. */
    @Override
    public void setChatReceiver(ChatReceiver chatReceiver) {
        Context ctx = getContext();
        Video cur = currentVideo();
        sLiveChatReceiver = chatReceiver;
        sLiveChatVideoId = (chatReceiver != null && cur != null) ? cur.videoId : null;
        if (!isAdded() || ctx == null) {
            return;
        }
        initPanelViews();
        mLiveChat.bind(getActivity());
        mLiveChat.setReceiver(chatReceiver);
        updateLiveChatEntryLabel();
        applyMobileLayout();
    }

    @Override
    public void onDestroyView() {
        reattachTextureViewIfNeeded();
        hideShortsPosters();
        mAdaptiveQuality.stop();
        mChromeHandler.removeCallbacksAndMessages(null);
        disposeAllMetadataActions();
        recycleVelocityTrackers();
        mLiveChat.release();
        if (mModernChrome != null) {
            mModernChrome.destroy();
            mModernChrome = null;
        }
        if (mSwipe != null) {
            mSwipe.destroy();
            mSwipe = null;
        }
        if (mPinch != null) {
            mPinch.destroy();
            mPinch = null;
        }
        if (mHoldSpeed != null) {
            mHoldSpeed.destroy();
            mHoldSpeed = null;
        }
        if (mProfileSheetDrag != null) {
            mProfileSheetDrag.cancel();
            mProfileSheetDrag = null;
        }
        if (mPlaylistSheetDrag != null) {
            mPlaylistSheetDrag.cancel();
            mPlaylistSheetDrag = null;
        }
        if (mRoot != null) {
            if (mRootLayoutChangeListener != null) {
                mRoot.removeOnLayoutChangeListener(mRootLayoutChangeListener);
                mRootLayoutChangeListener = null;
            }
            if (mGlobalLayoutListener != null && mRoot.getViewTreeObserver().isAlive()) {
                mRoot.getViewTreeObserver().removeOnGlobalLayoutListener(mGlobalLayoutListener);
                mGlobalLayoutListener = null;
            }
            ViewCompat.setOnApplyWindowInsetsListener(mRoot, null);
        }
        if (mSurfaceRootView != null) {
            if (mSurfaceRootView instanceof com.google.android.exoplayer2.ui.AspectRatioFrameLayout) {
                ((com.google.android.exoplayer2.ui.AspectRatioFrameLayout) mSurfaceRootView)
                        .setAspectRatioListener(null);
            }
            if (mSurfaceLayoutChangeListener != null) {
                mSurfaceRootView.removeOnLayoutChangeListener(mSurfaceLayoutChangeListener);
                mSurfaceLayoutChangeListener = null;
            }
        }
        mSurfaceRootView = null;
        mSurfaceSyncAttached = false;
        if (mUpNextList != null) {
            mUpNextList.setAdapter(null);
            mUpNextList = null;
        }
        mUpNextAdapter = null;
        mRoot = null;
        mPanel = null;
        mPortraitHeaderBlock = null;
        mLinkCards = null;
        mLinkCardsKey = null;
        // Keep the receiver while the view is merely recreated or minimised: ChatController keeps
        // feeding it and never re-sends it. Drop it only when the player is really being left.
        Activity activity = getActivity();
        Context ctx = getContext();
        boolean isActiveView = ctx == null || PlaybackPresenter.instance(ctx).getView() == this;
        if (isActiveView && !MiniPlayerState.isMinimised() && (activity == null || activity.isFinishing())) {
            sLiveChatReceiver = null;
            sLiveChatVideoId = null;
        }
        super.onDestroyView();
    }

    /** Where the chat shows for the current layout; called from applyMobileLayout. */
    private void applyLiveChatLayout(boolean portraitPanel, boolean strip, boolean inPip, boolean hasVideo) {
        mLiveChat.bind(getActivity());
        Context ctx = getContext();
        Video current = ctx != null ? PlaybackPresenter.instance(ctx).getVideo() : null;
        boolean sameVideo = current != null && sLiveChatVideoId != null
                && TextUtils.equals(current.videoId, sLiveChatVideoId);
        if (!mLiveChat.isActive() && sLiveChatReceiver != null && sameVideo && !MiniPlayerState.isMinimised()) {
            mLiveChat.setReceiver(sLiveChatReceiver); // re-expanded from the mini-player
        }
        mLiveChat.layout(portraitPanel, hasVideo && !strip && !inPip,
                inPip || MiniPlayerState.isMinimised());
    }

    /** Live streams with chat turn the Comments card into a chat toggle; no chat + live = hide it. */
    private void updateLiveChatEntry(MediaItemMetadata metadata) {
        View scope = mPortraitHeaderBlock != null ? mPortraitHeaderBlock : getView();
        Activity activity = getActivity();
        View card = scope != null ? scope.findViewById(R.id.mobile_video_comments_card)
                : (activity != null ? activity.findViewById(R.id.mobile_video_comments_card) : null);
        TextView title = scope != null ? scope.findViewById(R.id.mobile_video_comments_title)
                : (activity != null ? activity.findViewById(R.id.mobile_video_comments_title) : null);
        if (card == null || title == null) {
            return;
        }
        boolean hasChat = metadata != null && metadata.getLiveChatKey() != null;
        mLiveChatEntry = hasChat;
        title.setText(hasChat ? R.string.mobile_player_live_chat : R.string.mobile_player_comments);
        card.setVisibility(metadata != null && metadata.isLive() && !hasChat ? View.GONE : View.VISIBLE);
        updateLiveChatEntryLabel();
    }

    private void updateLiveChatEntryLabel() {
        if (!isAdded()) {
            return;
        }
        View scope = mPortraitHeaderBlock != null ? mPortraitHeaderBlock : getView();
        Activity activity = getActivity();
        TextView arrow = scope != null ? scope.findViewById(R.id.mobile_video_comments_arrow)
                : (activity != null ? activity.findViewById(R.id.mobile_video_comments_arrow) : null);
        if (arrow != null) {
            arrow.setText(!mLiveChatEntry ? "›" : getString(mLiveChat.isActive()
                    ? R.string.mobile_live_chat_hide : R.string.mobile_live_chat_show));
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        mOrientation = newConfig.orientation;
        super.onConfigurationChanged(newConfig);
        resetTransientInteractionsForRotation();
        // Invalidate layout state so Portrait <-> Landscape <-> Reverse-Landscape always re-applies
        // constraints, chrome sizing, safe insets, and TextureView bounds cleanly.
        mLayoutState = -1;
        applyMobileLayout();
        syncSurfaceLayout();
        if (mRoot != null) {
            ViewCompat.requestApplyInsets(mRoot);
            mRoot.post(this::onPostRotationLayout);
        }
    }

    /** Single orientation source of truth shared with MobilePlaybackActivity. */
    private boolean isPortraitOrientation() {
        Activity activity = getActivity();
        if (activity instanceof MobilePlaybackActivity) {
            return !((MobilePlaybackActivity) activity).isLandscapeOrientation();
        }
        int orientation = mOrientation != Configuration.ORIENTATION_UNDEFINED
                ? mOrientation
                : getResources().getConfiguration().orientation;
        return orientation == Configuration.ORIENTATION_PORTRAIT;
    }

    /** Cancels in-flight swipes, 2x hold, pinch zoom, and drag transforms cleanly on rotation. */
    private void resetTransientInteractionsForRotation() {
        if (mSwipe != null) mSwipe.cancel();
        if (mHoldSpeed != null) mHoldSpeed.release();
        resetPinchZoom();
        mStripDownInVideo = false;
        mStripDownInHeader = false;
        mStripAllowUp = false;
        mStripDragging = false;
        mStripDragDir = 0;
        mOverlayTapCandidate = false;
        mOverlaySwipeExitCandidate = false;
        recycleVelocityTrackers();
        View playerView = getView();
        if (playerView != null) {
            playerView.animate().cancel();
            playerView.setScaleX(1f);
            playerView.setScaleY(1f);
            playerView.setTranslationX(0f);
            playerView.setTranslationY(0f);
            playerView.setAlpha(1f);
            if (VERSION.SDK_INT >= 28) {
                playerView.resetPivot();
            }
        }
        Activity activity = getActivity();
        if (activity instanceof MobilePlaybackActivity) {
            ((MobilePlaybackActivity) activity).resetVisualTransformsForRotation();
        }
    }

    /** Post-layout settlement pass after orientation/size swap completes. */
    private void onPostRotationLayout() {
        if (!isAdded() || mRoot == null) return;
        applyCutoutPadding();
        if (mModernChrome != null) {
            mModernChrome.applyOrientation(!isPortraitOrientation());
            mModernChrome.sync();
        }
        syncSurfaceLayout();
    }

    /**
     * Prevents SurfacePlaybackFragment.scaleIfNeeded() from leaving TextureView frozen at the
     * previous orientation's pixel dimensions after Portrait <-> Landscape rotation or Fill/Fit.
     */
    private void ensureSurfaceLayoutSyncAttached() {
        if (mSurfaceSyncAttached || getView() == null) {
            return;
        }
        View surfaceRoot = getView().findViewById(R.id.surface_root);
        if (surfaceRoot == null) {
            return;
        }
        mSurfaceSyncAttached = true;
        mSurfaceRootView = surfaceRoot;
        if (surfaceRoot instanceof com.google.android.exoplayer2.ui.AspectRatioFrameLayout) {
            // Replace SurfacePlaybackFragment's scaleIfNeeded() listener, which overwrites
            // TextureView's MATCH_PARENT with stale pixel bounds from the prior orientation.
            ((com.google.android.exoplayer2.ui.AspectRatioFrameLayout) surfaceRoot)
                    .setAspectRatioListener((targetAspectRatio, naturalAspectRatio, aspectRatioMismatch) ->
                            syncSurfaceLayout());
        }
        mSurfaceLayoutChangeListener = (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                syncSurfaceLayout();
                // Also run after the frame in case AspectRatioFrameLayout's deferred listener
                // triggers scaleIfNeeded() with stale pre-layout dimensions.
                v.post(this::syncSurfaceLayout);
            }
        };
        surfaceRoot.addOnLayoutChangeListener(mSurfaceLayoutChangeListener);
    }

    private void syncSurfaceLayout() {
        View root = getView();
        if (root == null) return;
        View surfaceRoot = root.findViewById(R.id.surface_root);
        if (surfaceRoot == null) return;
        View surfaceView;
        try {
            surfaceView = getSurfaceView();
        } catch (RuntimeException ignored) {
            return;
        }
        if (surfaceView == null || !(surfaceView.getLayoutParams() instanceof FrameLayout.LayoutParams)) {
            return;
        }
        int[] target = PlayerRotationPolicy.resolveSurfaceLayout(
                surfaceRoot.getWidth(), surfaceRoot.getHeight(), surfaceRoot.getRotation());
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (lp.width != target[0] || lp.height != target[1] || lp.gravity != Gravity.CENTER) {
            lp.width = target[0];
            lp.height = target[1];
            lp.gravity = Gravity.CENTER;
            surfaceView.setLayoutParams(lp);
        }
    }

    /**
     * The feed's Shorts badge is only a hint: YouTube also tags landscape clips as Shorts. The
     * portrait-locked 9:16 Shorts layout crops those and puts the nav bar over the picture, so once
     * the real frame size is known a landscape "Short" is demoted to a regular video.
     */
    /** Restores visibility/alpha if a cancelled minimize animation or surface swap left video hidden. */
    private void ensureVideoSurfaceVisible() {
        if (MiniPlayerState.isMinimised()) {
            return;
        }
        View playerView = getView();
        if (playerView != null && (playerView.getAlpha() < 0.99f || playerView.getVisibility() != View.VISIBLE)) {
            playerView.animate().cancel();
            playerView.setVisibility(View.VISIBLE);
            playerView.setAlpha(1f);
            playerView.setScaleX(1f);
            playerView.setScaleY(1f);
            playerView.setTranslationY(0f);
        }
        try {
            View surface = getSurfaceView();
            if (surface != null) {
                if (surface.getVisibility() != View.VISIBLE) {
                    surface.setVisibility(View.VISIBLE);
                }
                if (surface.getAlpha() < 0.99f) {
                    surface.setAlpha(1f);
                }
            }
        } catch (RuntimeException ignored) {
            // Surface not attached yet.
        }
    }

    @Override
    protected void onVideoSizeChanged(int width, int height) {
        super.onVideoSizeChanged(width, height);
        mVideoWidth = width;
        mVideoHeight = height;
        if (!mBackgroundAudioOnly && width > 0 && height > 0) {
            mPendingVideoRestoreFormat = null;
        }
        Context ctx = getContext();
        if (width > 0 && height > 0 && ctx != null
                && PlayerData.instance(ctx).getAspectRatio() == PlayerData.ASPECT_RATIO_DEFAULT) {
            // Let ExoPlayer's real decoded video dimensions drive AspectRatioFrameLayout instead
            // of any stale DASH format-0 aspect estimate from VideoLoaderController.
            super.setAspectRatio(PlayerData.ASPECT_RATIO_DEFAULT);
        }
        syncSurfaceLayout();
        ensureVideoSurfaceVisible();
        if (mModernChrome != null) {
            refreshPortraitQualityBadge(mModernChrome.currentQualityBadgeLabel());
        }
        if (mUprightFullscreen && !isVideoVertical()) {
            setUprightFullscreen(false);
        }

        Video video = PlaybackPresenter.instance(getContext()).getVideo();
        if (video != null && video.isShorts && width > height) {
            video.isShorts = false;
            Activity activity = getActivity();
            if (activity instanceof MobilePlaybackActivity) {
                ((MobilePlaybackActivity) activity).applyOrientationForCurrentVideo();
            }
            applyMobileLayout();
        }
    }

    /**
     * The forced aspect ratio is sticky: VideoLoaderController only refreshes it for DASH formats,
     * so a Short that arrives after a landscape video (or one that loads without DASH formats)
     * kept the previous 16:9 and was stretched into a wide strip in the middle of the Shorts
     * layout. A Short always follows its own frame size (ratio 0 = use the decoded size), whatever
     * the user's global aspect-ratio setting says.
     */
    @Override
    public void setAspectRatio(float ratio) {
        Video video = currentVideo();
        super.setAspectRatio(video != null && video.isShorts ? PlayerData.ASPECT_RATIO_DEFAULT : ratio);
    }

    @Override
    public void onPIPChanged(boolean isInPIP) {
        super.onPIPChanged(isInPIP);
        if (isInPIP && mBackgroundAudioOnly) {
            exitBackgroundAudioOnly("enter_pip");
        }
        // Expanded back to the app (at least STARTED; a dismissed window arrives while only
        // CREATED and MobilePlaybackActivity finishes the player): drop the PiP block (#69).
        if (!isInPIP && getActivity() != null && getActivity().getLifecycle().getCurrentState()
                .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            blockEngine(false);
        }
        applyMobileLayout();
    }

    public boolean isVideoVertical() {
        int fw = 0;
        int fh = 0;
        try {
            // On-demand size from the player's selected format: unlike the cached callback size,
            // a setVideo()/glue-rebuild ordering can't wipe it.
            FormatItem format = getVideoFormat();
            if (format != null) {
                fw = format.getWidth();
                fh = format.getHeight();
            }
        } catch (RuntimeException ignored) {
            // engine not ready: fall back to the callback size
        }
        mLastFormatW = fw;
        mLastFormatH = fh;
        return VerticalFullscreenPolicy.isVertical(fw, fh, mVideoWidth, mVideoHeight);
    }

    /** For the fullscreen-tap debug log. */
    public String videoSizeDebug() {
        return "format=" + mLastFormatW + "x" + mLastFormatH + " callback=" + mVideoWidth + "x" + mVideoHeight;
    }

    public boolean isUprightFullscreen() {
        return mUprightFullscreen;
    }

    public void setUprightFullscreen(boolean on) {
        if (mUprightFullscreen != on) {
            mUprightFullscreen = on;
            resetTransientInteractionsForRotation();
            Activity act = getActivity();
            if (act instanceof MobilePlaybackActivity) {
                ((MobilePlaybackActivity) act).reapplyFullscreen();
            }
            mLayoutState = -1;
            applyMobileLayout();
            syncSurfaceLayout();
            if (mRoot != null) {
                ViewCompat.requestApplyInsets(mRoot);
                mRoot.post(this::onPostRotationLayout);
            }
        }
    }

    @Override
    public void setVideo(Video video) {
        super.setVideo(video);
        mAdaptiveQuality.onVideoChanged(video != null ? video.videoId : null);
        SleepTimerController.onVideoChanged(video != null ? video.videoId : null);
        if (mHoldSpeed != null) {
            mHoldSpeed.release();
        }
        if (video != null && sLiveChatVideoId != null && !TextUtils.equals(video.videoId, sLiveChatVideoId)) {
            sLiveChatReceiver = null;
            sLiveChatVideoId = null;
            mLiveChat.setReceiver(null);
        }
        mVideoWidth = 0; // new video: size unknown until its first frame size arrives
        mVideoHeight = 0;
        boolean wasUprightFs = mUprightFullscreen;
        mUprightFullscreen = false;
        if (wasUprightFs && getActivity() instanceof MobilePlaybackActivity) {
            ((MobilePlaybackActivity) getActivity()).reapplyFullscreen();
        }

        // Every newly opened video starts in crisp default Original/Fit — never inheriting
        // Fill screen, pinch-zoom, stretch, or custom aspect ratio from the previous video.
        String nextVideoId = video != null ? video.videoId : null;
        if (VideoScaleResetPolicy.shouldResetScaleForVideo(mScaleResetVideoId, nextVideoId)) {
            mScaleResetVideoId = nextVideoId;
            resetVideoScaleToDefault(true);
        } else if (video != null && getView() != null) {
            super.setAspectRatio(video.isShorts ? PlayerData.ASPECT_RATIO_DEFAULT
                    : PlayerData.instance(getContext()).getAspectRatio());
        }

        if (initPanelViews()) {
            bindHeader(video);
        }
        applyMobileLayout();
        ensureVideoSurfaceVisible();

        // Keep the lockscreen notification header in sync with the current video.
        // The MediaSession persists across video changes, so onMediaSessionCreated isn't
        // re-fired — re-send it here so MediaNotificationService rebuilds from the
        // new PlaybackPresenter.getVideo() value.
        if (mSessionToken != null && video != null) {
            Context ctx = getContext();
            if (ctx != null) {
                MediaNotificationService.start(ctx, mSessionToken);
            }
        }

        // Committed Short arrived: the exit animation parked the incoming poster at screen-centre
        // showing this video's thumbnail. Snap the live surface back to centre *underneath* the
        // poster and keep the poster up — it covers the load until the video actually renders
        // (see awaitShortsFrame), so there's no black flash.
        if (mLayoutState == 2 && mLastSwipeDirection != 0) {
            resetPageViewsToZero();
            ImageView keep = mLastSwipeDirection > 0 ? mShortsNextPoster : mShortsPrevPoster;
            ImageView drop = mLastSwipeDirection > 0 ? mShortsPrevPoster : mShortsNextPoster;
            if (drop != null) {
                drop.animate().cancel();
                drop.setVisibility(View.INVISIBLE);
                drop.setImageDrawable(null);
            }
            if (keep != null) {
                keep.animate().cancel();
                keep.setTranslationY(0); // hold centred, covering the loading surface
            }
            mLastSwipeDirection = 0;
        }
    }

    private void bindHeader(Video video) {
        Context ctx = getContext();
        if (video == null || !isAdded() || ctx == null) {
            return;
        }

        // New video: start with the description collapsed (but don't collapse on the periodic
        // metadata refreshes of the same video).
        if (!TextUtils.equals(mLastVideoId, video.videoId)) {
            mLastVideoId = video.videoId;
            mExactViews = null;
            mUploadDate = null;
            mRawLikeCount = null;
            mRawDislikeCount = null;
            mUserTouchedLike = false;
            mServerInitialLiked = false;
            mServerInitialDisliked = false;
            setDescriptionExpanded(false);
            updateLiveChatEntry(null);
            loadAvatar(video);
            refreshPortraitQualityBadge(null);
            if (mUpNextList != null) {
                mUpNextList.scrollToPosition(0);
            }
        }

        mTitleView.setText(video.getTitleFull() != null ? video.getTitleFull() : "");
        if (mModernChrome != null) mModernChrome.bindVideo(video);
        String descKey = video.videoId + "|" + (video.description != null ? video.description.hashCode() : 0);
        if (!descKey.equals(mLastDescKey)) {
            mLastDescKey = descKey;
            TextLinks.DescriptionEntities entities = TextLinks.extractAll(
                    ctx, video.description, ms -> setPositionMs(ms), 3, 3);
            mDescriptionView.setText(entities.linkified);
            mLastDescHashtagsAll = entities.hashtags;
            mLastDescYtLinks = entities.youtubeLinks;
        }
        mExpandView.setVisibility(TextUtils.isEmpty(video.description) ? View.GONE : View.VISIBLE);
        refreshInfoLine(video);
        updateBellButton(video);
        loadLinkCards(video);

        if (mPortraitDownloadBtn != null) {
            boolean canDownload = OfflineSupport.isSupported()
                    && video.videoId != null && !video.isLive;
            mPortraitDownloadBtn.setVisibility(canDownload ? View.VISIBLE : View.GONE);
        }

        mChannelView.setText(video.getAuthor() != null ? video.getAuthor() : "");
        mSubsView.setText(video.subscriberCount != null ? video.subscriberCount : "");
        mViewsView.setText(extractViews(video));
        // The stats line under the title carries views now (YouTube parity).
        mViewsView.setVisibility(View.GONE);
        if (video.likeCount != null) {
            mRawLikeCount = video.likeCount;
        }
        if (video.dislikeCount != null) {
            mRawDislikeCount = video.dislikeCount;
        }
        renderLikeDislikeCounts();

        bindShortsChrome(video);
    }

    /**
     * Fetch the channel avatar for the portrait meta block. Uses an independent subscription on the
     * media service so it survives the player's own constant metadata loads (the shared
     * {@link MediaServiceManager} singleton disposes its single in-flight request on every call).
     */
    private void loadAvatar(Video video) {
        if (video == null || video.videoId == null) {
            return;
        }

        // Clear the stale portrait avatar while the new one loads. The Shorts rail channel button
        // keeps its default icon until the avatar arrives (it's always a visible action button).
        if (mPortraitAvatarView != null) mPortraitAvatarView.setVisibility(View.GONE);
        if (mShortsChannelBtn != null) mShortsChannelBtn.setImageResource(R.drawable.ic_shorts_channel);
        mAvatarVideoId = video.videoId;
        RxHelper.disposeActions(mAvatarAction);

        MediaItemService itemService = YouTubeServiceManager.instance().getMediaItemService();
        if (itemService == null) {
            return;
        }

        final String fetchId = video.videoId;
        mAvatarAction = RxHelper.execute(
                video.mediaItem != null
                        ? itemService.getMetadataObserve(video.mediaItem)
                        : itemService.getMetadataObserve(video.videoId, video.getPlaylistId(),
                                video.playlistIndex, video.playlistParams),
                (MediaItemMetadata metadata) -> {
                    Activity host = getActivity();
                    if (!isAdded() || host == null || host.isFinishing()
                            || (VERSION.SDK_INT >= 17 && host.isDestroyed())
                            || !TextUtils.equals(fetchId, mAvatarVideoId)) return;
                    if (metadata != null) {
                        updateLiveChatEntry(metadata);
                        mExactViews = metadata.getViewCount();
                        mUploadDate = metadata.getPublishedDate();
                        refreshInfoLine(PlaybackPresenter.instance(host).getVideo());
                    }
                    String url = metadata != null ? metadata.getAuthorImageUrl() : null;
                    if (url == null || url.isEmpty()) return;
                    int avatarPx = Math.round(40f * getResources().getDisplayMetrics().density);
                    if (mPortraitAvatarView != null) {
                        Glide.with(MobilePlaybackFragment.this).load(url)
                                .override(avatarPx, avatarPx).dontAnimate().circleCrop()
                                .into(mPortraitAvatarView);
                        mPortraitAvatarView.setVisibility(View.VISIBLE);
                    }
                    if (mShortsChannelBtn != null) {
                        // The Shorts rail channel button doubles as the channel avatar.
                        Glide.with(MobilePlaybackFragment.this).load(url)
                                .override(avatarPx, avatarPx).dontAnimate().circleCrop()
                                .into(mShortsChannelBtn);
                    }
                },
                error -> {});
    }

    private void bindShortsChrome(Video video) {
        if (mShortsTitleView != null) {
            mShortsTitleView.setText(video.getTitleFull() != null ? video.getTitleFull() : "");
        }
        if (mShortsChannelView != null) {
            mShortsChannelView.setText(video.getAuthor() != null ? video.getAuthor() : "");
        }
        if (mShortsLikeCount != null) {
            renderLikeDislikeCounts();
        }
        // Reflect the like/dislike state if metadata is already known (async updates come through
        // the setButtonState override).
        syncLikeDislikeTint();
    }

    /** Records the pre-tap server Like/Dislike baseline once per video for optimistic +1/-1 counts. */
    void noteUserLikeInteraction() {
        if (!mUserTouchedLike) {
            mServerInitialLiked = currentButtonState(R.id.action_thumbs_up) == PlayerUI.BUTTON_ON;
            mServerInitialDisliked = currentButtonState(R.id.action_thumbs_down) == PlayerUI.BUTTON_ON;
            mUserTouchedLike = true;
        }
    }

    private void renderLikeDislikeCounts() {
        boolean liked = currentButtonState(R.id.action_thumbs_up) == PlayerUI.BUTTON_ON;
        boolean disliked = currentButtonState(R.id.action_thumbs_down) == PlayerUI.BUTTON_ON;
        int likeDelta = mUserTouchedLike ? ((liked ? 1 : 0) - (mServerInitialLiked ? 1 : 0)) : 0;
        int dislikeDelta = mUserTouchedLike ? ((disliked ? 1 : 0) - (mServerInitialDisliked ? 1 : 0)) : 0;

        String displayLike = LikeCountFormatter.applyDelta(mRawLikeCount, likeDelta);
        String displayDislike = LikeCountFormatter.applyDelta(mRawDislikeCount, dislikeDelta);

        if (mPortraitLikeBtn != null) {
            mPortraitLikeBtn.setText(displayLike != null
                    ? Helpers.THUMB_UP + " " + displayLike : Helpers.THUMB_UP);
        }
        if (mPortraitDislikeBtn != null) {
            mPortraitDislikeBtn.setText(displayDislike != null
                    ? Helpers.THUMB_DOWN + " " + displayDislike : Helpers.THUMB_DOWN);
        }
        if (mShortsLikeCount != null) {
            mShortsLikeCount.setText(displayLike != null ? displayLike : "");
        }
    }

    /** Updates the 1-tap portrait Quality pill text (e.g. "1080p60" or "Quality"). */
    void refreshPortraitQualityBadge(String qualityLabel) {
        if (mPortraitQualityBtn == null || !isAdded()) {
            return;
        }
        String text = !TextUtils.isEmpty(qualityLabel)
                ? qualityLabel
                : getString(R.string.mobile_player_quality_short);
        if (!TextUtils.equals(mPortraitQualityBtn.getText(), text)) {
            mPortraitQualityBtn.setText(text);
        }
    }

    /** Tint the rail like/dislike icons to match the current button state. */
    private void syncLikeDislikeTint() {
        boolean liked    = getButtonState(R.id.action_thumbs_up)   == PlayerUI.BUTTON_ON;
        boolean disliked = getButtonState(R.id.action_thumbs_down) == PlayerUI.BUTTON_ON;
        if (mShortsLikeBtn    != null) tintRailButton(mShortsLikeBtn,    liked);
        if (mShortsDislikeBtn != null) tintRailButton(mShortsDislikeBtn, disliked);
        tintPortraitButton(mPortraitLikeBtn,    liked);
        tintPortraitButton(mPortraitDislikeBtn, disliked);
        syncPortraitSubscribe(getButtonState(R.id.action_subscribe) == PlayerUI.BUTTON_ON);
    }

    private void syncPortraitSubscribe(boolean subscribed) {
        if (mPortraitSubscribeBtn != null) {
            mPortraitSubscribeBtn.setText(subscribed ? R.string.subscribed_to_channel : R.string.action_subscribe);
            int l = mPortraitSubscribeBtn.getPaddingLeft();
            int t = mPortraitSubscribeBtn.getPaddingTop();
            int r = mPortraitSubscribeBtn.getPaddingRight();
            int b = mPortraitSubscribeBtn.getPaddingBottom();
            mPortraitSubscribeBtn.setBackgroundResource(
                    subscribed ? R.drawable.bg_mobile_panel_pill : R.drawable.bg_subscribe_pill);
            mPortraitSubscribeBtn.setPadding(l, t, r, b);
            mPortraitSubscribeBtn.setTextColor(subscribed ? 0xFF8F9EB2 : 0xFFFFFFFF);
        }
        updateBellButton(currentVideo());
    }

    private void tintPortraitButton(TextView btn, boolean active) {
        if (btn != null) {
            btn.setTextColor(active ? SHORTS_ACTIVE_TINT : 0xFFAAAAAA);
            btn.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    private void tintRailButton(ImageView btn, boolean active) {
        if (active) {
            btn.setColorFilter(SHORTS_ACTIVE_TINT);
        } else {
            btn.clearColorFilter();
        }
    }

    private int currentButtonState(int buttonId) {
        return getButtonState(buttonId) == PlayerUI.BUTTON_ON ? PlayerUI.BUTTON_ON : PlayerUI.BUTTON_OFF;
    }

    /** Mirror Leanback button-state changes (metadata load + click toggles) onto the rail icons. */
    @Override
    public void setButtonState(int buttonId, int buttonState) {
        super.setButtonState(buttonId, buttonState);
        boolean active = buttonState == PlayerUI.BUTTON_ON;
        if (buttonId == R.id.action_thumbs_up) {
            if (mShortsLikeBtn    != null) tintRailButton(mShortsLikeBtn,    active);
            tintPortraitButton(mPortraitLikeBtn, active);
            renderLikeDislikeCounts();
        } else if (buttonId == R.id.action_thumbs_down) {
            if (mShortsDislikeBtn    != null) tintRailButton(mShortsDislikeBtn,    active);
            tintPortraitButton(mPortraitDislikeBtn, active);
            renderLikeDislikeCounts();
        } else if (buttonId == R.id.action_subscribe) {
            syncPortraitSubscribe(active);
        }
        if (mModernChrome != null) mModernChrome.update();
    }

    /** Views/date: the first non-author segment of "Author • views • date". */
    private String extractViews(Video video) {
        String second = Helpers.toString(video.getSecondTitle());
        String author = video.getAuthor();
        if (second != null) {
            for (String segment : second.split(Video.TERTIARY_TEXT_DELIM)) {
                segment = segment.trim();
                if (!segment.isEmpty() && (author == null || !segment.equals(author.trim()))) {
                    return segment;
                }
            }
        }
        return "";
    }

    private void setDescriptionExpanded(boolean expanded) {
        if (mDescriptionView != null) {
            mDescriptionView.setVisibility(expanded ? View.VISIBLE : View.GONE);
            mExpandView.setText(expanded ? "▴" : "▾");
            if (mLinkCards != null) {
                mLinkCards.setVisibility(expanded && mLinkCards.getChildCount() > 0 ? View.VISIBLE : View.GONE);
            }
            refreshInfoLine(PlaybackPresenter.instance(getContext()).getVideo());
        }
    }

    private static String[] secondTitleParts(CharSequence secondTitle) {
        if (secondTitle == null) {
            return new String[0];
        }
        return secondTitle.toString().replace(Video.TERTIARY_TEXT_DELIM + " LIVE", "")
                .split(Video.TERTIARY_TEXT_DELIM);
    }

    /**
     * Stats line under the title. Collapsed: "31k views  20 hr ago  #tag". Expanded: exact view
     * count + absolute upload date + up to three hashtags, as YouTube shows them. Listing cards
     * order the second title author, views, age; the metadata one is author, age, views.
     */
    private void refreshInfoLine(Video video) {
        Context ctx = getContext();
        if (mInfoView == null || video == null || !isAdded() || ctx == null) {
            return;
        }

        boolean expanded = mDescriptionView != null && mDescriptionView.getVisibility() == View.VISIBLE;
        String views = null;
        String age = null;

        String[] card = secondTitleParts(video.getSecondTitle());
        int a = card.length < 4 ? 0 : 1; // leading label (4K, Stream...) shifts the author
        if (card.length >= a + 3) {
            views = card[a + 1].trim();
            age = card[a + 2].trim();
        } else {
            String[] meta = secondTitleParts(video.getSecondTitleFull());
            int m = meta.length < 4 ? 0 : 1;
            if (meta.length >= m + 3) {
                age = meta[m + 1].trim();
                views = meta[m + 2].trim();
            }
        }
        if (views == null || views.isEmpty()) {
            views = extractViews(video);
        }

        if (expanded) {
            if (!TextUtils.isEmpty(mExactViews)) views = mExactViews;
            if (!TextUtils.isEmpty(mUploadDate)) age = mUploadDate;
        }

        String tagsPart = mLastDescHashtagsAll;
        if (!expanded && tagsPart != null) {
            int sp = tagsPart.indexOf(' ');
            if (sp > 0) tagsPart = tagsPart.substring(0, sp);
        }
        StringBuilder sb = new StringBuilder();
        for (String part : new String[]{views, age, tagsPart}) {
            if (!TextUtils.isEmpty(part)) {
                if (sb.length() > 0) sb.append("   ");
                sb.append(part);
            }
        }

        mInfoView.setText(TextLinks.linkify(ctx, sb, null));
        mInfoView.setVisibility(sb.length() > 0 ? View.VISIBLE : View.GONE);
    }

    /**
     * YouTube-app style cards for videos linked from the description: thumbnail, title and
     * "YouTube - channel - age". Metadata comes from an independent subscription (see loadAvatar);
     * a link whose lookup fails simply gets no card (the link in the text still works).
     */
    private void loadLinkCards(Video video) {
        if (mLinkCards == null || video == null) {
            return;
        }
        String key = video.videoId + "|" + (video.description != null ? video.description.hashCode() : 0);
        if (key.equals(mLinkCardsKey)) {
            return;
        }
        mLinkCardsKey = key;
        disposeLinkCardsActions();
        mLinkCards.removeAllViews();
        mLinkCards.setVisibility(View.GONE);

        MediaItemService itemService = YouTubeServiceManager.instance().getMediaItemService();
        if (itemService == null) {
            return;
        }
        java.util.List<String[]> ytLinks = key.equals(mLastDescKey)
                ? mLastDescYtLinks : TextLinks.youtubeVideoLinks(video.description, 3);
        for (String[] link : ytLinks) {
            if (TextUtils.equals(link[1], video.videoId)) {
                continue; // link to the video being watched
            }
            final String url = link[0];
            final String id = link[1];
            final String forKey = key;
            Disposable d = RxHelper.execute(itemService.getMetadataObserve(id, null, -1, null),
                    (MediaItemMetadata md) -> {
                        Activity host = getActivity();
                        if (!isAdded() || host == null || host.isFinishing()
                                || (VERSION.SDK_INT >= 17 && host.isDestroyed())
                                || mLinkCards == null || !forKey.equals(mLinkCardsKey)
                                || md == null || TextUtils.isEmpty(md.getTitle())) {
                            return;
                        }
                        View card = LayoutInflater.from(host)
                                .inflate(R.layout.mobile_link_card, mLinkCards, false);
                        ((TextView) card.findViewById(R.id.link_card_title)).setText(md.getTitle());
                        String[] parts = secondTitleParts(md.getSecondTitle());
                        String age = parts.length >= 3 ? parts[1].trim() : null;
                        StringBuilder sub = new StringBuilder("YouTube");
                        if (!TextUtils.isEmpty(md.getAuthor())) sub.append(" \u2022 ").append(md.getAuthor());
                        if (!TextUtils.isEmpty(age)) sub.append(" \u2022 ").append(age);
                        ((TextView) card.findViewById(R.id.link_card_sub)).setText(sub);
                        float ld = getResources().getDisplayMetrics().density;
                        Glide.with(MobilePlaybackFragment.this)
                                .load("https://i.ytimg.com/vi/" + id + "/mqdefault.jpg")
                                .format(com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565)
                                .override(Math.round(112f * ld), Math.round(63f * ld))
                                .dontAnimate()
                                .into((ImageView) card.findViewById(R.id.link_card_thumb));
                        card.setOnClickListener(v -> {
                            Context c = getContext();
                            if (c != null) TextLinks.openUrl(c, url);
                        });
                        mLinkCards.addView(card);
                        mLinkCards.setVisibility(mDescriptionView != null && mDescriptionView.getVisibility() == View.VISIBLE
                                ? View.VISIBLE : View.GONE);
                    },
                    error -> {});
            if (d != null) {
                mLinkCardsActions.add(d);
            }
        }
    }

    private void updateBellButton(Video video) {
        if (mBellBtn == null) {
            return;
        }
        boolean show = video != null && video.notificationStates != null
                && !video.notificationStates.isEmpty()
                && getButtonState(R.id.action_subscribe) == PlayerUI.BUTTON_ON;
        mBellBtn.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /** All / Personalised / None picker, the same options the channel page bell offers. */
    private void showBellDialog() {
        Video video = PlaybackPresenter.instance(getContext()).getVideo();
        Activity activity = getActivity();
        if (video == null || activity == null || video.notificationStates == null
                || video.notificationStates.isEmpty()) {
            return;
        }
        final List<NotificationState> states = video.notificationStates;
        String[] titles = new String[states.size()];
        int checked = -1;
        for (int i = 0; i < states.size(); i++) {
            NotificationState s = states.get(i);
            titles[i] = s.getTitle() != null ? s.getTitle() : "";
            if (s.isSelected()) checked = i;
        }
        final int[] selected = {checked};
        new android.app.AlertDialog.Builder(activity)
                .setSingleChoiceItems(titles, checked, (dialog, which) -> selected[0] = which)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    if (selected[0] >= 0 && selected[0] < states.size()) {
                        MediaServiceManager.instance().setNotificationState(states.get(selected[0]),
                                e -> MessageHelpers.showMessage(activity,
                                        activity.getString(R.string.mobile_notifications_update_failed)));
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    @Override
    public void updateSuggestions(VideoGroup group) {
        // In strip mode (and in the Modern styles, which have More videos instead) the rows stay
        // empty — see mSuggestionGroups.
        if (!mStripMode && !mStyle.isModern()) {
            super.updateSuggestions(group);
        }

        if (group != null && group.getAction() == VideoGroup.ACTION_SYNC) {
            // Percent-watched refresh of existing items: redraw the up-next watched bars.
            if (mUpNextAdapter != null) {
                mUpNextAdapter.sync(group.getVideos());
            }
            return;
        }

        if (group == null || group.isEmpty()) {
            return;
        }

        // Modern player mode never shows Leanback suggestion rows (only chapters are queried via
        // mSuggestionGroups), so avoid duplicating 50-100+ Up Next Video objects in ART Heap.
        if (!mStyle.isModern() || group.isChapters()) {
            mSuggestionGroups.add(group);
        }

        // Chapters get their own labelled strip at the top of the list (tap = seek).
        if (group.isChapters()) {
            if (initPanelViews()) {
                mUpNextAdapter.setChapters(group.getVideos());
            }
            return;
        }

        // Shorts shelves are rows-only content — the panel is a plain up-next list.
        if (group.isShorts()) {
            return;
        }

        if (initPanelViews()) {
            if (group.getAction() == VideoGroup.ACTION_REPLACE) {
                mUpNextAdapter.clear();
            }
            mUpNextAdapter.appendVideos(filterCurrent(group.getVideos()));
        }
    }

    @Override
    public void removeSuggestions(VideoGroup group) {
        super.removeSuggestions(group);

        if (group != null) {
            mSuggestionGroups.remove(group);
            if (initPanelViews()) {
                mUpNextAdapter.remove(group.getVideos());
            }
        }
    }

    @Override
    public void clearSuggestions() {
        super.clearSuggestions();

        mSuggestionGroups.clear();
        if (initPanelViews()) {
            mUpNextAdapter.clear();
        }
    }

    /** The suggestions usually lead with the video that is already playing — skip it. */
    private List<Video> filterCurrent(List<Video> videos) {
        Video current = PlaybackPresenter.instance(getContext()).getVideo();
        if (videos == null || current == null || current.videoId == null) {
            return videos;
        }

        List<Video> result = new ArrayList<>(videos.size());
        for (Video video : videos) {
            if (video != null && !video.isShorts && !current.videoId.equals(video.videoId)) {
                result.add(video);
            }
        }
        return result;
    }

    @Override
    public void onDispatchTouchEvent(MotionEvent event) {
        // Touches below the 16:9 player strip belong to the up-next panel — ignore them.
        View playerView = getView();
        if (mStripMode && playerView != null && event.getY() > viewBottomInWindow(playerView)) {
            return;
        }
        // In Shorts mode all touch is managed by interceptPlayerTouch (drag pager + tap-toggle).
        // Returning here prevents Leanback's double-tap seek from firing in Shorts.
        if (mLayoutState == 2) {
            return;
        }
        super.onDispatchTouchEvent(event);
    }

    /**
     * Touch fix for the faded overlay: Leanback "hides" the controls by fading them out, leaving
     * every button VISIBLE and hit-testable (fine on TV — no touchscreen). A tap on the supposedly
     * empty video could press an invisible control. In Shorts mode this also drives the vertical
     * pager drag and the tap-to-toggle play/pause behavior.
     * Called from the activity's dispatchTouchEvent; returns true to consume the event.
     */
    public boolean interceptPlayerTouch(MotionEvent event) {
        View playerView = getView();
        if (playerView == null) return false;

        // Active 2x hold always gets ACTION_UP/ACTION_CANCEL so speed can never get stuck at 2x
        // across screen-lock, sheet open, or layout transitions.
        if (mHoldSpeed != null && mHoldSpeed.isHolding() && !mReplayingTouch) {
            return mHoldSpeed.handle(event, false);
        }

        // Screen Lock: swallow all player gestures/taps until the user taps the Unlock pill.
        if (mModernChrome != null && mModernChrome.isScreenLocked()) {
            return mModernChrome.handleLockedTouch(event);
        }

        // Modern styles' settings / More videos sheet: the card takes its own touches, a tap outside closes it.
        if (mModernChrome != null && mModernChrome.isSheetOpen()) {
            return mModernChrome.handleSheetTouch(event);
        }

        // Press and hold: 2x while held. Watches first; once it fires it owns the gesture.
        if (mHoldSpeed != null && mLayoutState != 2 && !mReplayingTouch
                && mHoldSpeed.handle(event, event.getActionMasked() == MotionEvent.ACTION_DOWN
                        && holdSpeedCanStart(event, playerView))) {
            return true;
        }

        // Shorts: all touch is managed here (drag pager + tap-to-toggle).
        if (mLayoutState == 2) {
            return handleShortsTouchEvent(event);
        }

        // Portrait strip: interactive vertical drag — drag down to smoothly minimize into the
        // Mini-Player (following the thumb 1:1), drag up (Modern styles) to enter fullscreen.
        if (mLayoutState == 1 && !mReplayingTouch && handleStripVerticalDrag(event, playerView)) {
            return true;
        }

        // Pinch to zoom (#85): watches every touch in the fullscreen player; at the second finger the
        // pinch takes the gesture over and whatever the first finger started is cancelled.
        if (mPinch != null && !mReplayingTouch) {
            if (mPinch.isActive()) {
                return mPinch.handle(event);
            }
            if (pinchCanWatch() && mPinch.watch(event)) {
                cancelForPinch(event);
                return true;
            }
        }

        // Touch swipe gestures (#48): brightness (left), volume (right), seek (horizontal), exit FS (center).
        if (mSwipe != null && !mReplayingTouch) {
            if (mSwipe.isActive()) {
                return mSwipe.handle(event, this::replayTouch);
            }
            boolean swipeSettingAllowed = mSwipeEnabled && (mStyle.isModern() || !isSuggestionsShown());
            if (swipeSettingAllowed
                    && event.getActionMasked() == MotionEvent.ACTION_DOWN
                    && swipeCanStart(event, playerView)) {
                boolean fullscreen = mLayoutState == 0;
                boolean volumeAllowed = fullscreen && mSwipeEnabled;
                boolean brightnessAllowed = fullscreen && mSwipeEnabled
                        && MobilePlayerStylePrefs.isBrightnessSwipeEnabled(requireContext());
                Activity host = getActivity();
                Runnable exitFs = fullscreen && host instanceof MobilePlaybackActivity
                        ? ((MobilePlaybackActivity) host)::toggleFullscreen
                        : null;
                Runnable onEngaged = () -> {
                    if (mHoldSpeed != null) {
                        mHoldSpeed.release();
                    }
                    if (isOverlayShown()) {
                        mForceHideControls = true;
                        hideControlsOverlay(false);
                        mForceHideControls = false;
                    }
                };
                return mSwipe.start(event, playerView, volumeAllowed, brightnessAllowed,
                        true, exitFs, onEngaged);
            }
        }

        // Non-Shorts, controls showing: a tap on empty video hides them (#39).
        if (isOverlayShown()) return handleOverlayShownTouch(event, playerView);

        // Non-Shorts: original phantom-tap guard.
        if (event.getY() > viewBottomInWindow(playerView)) return false;
        // Tap to pause style (#46): a tap plays/pauses and a double tap seeks, via our own detector
        // (upstream's path shows the controls on touch-down, before a tap can be told apart).
        if (mStyle.tapTogglesPlayback() && mTapDetector != null) {
            mTapDetector.onTouchEvent(event);
            return true;
        }
        onDispatchTouchEvent(event); // overlay tickle + double-tap seek
        return true;
    }

    private float mStripDownX;
    private float mStripDownY;
    private float mStripOriginY;
    private boolean mStripDownInVideo;
    private boolean mStripDownInHeader;
    private boolean mStripAllowUp;
    private boolean mStripDragging;
    private int mStripDragDir; // +1 = down (minimize), -1 = up (fullscreen)
    private VelocityTracker mStripVelocity;

    /** True only when the touch starts directly on a seek bar (horizontal scrubbing). */
    private boolean hitsSeekBar(View root, float winX, float winY) {
        if (root == null || root.getVisibility() != View.VISIBLE || root.getAlpha() == 0f
                || !viewContainsInWindow(root, winX, winY)) {
            return false;
        }
        if (root instanceof ModernSeekBar || root instanceof android.widget.SeekBar) {
            return true;
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (hitsSeekBar(g.getChildAt(i), winX, winY)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True if the touch starts on the video header right below video AND the list is at the very top. */
    private boolean hitsPortraitHeader(Activity activity, float winX, float winY) {
        if (mUpNextList != null && mUpNextList.canScrollVertically(-1)) {
            return false; // Scrolled into recommendations: dragging down scrolls back up to header
        }
        View scope = mPortraitHeaderBlock != null ? mPortraitHeaderBlock : activity.findViewById(android.R.id.content);
        if (scope == null || !ViewCompat.isAttachedToWindow(scope)) {
            return false;
        }
        int[] headerIds = {
                R.id.mobile_video_title_row,
                R.id.mobile_video_info,
                R.id.mobile_video_channel_row
        };
        for (int id : headerIds) {
            View v = scope.findViewById(id);
            if (v != null && v.getVisibility() == View.VISIBLE && viewContainsInWindow(v, winX, winY)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Zero-miss YouTube-style interactive portrait drag:
     * - Drag DOWN starting anywhere on the 16:9 video (even over Play/Pause!) OR on the title/channel
     *   header -> immediately reveals live Home behind the shrinking TextureView video -> releases
     *   cleanly into the docked Kakashi Mini-Player with zero double-transition stutter!
     * - Drag UP on the 16:9 video (Modern styles) -> subtle lift -> enters Fullscreen.
     * Only the seek bar blocks drag-down so horizontal scrubbing stays crisp; normal taps still click.
     */
    private boolean handleStripVerticalDrag(MotionEvent event, View playerView) {
        Activity activity = getActivity();
        if (activity == null) {
            return false;
        }
        float density = getResources().getDisplayMetrics().density;
        int slop = mDragThresholdPx > 0
                ? mDragThresholdPx
                : ViewConfiguration.get(activity).getScaledTouchSlop();

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                if (mStripVelocity != null) {
                    mStripVelocity.recycle();
                    mStripVelocity = null;
                }
                mStripDownX = event.getX();
                mStripDownY = event.getY();
                mStripDragging = false;
                mStripDragDir = 0;

                boolean inVideo = !isInPipMode() && viewContainsInWindow(playerView, mStripDownX, mStripDownY);
                boolean onSeekBar = inVideo && isOverlayShown()
                        && hitsSeekBar(activity.findViewById(R.id.mobile_modern_chrome), mStripDownX, mStripDownY);
                boolean inHeader = !isInPipMode() && !inVideo && hitsPortraitHeader(activity, mStripDownX, mStripDownY);

                mStripDownInVideo = (inVideo && !onSeekBar) || inHeader;
                mStripDownInHeader = inHeader;
                mStripAllowUp = inVideo && !onSeekBar && mStyle.isModern();
                if (mStripDownInVideo) {
                    mStripVelocity = VelocityTracker.obtain();
                    addWindowVelocity(mStripVelocity, event);
                }
                return false;
            }

            case MotionEvent.ACTION_MOVE: {
                if (!mStripDownInVideo) {
                    return false;
                }
                if (mStripVelocity != null) {
                    addWindowVelocity(mStripVelocity, event);
                }
                float dx = event.getX() - mStripDownX;
                float dy = event.getY() - mStripDownY;
                if (!mStripDragging) {
                    // Forgiving human-thumb hysteresis: only abort if clearly horizontal, never on
                    // minor diagonal jitter at the start of a downward thumb sweep!
                    if (Math.abs(dx) > Math.max(slop * 1.4f, Math.abs(dy) * 1.3f)) {
                        mStripDownInVideo = false;
                        return false;
                    }
                    // On Title/Info/Channel header require a more deliberate downward pull (2.2x slop)
                    // so tapping Title/Description never trips interactive minimize or translucency.
                    float downSlop = mStripDownInHeader ? (slop * 2.2f) : slop;
                    float slopeRatio = mStripDownInHeader ? 1.4f : 0.75f;
                    if (dy > downSlop && dy > Math.abs(dx) * slopeRatio) {
                        mStripDragging = true;
                        mStripDragDir = 1;
                        mStripOriginY = event.getY();
                        if (mHoldSpeed != null) {
                            mHoldSpeed.release();
                        }
                        if (mSwipe != null) {
                            mSwipe.cancel();
                        }
                        if (isOverlayShown()) {
                            hideControlsOverlay(false);
                        }
                        dispatchCancelToTree(event);
                        if (activity instanceof MobilePlaybackActivity) {
                            ((MobilePlaybackActivity) activity).beginInteractiveMinimize();
                        }
                    } else if (mStripAllowUp && -dy > slop && -dy > Math.abs(dx) * 1.15f) {
                        mStripDragging = true;
                        mStripDragDir = -1;
                        mStripOriginY = event.getY();
                        if (mHoldSpeed != null) {
                            mHoldSpeed.release();
                        }
                        if (mSwipe != null) {
                            mSwipe.cancel();
                        }
                        dispatchCancelToTree(event);
                    } else {
                        return false;
                    }
                }
                if (mStripDragging) {
                    float dragY = event.getY() - mStripOriginY;
                    if (mStripDragDir > 0) {
                        if (activity instanceof MobilePlaybackActivity) {
                            ((MobilePlaybackActivity) activity).updateInteractiveMinimize(dragY);
                        }
                    } else {
                        // Upward pull toward fullscreen: subtle tactile zoom lift on video strip.
                        float pull = dragY < 0f
                                ? KakashiMotion.applyRubberBand(-dragY, 64f * density)
                                : 0f;
                        float p = Math.min(1f, pull / (64f * density));
                        playerView.animate().cancel();
                        playerView.setScaleX(1f + 0.045f * p);
                        playerView.setScaleY(1f + 0.045f * p);
                    }
                    return true;
                }
                return false;
            }

            case MotionEvent.ACTION_POINTER_DOWN:
                return mStripDragging;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                boolean wasDragging = mStripDragging;
                int dir = mStripDragDir;
                float dragY = event.getY() - mStripOriginY;
                float vy = 0f;
                if (mStripVelocity != null) {
                    addWindowVelocity(mStripVelocity, event);
                    mStripVelocity.computeCurrentVelocity(1000);
                    vy = mStripVelocity.getYVelocity();
                    mStripVelocity.recycle();
                    mStripVelocity = null;
                }
                mStripDownInVideo = false;
                mStripAllowUp = false;
                mStripDragging = false;
                mStripDragDir = 0;

                if (!wasDragging) {
                    return false;
                }
                int action = event.getActionMasked() == MotionEvent.ACTION_UP
                        ? SwipePhysicsPolicy.decidePortraitVideoDrag(dragY, vy, Math.max(playerView.getHeight(), 1), density)
                        : SwipePhysicsPolicy.VIDEO_DRAG_NONE;

                if (dir > 0 && action == SwipePhysicsPolicy.VIDEO_DRAG_MINIMIZE
                        && activity instanceof MobilePlaybackActivity) {
                    KakashiMotion.hapticTick(playerView);
                    ((MobilePlaybackActivity) activity).minimiseOrCloseFromDrag(vy);
                } else if (dir < 0 && action == SwipePhysicsPolicy.VIDEO_DRAG_FULLSCREEN
                        && activity instanceof MobilePlaybackActivity) {
                    playerView.animate().scaleX(1f).scaleY(1f).setDuration(140)
                            .setInterpolator(KakashiMotion.SMOOTH_DECEL).start();
                    KakashiMotion.hapticTick(playerView);
                    ((MobilePlaybackActivity) activity).toggleFullscreen();
                } else if (dir > 0 && activity instanceof MobilePlaybackActivity) {
                    ((MobilePlaybackActivity) activity).cancelInteractiveMinimize();
                } else {
                    playerView.animate().scaleX(1f).scaleY(1f)
                            .setDuration(170).setInterpolator(KakashiMotion.SMOOTH_DECEL).start();
                }
                return true;
            }

            default:
                return false;
        }
    }

    private void dispatchCancelToTree(MotionEvent event) {
        Activity activity = getActivity();
        if (activity == null) return;
        MotionEvent cancel = MotionEvent.obtain(event);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        activity.getWindow().superDispatchTouchEvent(cancel);
        cancel.recycle();
    }

    private static void addWindowVelocity(VelocityTracker tracker, MotionEvent event) {
        MotionEvent copy = MotionEvent.obtain(event);
        copy.setLocation(event.getX(), event.getY());
        tracker.addMovement(copy);
        copy.recycle();
    }

    /**
     * Swipes start only in the landscape full-screen player with the controls hidden, and not near
     * an edge, where the system's own swipes (notification shade, back gesture) live.
     * Note: left half is allowed even in "Volume only" mode so horizontal swipe-to-seek works
     * smoothly across the whole screen (brightness vertical swipe is gated inside SwipeGestures).
     */
    private boolean swipeCanStart(MotionEvent down, View playerView) {
        if ((mLayoutState != 0 && mLayoutState != 1) || isInPipMode()) {
            return false;
        }
        Activity activity = getActivity();
        if (activity == null) {
            return false;
        }
        float density = getResources().getDisplayMetrics().density;
        float edgeX = 16 * density;
        float edgeY = 20 * density;
        int[] loc = new int[2];
        playerView.getLocationInWindow(loc);
        float rx = down.getX();
        float ry = down.getY();
        boolean inBounds = rx > loc[0] + edgeX && rx < loc[0] + playerView.getWidth() - edgeX
                && ry > loc[1] + edgeY && ry < loc[1] + playerView.getHeight() - edgeY;
        boolean hitsControl = isOverlayShown() && hitsPlayerControl(
                activity.getWindow().getDecorView(),
                rx,
                ry,
                Math.max(1, playerView.getWidth() * playerView.getHeight() / 2));
        return SwipeGesturePolicy.canStartSwipe(mLayoutState == 2, isInPipMode(), inBounds, hitsControl);
    }

    private final SwipeGestures.SeekHost mSwipeSeekHost = new SwipeGestures.SeekHost() {
        @Override public long getPositionMs() { return MobilePlaybackFragment.this.getPositionMs(); }
        @Override public long getDurationMs() { return MobilePlaybackFragment.this.getDurationMs(); }
        @Override public void seekTo(long positionMs) {
            MobilePlaybackFragment.this.setPositionMs(positionMs);
        }
    };

    /** Pinch to zoom works in the fullscreen player (landscape & upright), controls showing or not. */
    private boolean pinchCanWatch() {
        return mLayoutState == 0 && !isInPipMode();
    }

    @Override
    public void setResizeMode(int resizeMode) {
        super.setResizeMode(resizeMode);
        mFillScreen = resizeMode == com.google.android.exoplayer2.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM;
        if (mModernChrome != null) {
            mModernChrome.update();
        }
    }

    boolean isFillScreen() {
        return mFillScreen;
    }

    void toggleFillScreen() {
        mFillScreen = !mFillScreen;
        applyFillResizeMode(true);
        if (mPinch != null) {
            mPinch.showStatus(getString(mFillScreen ? R.string.mobile_zoom_fill : R.string.mobile_zoom_fit));
        }
    }

    private void resetFillScreen() {
        if (mFillScreen) {
            mFillScreen = false;
            applyFillResizeMode(true);
        }
    }

    private void applyFillResizeMode(boolean resetPinchGesture) {
        if (mPinch != null) {
            if (resetPinchGesture) {
                mPinch.reset(false);
            } else {
                mPinch.resetTransformOnly();
            }
        }
        super.setZoomPercents(-1);
        setResize(mFillScreen
                ? com.google.android.exoplayer2.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                : com.google.android.exoplayer2.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT);
        syncSurfaceLayout();
        View playerView = getView();
        if (playerView != null) {
            playerView.post(this::syncSurfaceLayout);
        }
    }

    /**
     * A pinch just began: a held swipe is dropped (its DOWN never reached anything else);
     * otherwise the normal path and the view tree (controls showing: buttons, seek bar), which
     * have seen the first finger, get a CANCEL so no tap, double-tap seek or button press comes
     * out of it.
     */
    private void cancelForPinch(MotionEvent event) {
        if (mSwipe != null && mSwipe.isActive()) {
            mSwipe.cancel();
            return;
        }
        MotionEvent cancel = MotionEvent.obtain(event);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        replayTouch(cancel);
        requireActivity().getWindow().superDispatchTouchEvent(cancel);
        cancel.recycle();
    }

    /** A hold may start on the video itself, not on a visible control. */
    private boolean holdSpeedCanStart(MotionEvent down, View playerView) {
        boolean onVideo = down.getY() <= viewBottomInWindow(playerView)
                && !(isOverlayShown() && hitsPlayerControl(requireActivity().getWindow().getDecorView(),
                        down.getX(), down.getY(), playerView.getWidth() * playerView.getHeight() / 2));
        return HoldSpeedPolicy.canWatch(mHoldSpeedEnabled, mLayoutState == 2, isInPipMode(),
                getPlayWhenReady(), onVideo);
    }

    private final HoldSpeed.Host mHoldSpeedHost = new HoldSpeed.Host() {
        @Override public float getSpeed() { return MobilePlaybackFragment.this.getSpeed(); }
        @Override public void setSpeed(float speed) { MobilePlaybackFragment.this.setSpeed(speed); }
        @Override public void onHoldStarted(MotionEvent down) { cancelForPinch(down); }
    };

    /** PinchZoom's target: the video view (the aspect-ratio frame holding the surface). */
    private final PinchZoom.Target mPinchTarget = () -> getView() != null ? getView().findViewById(R.id.surface_root) : null;

    /** Lets PinchZoom smoothly exit Fill Screen back to Original Fit when pinching inward. */
    private final PinchZoom.FillHost mPinchFillHost = new PinchZoom.FillHost() {
        @Override
        public boolean isFillScreen() {
            return mFillScreen;
        }

        @Override
        public void exitFillScreenFromPinch() {
            if (mFillScreen) {
                mFillScreen = false;
                // Keep PinchZoom's active gesture & unfilled guard intact until fingers lift.
                applyFillResizeMode(false);
            }
            if (mModernChrome != null) {
                mModernChrome.update();
            }
        }
    };

    /** Leaving the landscape player: back to the whole picture. */
    private void resetPinchZoom() {
        if (mPinch != null) {
            mPinch.reset(false);
        }
    }

    /** SwipeGestures hands back a touch that wasn't a swipe: run it through the normal path. */
    private boolean replayTouch(MotionEvent event) {
        mReplayingTouch = true;
        try {
            boolean handled = interceptPlayerTouch(event);
            if (!handled && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                Activity act = getActivity();
                if (act != null) {
                    act.getWindow().superDispatchTouchEvent(event);
                }
            }
            return handled;
        } finally {
            mReplayingTouch = false;
        }
    }

    /**
     * Tap to pause style: pausing brings up the controls (their centre button then shows ▶);
     * resuming hides them and flashes the play icon, like the Shorts player.
     */
    void togglePlaybackFromTap() {
        boolean play = !getPlayWhenReady();
        setPlayWhenReady(play);
        if (play) {
            mForceHideControls = true;
            hideControlsOverlay(true);
            mForceHideControls = false;
            showShortsPlayPauseIcon(true);
        } else {
            showControlsOverlay(true);
        }
    }

    /** Tap to pause style: a double tap seeks back (left half) or forward (right half). */
    private void seekFromDoubleTap(MotionEvent e) {
        View playerView = getView();
        if (playerView == null) return;
        int[] loc = new int[2];
        playerView.getLocationInWindow(loc);
        long step = PlayerData.instance(getContext()).getSeekIncrementMs();
        long target = e.getX() < loc[0] + playerView.getWidth() / 2f
                ? Math.max(0, getPositionMs() - step)
                : Math.min(getDurationMs(), getPositionMs() + step);
        setPositionMs(target);
        // Show the seek bar briefly so the jump is visible; it auto-hides while playing.
        tickle();
    }

    /**
     * Controls showing (non-Shorts): everything is dispatched normally so the Leanback buttons, seek
     * bar and suggestion cards keep working, except a quick tap that started on empty video. That
     * tap hides the controls, as phone players do. Leanback on its own never hides on a tap: the
     * touch lands on the transparent overlay grid, and the double-tap adapter is off while the
     * overlay shows.
     */
    private boolean mOverlaySwipeExitCandidate;

    private boolean handleOverlayShownTouch(MotionEvent event, View playerView) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mOverlayTapCandidate = event.getY() <= viewBottomInWindow(playerView)
                        && !hitsPlayerControl(requireActivity().getWindow().getDecorView(),
                                event.getX(), event.getY(),
                                playerView.getWidth() * playerView.getHeight() / 2);
                mOverlaySwipeExitCandidate = mOverlayTapCandidate && mLayoutState == 0 && !isInPipMode();
                mSwipeRawStartX = event.getX();
                mSwipeRawStartY = event.getY();
                mTouchDownTime = android.os.SystemClock.uptimeMillis();
                return false;

            case MotionEvent.ACTION_MOVE: {
                float dx = event.getX() - mSwipeRawStartX;
                float dy = event.getY() - mSwipeRawStartY;
                if (mOverlayTapCandidate
                        && (Math.abs(dx) > mDragThresholdPx || Math.abs(dy) > mDragThresholdPx)) {
                    mOverlayTapCandidate = false; // a drag (e.g. scrolling the rows), not a tap
                }
                if (mOverlaySwipeExitCandidate && dy > mDragThresholdPx && dy > Math.abs(dx) * 1.4f) {
                    float density = getResources().getDisplayMetrics().density;
                    float pull = KakashiMotion.applyRubberBand(dy - mDragThresholdPx, 56f * density);
                    float scale = 1f - 0.05f * Math.min(1f, pull / (56f * density));
                    playerView.animate().cancel();
                    playerView.setScaleX(scale);
                    playerView.setScaleY(scale);
                    return true;
                }
                return false;
            }

            case MotionEvent.ACTION_UP: {
                float dx = event.getX() - mSwipeRawStartX;
                float dy = event.getY() - mSwipeRawStartY;
                boolean exitCandidate = mOverlaySwipeExitCandidate;
                mOverlaySwipeExitCandidate = false;
                boolean tap = mOverlayTapCandidate
                        && (event.getEventTime() - event.getDownTime()) < 350L
                        && Math.hypot(dx, dy) < mDragThresholdPx;
                mOverlayTapCandidate = false;
                if (playerView.getScaleX() != 1f) {
                    playerView.animate().scaleX(1f).scaleY(1f).setDuration(170)
                            .setInterpolator(KakashiMotion.SMOOTH_DECEL).start();
                }
                float exitMinDy = 52f * getResources().getDisplayMetrics().density;
                if (exitCandidate && dy > exitMinDy && dy > Math.abs(dx) * 1.4f
                        && getActivity() instanceof MobilePlaybackActivity) {
                    dispatchCancelToTree(event);
                    KakashiMotion.hapticTick(playerView);
                    ((MobilePlaybackActivity) getActivity()).toggleFullscreen();
                    return true;
                }
                if (!tap) return false;
                // Consume the UP (so no double-tap/tickle logic sees a stray UP and re-shows the
                // controls), but cancel the gesture in the view tree to clear any pressed state.
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                requireActivity().getWindow().superDispatchTouchEvent(cancel);
                cancel.recycle();
                if (mStyle.tapTogglesPlayback()) {
                    togglePlaybackFromTap(); // Tap to pause style: toggle instead of hiding
                } else {
                    hideControlsOverlay(true);
                }
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                mOverlayTapCandidate = false;
                mOverlaySwipeExitCandidate = false;
                if (playerView.getScaleX() != 1f) {
                    playerView.animate().scaleX(1f).scaleY(1f).setDuration(150)
                            .setInterpolator(KakashiMotion.SMOOTH_DECEL).start();
                }
                return false;
        }
        return false;
    }

    /**
     * Whether a visible player control sits under the raw point: a clickable view or a focusable
     * leaf (the Leanback action buttons, seek bar, suggestion cards and the back button). Views at
     * least {@code containerArea} in size are treated as containers, not controls, so a
     * full-screen clickable host can't swallow every tap.
     */
    private boolean hitsPlayerControl(View v, float winX, float winY, int containerArea) {
        if (v.getVisibility() != View.VISIBLE || v.getAlpha() == 0f
                || !viewContainsInWindow(v, winX, winY)) {
            return false;
        }
        boolean isGroup = v instanceof ViewGroup;
        boolean interactive = v.isClickable() || v.isLongClickable() || (!isGroup && v.isFocusable());
        if (interactive && v.getWidth() * v.getHeight() < containerArea) {
            return true;
        }
        if (isGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hitsPlayerControl(group.getChildAt(i), winX, winY, containerArea)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean handleShortsTouchEvent(MotionEvent event) {
        // Profile sheet open: supports interactive swipe-down-to-dismiss + tap outside.
        if (mShortsProfileSheet != null && mShortsProfileSheet.getVisibility() == View.VISIBLE) {
            boolean inside = viewContainsInWindow(mShortsProfileSheet, event.getX(), event.getY());
            if (inside || (mProfileSheetDrag != null && mProfileSheetDrag.isDragging())) {
                if (mProfileSheetDrag != null && mProfileSheetDrag.onTouchEvent(event, true)) {
                    return true;
                }
                return false; // let row clicks fire normally
            }
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                closeShortsProfileSheet();
            }
            return true;
        }

        // Same treatment for the "Save to playlist" panel.
        if (mShortsPlaylistSheet != null && mShortsPlaylistSheet.getVisibility() == View.VISIBLE) {
            boolean inside = viewContainsInWindow(mShortsPlaylistSheet, event.getX(), event.getY());
            if (inside || (mPlaylistSheetDrag != null && mPlaylistSheetDrag.isDragging())) {
                boolean onHeader = mShortsPlaylistScroll == null
                        || !viewContainsInWindow(mShortsPlaylistScroll, event.getX(), event.getY());
                if (mPlaylistSheetDrag != null && mPlaylistSheetDrag.onTouchEvent(event, onHeader)) {
                    return true;
                }
                return false; // let checkboxes / scroll view handle it
            }
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                closeShortsPlaylistSheet();
            }
            return true;
        }

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (mShortsVelocity != null) {
                    mShortsVelocity.recycle();
                }
                mShortsVelocity = VelocityTracker.obtain();
                addWindowVelocity(mShortsVelocity, event);
                mSwipeRawStartY = event.getY();
                mSwipeRawStartX = event.getX();
                mTouchDownTime = android.os.SystemClock.uptimeMillis();
                mShortsSwipeDragging = false;
                return false; // let DOWN propagate so button OnClickListeners still work

            case MotionEvent.ACTION_MOVE: {
                if (mShortsVelocity != null) {
                    addWindowVelocity(mShortsVelocity, event);
                }
                float rawDy = event.getY() - mSwipeRawStartY;
                float rawDx = event.getX() - mSwipeRawStartX;
                if (!mShortsSwipeDragging
                        && Math.abs(rawDy) > mDragThresholdPx
                        && Math.abs(rawDy) > Math.abs(rawDx) * 1.1f) {
                    mShortsSwipeDragging = true;
                    mShortsDragOriginY = event.getY(); // zero-jump drag origin!
                    dispatchCancelToTree(event);
                    mChromeHandler.removeCallbacks(mPendingShortsTap);
                    mChromeHandler.removeCallbacks(mHideShortsChr);
                    setShortsChrome(false);
                    mAwaitingShortsFrame = false;
                    mChromeHandler.removeCallbacks(mShortsFramePoll);
                    mChromeHandler.removeCallbacks(mShortsFrameTimeout);
                    prepareShortsPosters();
                }
                if (mShortsSwipeDragging) {
                    float dragDy = event.getY() - mShortsDragOriginY;
                    int screenH = Math.max(shortsPageHeight(), 1);
                    float visualDy = dragDy;
                    // Smooth rubber-band resistance at first/last Short boundaries.
                    if ((dragDy > 0f && !mShortsHasPrev) || (dragDy < 0f && !mShortsHasNext)) {
                        visualDy = KakashiMotion.applyRubberBand(dragDy, screenH * 0.22f);
                    }
                    setShortsPageTranslation(visualDy);
                    return true;
                }
                return false;
            }

            case MotionEvent.ACTION_UP: {
                float vy = 0f;
                if (mShortsVelocity != null) {
                    addWindowVelocity(mShortsVelocity, event);
                    mShortsVelocity.computeCurrentVelocity(1000);
                    vy = mShortsVelocity.getYVelocity();
                    mShortsVelocity.recycle();
                    mShortsVelocity = null;
                }
                if (mShortsSwipeDragging) {
                    mShortsSwipeDragging = false;
                    onShortsSwipeReleased(event.getY() - mShortsDragOriginY, vy);
                    return true;
                }
                float dY = Math.abs(event.getY() - mSwipeRawStartY);
                float dX = Math.abs(event.getX() - mSwipeRawStartX);
                long dur = android.os.SystemClock.uptimeMillis() - mTouchDownTime;
                if (dY < mDragThresholdPx && dX < mDragThresholdPx && dur < 350) {
                    if (touchHitsButton(event.getX(), event.getY())) {
                        return false; // let normal dispatch fire the button's onClick
                    }
                    onShortsTapUp(event.getX(), event.getY());
                    return true;
                }
                return false;
            }

            case MotionEvent.ACTION_CANCEL:
                if (mShortsVelocity != null) {
                    mShortsVelocity.recycle();
                    mShortsVelocity = null;
                }
                if (mShortsSwipeDragging) {
                    mShortsSwipeDragging = false;
                    animateShortsPageTo(0, 0f, this::hideShortsPosters);
                }
                return false;
        }
        return false;
    }

    private boolean touchHitsButton(float winX, float winY) {
        return viewContainsInWindow(mShortsActionRail, winX, winY)
            || viewContainsInWindow(mShortsBackBtn, winX, winY)
            || viewContainsInWindow(mShortsNavBar, winX, winY)
            || (mShortsProfileSheet != null
                && mShortsProfileSheet.getVisibility() == View.VISIBLE
                && viewContainsInWindow(mShortsProfileSheet, winX, winY))
            || (mShortsPlaylistSheet != null
                && mShortsPlaylistSheet.getVisibility() == View.VISIBLE
                && viewContainsInWindow(mShortsPlaylistSheet, winX, winY));
    }

    /** Hit-tests using unscaled DecorView window coordinates so scaled freeform windows match. */
    private boolean viewContainsInWindow(View v, float winX, float winY) {
        if (v == null || v.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        return com.liskovsoft.smartyoutubetv2.mobile.ui.base.FreeformTouchPolicy.containsPoint(
                loc[0], loc[1], v.getWidth(), v.getHeight(), winX, winY);
    }

    private int viewBottomInWindow(View v) {
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        return loc[1] + v.getHeight();
    }

    /** Re-evaluate and apply strip vs full-screen layout. Safe to call at any time. */
    public void applyMobileLayout() {
        if (!initPanelViews()) {
            return;
        }

        boolean portrait = isPortraitOrientation();
        Video video = currentVideo();
        boolean isShorts = video != null && video.isShorts;
        boolean inPip = isInPipMode();

        // Strip mode now also covers Shorts: the player becomes a top-aligned aspect-ratio strip
        // instead of a vertically-centered full-screen surface. Regular videos get a 16:9 strip with
        // the up-next panel below; a Short gets a 9:16 strip with the Shorts info bar + action rail.
        boolean prevUprightFs = mUprightFullscreen;
        mUprightFullscreen = VerticalFullscreenPolicy.stillValid(mUprightFullscreen, portrait, isShorts,
                isVideoVertical());
        if (prevUprightFs && !mUprightFullscreen && getActivity() instanceof MobilePlaybackActivity) {
            ((MobilePlaybackActivity) getActivity()).reapplyFullscreen();
        }
        boolean strip = portrait && !inPip && video != null && !mUprightFullscreen;
        boolean showPanel = strip && !isShorts;
        String ratio = isShorts ? "H,9:16" : "H,16:9";

        syncCompactControls(strip);

        applyOverlayDecorVisibility(strip);

        // Before the unchanged-state early return: PIP entry/exit and a style change don't change
        // the layout state but do change whether the modern controls belong on screen.
        applyCutoutPadding();
        if (mModernChrome != null) {
            mModernChrome.applyOrientation(!portrait);
            mModernChrome.sync();
        }
        updateExitFullscreenButton();
        applyLiveChatLayout(showPanel, strip, inPip, video != null);

        // Keyed on the 3-value state (not just the boolean) so a regular<->Shorts switch — both of
        // which are "strip" — still re-applies the new dimension ratio.
        int layoutState = !strip ? 0 : (isShorts ? 2 : 1);
        // A pinch / fill zoom (#85) belongs to fullscreen only; PIP and portrait strips show the full frame.
        if (layoutState != 0 || inPip) {
            resetPinchZoom();
            if (mFillScreen || getResizeMode() != com.google.android.exoplayer2.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT) {
                mFillScreen = false;
                applyFillResizeMode(true);
            }
        }
        // #30: on a portrait screen wider than ~10:16 (tablets, foldables) a full-width 9:16 strip
        // is taller than the screen and the Short gets cropped. Fit it instead: size the strip from
        // the height above the info bar + nav bar and centre it (pillarbox).
        boolean shortsFit = layoutState == 2 && isWidePortrait();
        if (layoutState == mLayoutState && shortsFit == mShortsFit) {
            return;
        }
        mLayoutState = layoutState;
        mShortsFit = shortsFit;
        updateExitFullscreenButton();
        mStripMode = strip;

        // Hide auto-hide chrome and dismiss any open sheet immediately on any layout change.
        if (mHoldSpeed != null) {
            mHoldSpeed.release();
        }
        mChromeHandler.removeCallbacks(mHideShortsChr);
        setShortsChrome(false);
        closeShortsProfileSheet();
        closeShortsPlaylistSheet();
        // Reset any in-progress swipe animation / pending frame wait.
        mAwaitingShortsFrame = false;
        mChromeHandler.removeCallbacks(mShortsFramePoll);
        mChromeHandler.removeCallbacks(mShortsFrameTimeout);
        setShortsPageTranslation(0);
        hideShortsPosters();

        // Show/hide the Shorts info bar vs. the regular panel.
        if (mShortsInfoBar != null) {
            mShortsInfoBar.setVisibility(isShorts && strip ? View.VISIBLE : View.GONE);
        }
        if (mShortsNavBar != null) {
            mShortsNavBar.setVisibility(strip ? View.VISIBLE : View.GONE);
        }

        // Leanback suggestion rows: removed while in the strip (they draw inside the small video
        // area and stay clickable underneath it), replayed from the cache on return to full-screen.
        // The Modern styles never show them: their landscape controls have More videos instead,
        // and with the Leanback control row hidden, focus would drop onto the rows and scroll them
        // into view behind the controls (#46).
        if (strip || mStyle.isModern()) {
            super.clearSuggestions();
        } else {
            for (VideoGroup group : mSuggestionGroups) {
                super.updateSuggestions(group);
            }
        }

        ConstraintSet set = new ConstraintSet();
        set.clone(mRoot);
        if (shortsFit) {
            // Height runs down to the nav bar, less room for the info bar; width follows from 9:16
            // and the start/end constraints centre it.
            int infoBarReserve = (int) (SHORTS_INFO_BAR_RESERVE_DP * getResources().getDisplayMetrics().density);
            set.connect(R.id.playback_controls_fragment, ConstraintSet.BOTTOM,
                    R.id.mobile_shorts_nav_bar, ConstraintSet.TOP, infoBarReserve);
            set.setDimensionRatio(R.id.playback_controls_fragment, "W,9:16");
        } else if (layoutState == 2) {
            // Shorts: the player view fills down to the nav bar (seek bar just above it); the info
            // bar floats above that bar instead of hanging off the video's bottom edge.
            set.connect(R.id.playback_controls_fragment, ConstraintSet.BOTTOM,
                    R.id.mobile_shorts_nav_bar, ConstraintSet.TOP);
            set.setDimensionRatio(R.id.playback_controls_fragment, null);
        } else if (strip) {
            set.clear(R.id.playback_controls_fragment, ConstraintSet.BOTTOM);
            set.setDimensionRatio(R.id.playback_controls_fragment, ratio);
        }
        if (layoutState == 2 && !shortsFit) {
            int barClearance = (int) (SHORTS_SEEK_BAR_CLEARANCE_DP * getResources().getDisplayMetrics().density);
            set.clear(R.id.mobile_shorts_info_bar, ConstraintSet.TOP);
            set.constrainHeight(R.id.mobile_shorts_info_bar, ConstraintSet.WRAP_CONTENT);
            set.connect(R.id.mobile_shorts_info_bar, ConstraintSet.BOTTOM,
                    R.id.mobile_shorts_nav_bar, ConstraintSet.TOP, barClearance);
        } else {
            set.connect(R.id.mobile_shorts_info_bar, ConstraintSet.TOP,
                    R.id.playback_controls_fragment, ConstraintSet.BOTTOM);
            set.constrainHeight(R.id.mobile_shorts_info_bar, 0);
            set.connect(R.id.mobile_shorts_info_bar, ConstraintSet.BOTTOM,
                    R.id.mobile_shorts_nav_bar, ConstraintSet.TOP, 0);
        }
        if (strip) {
            if (showPanel) {
                set.connect(R.id.mobile_below_video_panel, ConstraintSet.BOTTOM,
                        R.id.mobile_shorts_nav_bar, ConstraintSet.TOP);
            }
            set.setVisibility(R.id.mobile_below_video_panel, showPanel ? View.VISIBLE : View.GONE);
            set.setVisibility(R.id.mobile_shorts_info_bar, isShorts ? View.VISIBLE : View.GONE);
            set.setVisibility(R.id.mobile_shorts_nav_bar, View.VISIBLE);
        } else {
            set.connect(R.id.playback_controls_fragment, ConstraintSet.BOTTOM,
                    ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM);
            set.setDimensionRatio(R.id.playback_controls_fragment, null);
            set.setVisibility(R.id.mobile_below_video_panel, View.GONE);
            set.setVisibility(R.id.mobile_shorts_info_bar, View.GONE);
            set.setVisibility(R.id.mobile_shorts_nav_bar, View.GONE);
        }
        set.applyTo(mRoot);
        applyCutoutPadding();
        if (mModernChrome != null) {
            mModernChrome.applyOrientation(!portrait);
            mModernChrome.sync();
        }
        syncSurfaceLayout();

        // Non-Shorts: make sure the Leanback control row is visible (a prior Shorts auto-hide
        // may have left it INVISIBLE). In Shorts, setShortsChrome owns the control row.
        if (layoutState != 2) setShortsControlsVisible(!mStyle.isModern());

        // Modern player chrome draws its own smooth full-bleed top/bottom cinema gradients; kill
        // Leanback's flat BG_LIGHT dim scrim in Modern & Shorts so there's never a grey seam.
        setBackgroundType((layoutState == 2 || mStyle.isModern()) ? BG_NONE : BG_LIGHT);

        if (layoutState == 2) {
            // The overlay was hidden by onStart()/createPlayerGlue() before mLayoutState reached
            // 2. Bring it to its rest position once (and lazy-inflate the rows); the guard in
            // hideControlsOverlay then keeps it shown for the whole Shorts session. From here the
            // seek bar is shown/hidden by setShortsChrome (direct view visibility), never via
            // Leanback's translate animation — which was leaving it stuck near the top.
            showControlsOverlay(false);
            revealShortsChrome();
        }
    }

    @Override
    public void showControlsOverlay(boolean runAnimation) {
        super.showControlsOverlay(runAnimation);
        // The overlay row views are created lazily on the first reveal — re-apply here so the
        // strip tweaks land no matter when the views appear.
        applyOverlayDecorVisibility(mStripMode);
        // Non-Shorts: ensure the control row is visible after the lazy inflate. In Shorts the
        // control row (transport buttons + seek bar + time) is owned by setShortsChrome.
        // Modern styles hide the Leanback row and draw their own controls instead (#46).
        if (mLayoutState != 2) setShortsControlsVisible(!mStyle.isModern());
        updateExitFullscreenButton();
        // Back button follows the player controls on all non-Shorts pages (Modern has its own).
        if (mShortsBackBtn != null && mLayoutState != 2) {
            mShortsBackBtn.setVisibility(mStyle.isModern() ? View.INVISIBLE : View.VISIBLE);
        }
        if (mModernChrome != null) mModernChrome.sync();
    }

    @Override
    public void hideControlsOverlay(boolean runAnimation) {
        // In Shorts the Leanback overlay stays shown for the whole session: its only visible
        // part is the seek bar, which we show/hide directly via setShortsChrome. Blocking the
        // Leanback hide here (used by e.g. PlayerUIController's auto-hide) avoids the translate
        // animation that left the seek bar stuck near the top of the screen.
        if (mLayoutState == 2) return;
        // Tap to pause style (#46): while paused the controls stay up (it's how you reach them), so
        // hold off auto-hides until playback resumes. Our own resume path forces the hide.
        if (mStyle.tapTogglesPlayback() && !mForceHideControls
                && !getPlayWhenReady() && !isInPipMode()) {
            return;
        }
        if (mShortsBackBtn != null) mShortsBackBtn.setVisibility(View.INVISIBLE);
        super.hideControlsOverlay(runAnimation);
        if (mModernChrome != null) mModernChrome.sync();
    }

    /** Modern controls belong on screen only over a regular video (full screen or strip), never in PIP. */
    boolean modernChromeAllowed() {
        return (mLayoutState == 0 || mLayoutState == 1) && !isInPipMode();
    }

    MobilePlayerStylePrefs.Style style() {
        return mStyle;
    }

    VideoPlayerGlue glue() {
        return getPlayerGlue();
    }

    /** Returns ExoPlayer's raw in-RAM buffered position (excluding Flash disk horizon), in ms. */
    long getRamBufferedPositionMs() {
        if (!isEngineInitialized()) {
            return 0L;
        }
        VideoPlayerGlue glue = getPlayerGlue();
        return glue != null ? Math.max(0L, glue.getBufferedPosition()) : 0L;
    }

    /** Returns combined preloaded/buffered timeline position (RAM + Flash disk) in ms, clamped to [0..duration]. */
    public long getBufferedPositionMs() {
        if (!isEngineInitialized()) {
            return 0L;
        }
        VideoPlayerGlue glue = getPlayerGlue();
        if (glue == null) {
            return 0L;
        }
        long buffered = glue.getBufferedPosition();
        long duration = getDurationMs();
        long posMs = Math.max(0L, getPositionMs());
        long combined = SingleVideoDiskCache.getDiskBufferedPositionMs(posMs, Math.max(0L, buffered), duration);
        if (combined <= 0L) {
            return 0L;
        }
        if (duration > 0L && combined > duration) {
            return duration;
        }
        return combined;
    }

    UpNextRowAdapter upNextAdapter() {
        return mUpNextAdapter;
    }

    /** The current video's chapters (each a Video with startTimeMs), in order; empty if none. */
    List<Video> chapters() {
        for (int i = mSuggestionGroups.size() - 1; i >= 0; i--) {
            VideoGroup group = mSuggestionGroups.get(i);
            if (group.isChapters()) {
                return group.getVideos();
            }
        }
        return java.util.Collections.emptyList();
    }

    @Override
    public void setSeekBarSegments(List<SeekBarSegment> segments) {
        super.setSeekBarSegments(segments);
        // The Modern seek bar mirrors the Leanback one (SponsorBlock + chapter marks).
        if (mModernChrome != null) mModernChrome.setSeekBarSegments(segments);
    }

    @Override
    public void loadStoryboard() {
        // Modern style uses mModernChrome's StoryboardManager exclusively; skip duplicate TV manager.
        if (mStyle.isModern() && mModernChrome != null) {
            mModernChrome.loadStoryboard(getVideo(), getDurationMs());
            return;
        }
        super.loadStoryboard();
        if (mModernChrome != null) mModernChrome.loadStoryboard(getVideo(), getDurationMs());
    }

    RecyclerView upNextList() {
        return mUpNextList;
    }

    boolean isScreenLocked() {
        return mModernChrome != null && mModernChrome.isScreenLocked();
    }

    void revealLockedUnlockPill() {
        if (mModernChrome != null) {
            mModernChrome.revealUnlockPill();
        }
    }

    boolean isModernSheetOpen() {
        return mModernChrome != null && mModernChrome.isSheetOpen();
    }

    /** Back: closes the modern settings / More videos sheet if it's open. */
    boolean closeModernSheet() {
        return mModernChrome != null && mModernChrome.closeSheet();
    }

    /** Back: closes the portrait/Shorts You or Save-to-playlist sheet if open. */
    boolean closeOpenPortraitSheets() {
        boolean closed = false;
        if (mShortsProfileSheet != null && mShortsProfileSheet.getVisibility() == View.VISIBLE) {
            closeShortsProfileSheet();
            closed = true;
        }
        if (mShortsPlaylistSheet != null && mShortsPlaylistSheet.getVisibility() == View.VISIBLE) {
            closeShortsPlaylistSheet();
            closed = true;
        }
        return closed;
    }

    /**
     * Notched phones (#47): the player runs full screen into the cutout area. That's fine for a
     * centred camera hole, but a corner notch or MIUI's blacked-out notch strip covers the back
     * button and the top of the video. Track the bands to avoid as the insets change.
     */
    // System bar & display cutout insets (for portrait clearance & symmetric landscape bar padding).
    private Insets mSystemBarInsets = Insets.NONE;
    private Insets mSystemBarInsetsIgnoringVis = Insets.NONE;
    private Insets mSafeCutoutInsets = Insets.NONE;

    private void updateInsetsFrom(Activity activity, WindowInsetsCompat insets) {
        if (insets == null) return;
        if (activity != null) {
            mCutoutBands = CutoutGuard.bands(activity, insets);
        }
        mSystemBarInsets = insets.getInsets(WindowInsetsCompat.Type.systemBars());
        mSystemBarInsetsIgnoringVis = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars());
        DisplayCutoutCompat cutout = insets.getDisplayCutout();
        mSafeCutoutInsets = cutout != null
                ? Insets.of(
                        cutout.getSafeInsetLeft(), cutout.getSafeInsetTop(),
                        cutout.getSafeInsetRight(), cutout.getSafeInsetBottom())
                : Insets.NONE;
    }

    private void initCutoutGuard(Activity activity) {
        ViewCompat.setOnApplyWindowInsetsListener(mRoot, (v, insets) -> {
            updateInsetsFrom(activity, insets);
            v.post(this::applyCutoutPadding);
            return insets; // pass through untouched: the player's own views lay out as before
        });
        ViewCompat.requestApplyInsets(mRoot);
    }

    /**
     * Portrait (regular video strip & Shorts): keep clear of visible phone status/navigation bars
     * and cutout bands. Landscape / upright fullscreen: full edge-to-edge (0 root & fragment padding).
     */
    private void applyCutoutPadding() {
        if (mRoot == null || !isAdded()) return;
        // Never allow any leftover fitsSystemWindows padding on the Leanback playback root itself.
        View playerView = getView();
        if (playerView != null && (playerView.getPaddingLeft() != 0 || playerView.getPaddingTop() != 0
                || playerView.getPaddingRight() != 0 || playerView.getPaddingBottom() != 0)) {
            playerView.setPadding(0, 0, 0, 0);
        }
        // Pull fresh root insets synchronously when available so orientation changes never read
        // stale cutout/bar measurements from the previous orientation.
        WindowInsetsCompat liveInsets = ViewCompat.getRootWindowInsets(mRoot);
        if (liveInsets != null) {
            updateInsetsFrom(getActivity(), liveInsets);
        }

        boolean multiWindow = com.liskovsoft.smartyoutubetv2.mobile.ui.base.WindowMetricsSync
                .isInMultiWindow(getActivity());
        boolean portrait = isPortraitOrientation();
        boolean fullscreen = !portrait || mUprightFullscreen || isInPipMode();
        boolean edgeToEdgeDecor = VERSION.SDK_INT >= 30 && !multiWindow;
        Insets sysBars = edgeToEdgeDecor ? mSystemBarInsetsIgnoringVis : mSystemBarInsets;

        int[] loc = new int[2];
        mRoot.getLocationInWindow(loc);
        View decor = getActivity() != null ? getActivity().getWindow().getDecorView() : null;
        int decorH = decor != null ? decor.getHeight() : 0;
        int topCutout = multiWindow ? 0 : Math.max(mCutoutBands.top, mSafeCutoutInsets.top);

        int[] pad = PlayerRotationPolicy.resolveRootPadding(
                fullscreen, edgeToEdgeDecor,
                sysBars.left, sysBars.top, sysBars.right, sysBars.bottom,
                topCutout, loc[1], mRoot.getHeight(), decorH);
        if (mRoot.getPaddingLeft() != pad[0] || mRoot.getPaddingTop() != pad[1]
                || mRoot.getPaddingRight() != pad[2] || mRoot.getPaddingBottom() != pad[3]) {
            mRoot.setPadding(pad[0], pad[1], pad[2], pad[3]);
        }

        if (mModernChrome != null) {
            if (multiWindow) {
                mModernChrome.setCutoutBands(Insets.NONE);
            } else {
                Insets rawCutout = Insets.max(mCutoutBands, mSafeCutoutInsets);
                int[] safe = PlayerRotationPolicy.sanitizeCutoutForOrientation(
                        !portrait, mRoot.getWidth(), mRoot.getHeight(),
                        rawCutout.left, rawCutout.top, rawCutout.right, rawCutout.bottom);
                mModernChrome.setCutoutBands(Insets.of(safe[0], safe[1], safe[2], safe[3]));
            }
        }
    }

    /** Tap to pause: single tap plays/pauses, double tap seeks (see interceptPlayerTouch). */
    private void initTapDetector(Activity activity) {
        mTapDetector = new GestureDetector(activity, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                togglePlaybackFromTap();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                seekFromDoubleTap(e);
                return true;
            }
        });
    }

    @Override
    protected void setBackgroundResource(int resId) {
        // Modern chrome & Shorts draw their own seamless scrims — skip Leanback's flat dim overlay.
        if (mLayoutState == 2 || mStyle.isModern()) return;
        super.setBackgroundResource(resId);
    }

    /**
     * Toggle the Leanback control row. In Shorts this is driven by setShortsChrome so the seek bar
     * auto-hides together with the action rail; toggling the row's view visibility directly avoids
     * Leanback's translate animation (which left the seek bar stuck near the top). INVISIBLE, not
     * GONE, keeps the row's layout slot so nothing reflows when it comes back.
     * <p>
     * Shorts show only the seek bar from this row (#50): the button rows and time readout are
     * hidden — play/pause is a tap on the video and the rest lives on the action rail. They come
     * back as soon as the layout leaves Shorts. INVISIBLE, not GONE: a shorter row makes the
     * Leanback grid re-align it and the seek bar jumps up towards the top of the Short. Controls
     * are inflated lazily, so this is also called from showControlsOverlay() to catch the first
     * inflate.
     */
    private void setShortsControlsVisible(boolean visible) {
        if (getView() == null) return;
        View transportRow = getView().findViewById(R.id.transport_row);
        if (transportRow != null) {
            transportRow.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
        }
        applyShortsDocks();
    }

    /**
     * Classic style's exit-full-screen button at the end of the landscape control row (#47). The
     * Classic enter button lives in the portrait panel, which is hidden in landscape, so without
     * this the only way back was turning the phone (impossible with auto-rotate off). Modern has
     * its own toggle on the video.
     */
    private void updateExitFullscreenButton() {
        View root = getView();
        if (root == null) return;
        View button = root.findViewById(R.id.mobile_exit_fullscreen);
        if (button == null) return;
        // Landscape from the window's own size: mLayoutState starts at 0 before the first layout,
        // and the resources' orientation can lag behind a rotation (see PR #76).
        View decor = getActivity() != null ? getActivity().getWindow().getDecorView() : null;
        boolean landscape = (decor != null && decor.getWidth() > decor.getHeight()) || mUprightFullscreen;
        int visibility = landscape && mLayoutState == 0 && !mStyle.isModern() && !isInPipMode()
                ? View.VISIBLE : View.GONE;
        if (button.getVisibility() != visibility) button.setVisibility(visibility);
        if (!button.hasOnClickListeners()) {
            button.setOnClickListener(v -> {
                if (getActivity() instanceof MobilePlaybackActivity) {
                    ((MobilePlaybackActivity) getActivity()).toggleFullscreen();
                }
            });
        }
    }

    /**
     * Hide the Leanback button rows and time readout in Shorts, show them everywhere else. Also
     * run on every global layout (see initPanelViews): a glue rebuild (engine init on the first
     * Short, a Short→Short swipe) rebinds the row with the docks visible again, and nothing else
     * toggles the chrome until the next tap (#50).
     */
    private void applyShortsDocks() {
        if (getView() == null) return;
        int docks = mLayoutState == 2 ? View.INVISIBLE : View.VISIBLE;
        for (int id : new int[]{R.id.controls_dock, R.id.secondary_controls_dock, R.id.time_info}) {
            View dock = getView().findViewById(id);
            if (dock != null && dock.getVisibility() != docks) dock.setVisibility(docks);
        }
    }

    /**
     * Shorts (phone-width portrait): the player view runs down to the nav bar so the Leanback seek
     * bar sits right above it, like YouTube Shorts / TikTok, with the title + channel above the bar.
     * The video itself stays top-aligned in its 9:16 strip: the surface is centred in the taller
     * view, so lift it by half of the extra height. Run on every layout pass, so it follows size and
     * aspect-ratio changes. Outside Shorts (and in the tablet fit mode, where the view is already
     * strip-sized) nothing is shifted.
     */
    private void anchorSeekBarToVideo() {
        View root = getView();
        if (root == null) return;
        View video = root.findViewById(R.id.surface_root);
        if (video == null) return;
        // A pinch zoom (#85) owns the video's transform while it's zoomed in.
        if (mPinch != null && mPinch.isZoomed()) return;
        float shift = 0f;
        if (mLayoutState == 2 && !mShortsFit && root.getWidth() > 0 && root.getHeight() > 0) {
            float strip = Math.min(root.getHeight(), root.getWidth() * 16f / 9f);
            shift = (strip - root.getHeight()) / 2f;
        }
        if (video.getTranslationY() != shift) video.setTranslationY(shift);
    }

    /**
     * Smoothly fade the Shorts overlay chrome: action rail + back button + seek bar.
     */
    private void setShortsChrome(boolean visible) {
        if (visible) {
            KakashiMotion.fadeIn(mShortsActionRail, 150);
            if (mLayoutState == 2) {
                KakashiMotion.fadeIn(mShortsBackBtn, 150);
                setShortsControlsVisible(true);
            }
        } else {
            KakashiMotion.fadeOut(mShortsActionRail, View.INVISIBLE, 170);
            if (mLayoutState == 2) {
                KakashiMotion.fadeOut(mShortsBackBtn, View.INVISIBLE, 170);
                setShortsControlsVisible(false);
            }
        }
    }

    /**
     * Reveal the Shorts overlay chrome, then auto-hide after 3 seconds — but only when the player
     * UI auto-hide setting is enabled. When it's set to "Never" (timeout 0) the chrome stays put.
     * No-op outside Shorts.
     */
    private void revealShortsChrome() {
        if (mLayoutState != 2) return;
        // A Short→Short swipe rebuilds the glue with everything visible and skips applyMobileLayout
        // (same layout state), so re-hide the strip decor (title/quality/date) on every reveal.
        applyOverlayDecorVisibility(true);
        setShortsChrome(true);
        mChromeHandler.removeCallbacks(mHideShortsChr);
        if (PlayerData.instance(getContext()).getUiHideTimeoutSec() > 0) {
            mChromeHandler.postDelayed(mHideShortsChr, 3000);
        }
    }

    /**
     * A tap on the video area. The first tap waits one double-tap window: if a second tap lands in
     * it, that's a like (heart burst, never an unlike); otherwise it toggles pause as before.
     */
    private void onShortsTapUp(float x, float y) {
        long now = android.os.SystemClock.uptimeMillis();
        boolean doubleTap = now - mLastShortsTapTime <= ViewConfiguration.getDoubleTapTimeout();
        mLastShortsTapTime = now;
        mChromeHandler.removeCallbacks(mPendingShortsTap);
        if (!doubleTap) {
            mChromeHandler.postDelayed(mPendingShortsTap, ViewConfiguration.getDoubleTapTimeout());
            return;
        }
        if (getButtonState(R.id.action_thumbs_up) != PlayerUI.BUTTON_ON) {
            PlaybackPresenter.instance(getContext())
                    .onButtonClicked(R.id.action_thumbs_up, PlayerUI.BUTTON_OFF);
        }
        showShortsHeart(x, y);
    }

    /** Heart burst at the tap point (window coordinates). */
    private void showShortsHeart(float winX, float winY) {
        if (mRoot == null) return;
        int[] loc = new int[2];
        mRoot.getLocationInWindow(loc);
        float x = winX - loc[0];
        float y = winY - loc[1];
        int size = (int) (96 * getResources().getDisplayMetrics().density);
        ImageView heart = new ImageView(requireContext());
        heart.setId(View.generateViewId());
        heart.setImageResource(R.drawable.ic_shorts_heart);
        heart.setColorFilter(0xFFE63946); // Kakashi Sharingan crimson burst
        heart.setLayoutParams(new ViewGroup.LayoutParams(size, size));
        heart.setX(x - size / 2f);
        heart.setY(y - size / 2f);
        heart.setScaleX(0.35f);
        heart.setScaleY(0.35f);
        heart.setAlpha(1f);
        if (VERSION.SDK_INT >= 21) {
            heart.setElevation(64f);
        }
        KakashiMotion.hapticTick(mRoot);
        mRoot.addView(heart);
        heart.animate().scaleX(1.25f).scaleY(1.25f).setDuration(210)
                .setInterpolator(KakashiMotion.SOFT_SPRING)
                .withEndAction(() -> {
                    if (!isAdded() || mRoot == null) {
                        android.view.ViewParent p = heart.getParent();
                        if (p instanceof ViewGroup) {
                            ((ViewGroup) p).removeView(heart);
                        }
                        return;
                    }
                    heart.animate().alpha(0f).scaleX(1.5f).scaleY(1.5f)
                            .setStartDelay(120).setDuration(240)
                            .setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN)
                            .withEndAction(() -> {
                                android.view.ViewParent p = heart.getParent();
                                if (p instanceof ViewGroup) {
                                    ((ViewGroup) p).removeView(heart);
                                }
                            }).start();
                })
                .start();
    }

    /** Tap on the video area: toggle play/pause and flash the indicator icon. */
    private void onShortsTap() {
        boolean wasPlaying = isPlaying();
        // setPlayWhenReady drives the ExoPlayer engine directly (same path the landscape
        // transport play/pause button uses) — onPlayClicked/onPauseClicked only notify
        // listeners and don't actually toggle the engine.
        setPlayWhenReady(!wasPlaying);
        showShortsPlayPauseIcon(!wasPlaying);
    }

    /** Flash the play/pause indicator icon briefly, then fade it out. */
    private void showShortsPlayPauseIcon(boolean isPlay) {
        if (mShortsPlayPauseBtn == null) return;
        mShortsPlayPauseBtn.setImageResource(
                isPlay ? R.drawable.ic_shorts_play : R.drawable.ic_shorts_pause);
        mShortsPlayPauseBtn.setAlpha(1f);
        mShortsPlayPauseBtn.setVisibility(View.VISIBLE);
        mShortsPlayPauseBtn.animate().cancel();
        mShortsPlayPauseBtn.animate()
                .alpha(0f).setDuration(600).setStartDelay(600)
                .withEndAction(() -> {
                    mShortsPlayPauseBtn.setVisibility(View.INVISIBLE);
                    mShortsPlayPauseBtn.setAlpha(1f);
                }).start();
    }

    /** Navigate smoothly to a Home/browse tab without triggering an immediate Home reload mid-glide. */
    private void navigateToSection(int sectionType) {
        Activity activity = getActivity();
        if (activity instanceof MobilePlaybackActivity) {
            ((MobilePlaybackActivity) activity).minimiseToHomeSection(sectionType);
        } else if (activity != null) {
            BrowsePresenter.instance(getContext()).selectSection(sectionType);
            activity.onBackPressed();
        }
    }

    /** Slide the "You" profile sheet up from the bottom. */
    private void openShortsProfileSheet() {
        if (mShortsProfileSheet == null || mShortsProfileScrim == null) return;
        if (mShortsProfileSheet.getVisibility() == View.VISIBLE) return;

        // Populate account header.
        try {
            Account account = YouTubeServiceManager.instance().getSignInService().getSelectedAccount();
            TextView nameView = mShortsProfileSheet.findViewById(R.id.profile_name);
            TextView emailView = mShortsProfileSheet.findViewById(R.id.profile_email);
            ImageView avatarView = mShortsProfileSheet.findViewById(R.id.profile_avatar);
            if (account != null) {
                if (nameView != null)
                    nameView.setText(account.getName() != null ? account.getName() : nameView.getContext().getString(R.string.mobile_account_default));
                if (emailView != null)
                    emailView.setText(account.getEmail() != null ? account.getEmail() : "");
                if (avatarView != null && account.getAvatarImageUrl() != null) {
                    int px = Math.round(48f * getResources().getDisplayMetrics().density);
                    Glide.with(this).load(account.getAvatarImageUrl())
                            .override(px, px).dontAnimate().circleCrop().into(avatarView);
                }
            }
        } catch (Exception ignored) {}

        mShortsProfileScrim.setAlpha(0f);
        mShortsProfileScrim.setVisibility(View.VISIBLE);
        mShortsProfileScrim.animate().alpha(1f).setDuration(200).start();

        mShortsProfileSheet.setVisibility(View.VISIBLE);
        mShortsProfileSheet.post(() -> {
            int h = mShortsProfileSheet.getHeight();
            if (h > 0) {
                mShortsProfileSheet.setTranslationY(h);
                mShortsProfileSheet.animate().translationY(0).setDuration(240)
                        .setInterpolator(KakashiMotion.SMOOTH_DECEL).start();
            }
        });
    }

    /** Slide the "You" profile sheet back down and hide it. */
    private void closeShortsProfileSheet() {
        if (mShortsProfileSheet == null || mShortsProfileScrim == null) return;
        if (mShortsProfileSheet.getVisibility() != View.VISIBLE) return;

        mShortsProfileScrim.animate().alpha(0f).setDuration(180)
                .setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN)
                .withEndAction(() -> {
                    mShortsProfileScrim.setVisibility(View.GONE);
                    mShortsProfileScrim.setAlpha(1f);
                }).start();

        int h = mShortsProfileSheet.getHeight();
        mShortsProfileSheet.animate().translationY(h > 0 ? h : 500).setDuration(200)
                .setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN)
                .withEndAction(() -> {
                    mShortsProfileSheet.setVisibility(View.GONE);
                    mShortsProfileSheet.setTranslationY(0);
                }).start();
    }

    /**
     * Slide the "Save to playlist" panel up from the bottom for the video currently on screen,
     * fetching its playlist membership. Mirrors {@link #openShortsProfileSheet()}; the row list
     * height is capped in {@link #capShortsPlaylistScrollHeight()} once the rows are populated.
     */
    private void openShortsPlaylistSheet() {
        if (mShortsPlaylistSheet == null || mShortsPlaylistScrim == null) return;
        if (mShortsPlaylistSheet.getVisibility() == View.VISIBLE) return;

        closeShortsProfileSheet();

        Video video = PlaybackPresenter.instance(getContext()).getVideo();
        if (video == null || video.videoId == null) return;

        if (mShortsPlaylistList != null) mShortsPlaylistList.removeAllViews();
        if (mShortsPlaylistEmpty != null) mShortsPlaylistEmpty.setVisibility(View.GONE);
        if (mShortsPlaylistScroll != null) {
            ViewGroup.LayoutParams params = mShortsPlaylistScroll.getLayoutParams();
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            mShortsPlaylistScroll.setLayoutParams(params);
        }

        mShortsPlaylistScrim.setAlpha(0f);
        mShortsPlaylistScrim.setVisibility(View.VISIBLE);
        mShortsPlaylistScrim.animate().alpha(1f).setDuration(200).start();

        mShortsPlaylistSheet.setVisibility(View.VISIBLE);
        mShortsPlaylistSheet.post(() -> {
            int h = mShortsPlaylistSheet.getHeight();
            if (h > 0) {
                mShortsPlaylistSheet.setTranslationY(h);
                mShortsPlaylistSheet.animate().translationY(0).setDuration(240)
                        .setInterpolator(KakashiMotion.SMOOTH_DECEL).start();
            }
        });

        mPlaylistsVideoId = video.videoId;
        RxHelper.disposeActions(mPlaylistsAction);
        MediaItemService itemService = YouTubeServiceManager.instance().getMediaItemService();
        if (itemService == null) return;

        final String fetchId = video.videoId;
        mPlaylistsAction = RxHelper.execute(
                itemService.getPlaylistsInfoObserve(fetchId),
                (List<PlaylistInfo> playlistInfos) -> {
                    if (!isAdded() || !TextUtils.equals(fetchId, mPlaylistsVideoId)) return;
                    populateShortsPlaylistRows(video, playlistInfos);
                },
                error -> {});
    }

    /** Slide the "Save to playlist" panel back down and hide it. */
    private void closeShortsPlaylistSheet() {
        if (mShortsPlaylistSheet == null || mShortsPlaylistScrim == null) return;
        if (mShortsPlaylistSheet.getVisibility() != View.VISIBLE) return;

        mShortsPlaylistScrim.animate().alpha(0f).setDuration(180)
                .setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN)
                .withEndAction(() -> {
                    mShortsPlaylistScrim.setVisibility(View.GONE);
                    mShortsPlaylistScrim.setAlpha(1f);
                }).start();

        int h = mShortsPlaylistSheet.getHeight();
        mShortsPlaylistSheet.animate().translationY(h > 0 ? h : 500).setDuration(200)
                .setInterpolator(KakashiMotion.FAST_OUT_SLOW_IN)
                .withEndAction(() -> {
                    mShortsPlaylistSheet.setVisibility(View.GONE);
                    mShortsPlaylistSheet.setTranslationY(0);
                }).start();
    }

    /** Build one checkbox row per playlist and cap the panel's height once populated. */
    private void populateShortsPlaylistRows(Video video, List<PlaylistInfo> playlistInfos) {
        if (mShortsPlaylistList == null) return;
        mShortsPlaylistList.removeAllViews();

        if (playlistInfos == null || playlistInfos.isEmpty()) {
            if (mShortsPlaylistEmpty != null) mShortsPlaylistEmpty.setVisibility(View.VISIBLE);
            return;
        }
        if (mShortsPlaylistEmpty != null) mShortsPlaylistEmpty.setVisibility(View.GONE);

        LayoutInflater inflater = LayoutInflater.from(getContext());
        for (PlaylistInfo info : playlistInfos) {
            View row = inflater.inflate(R.layout.mobile_shorts_playlist_row, mShortsPlaylistList, false);
            CheckBox checkBox = row.findViewById(R.id.playlist_row_checkbox);
            TextView title = row.findViewById(R.id.playlist_row_title);
            if (title != null) title.setText(info.getTitle());
            if (checkBox != null) checkBox.setChecked(info.isSelected());
            row.setOnClickListener(v -> {
                boolean newState = checkBox == null || !checkBox.isChecked();
                if (checkBox != null) checkBox.setChecked(newState);
                AppDialogUtil.toggleVideoInPlaylist(getContext(), video, null, info, newState);
            });
            mShortsPlaylistList.addView(row);
        }

        mShortsPlaylistSheet.post(this::capShortsPlaylistScrollHeight);
    }

    /**
     * Caps the panel to the space between the bottom of the video and the top of the nav bar, so
     * it never grows up over the video. In the regular portrait strip (state 1) the video is a
     * 16:9 box at the top, leaving a tall below-video area; in Shorts (state 2) the video fills the
     * screen, so the top boundary falls back to the screen top (the panel may overlay the video,
     * matching the "You" sheet). Once the row list would exceed the cap it scrolls internally
     * instead of pushing the panel taller.
     */
    private void capShortsPlaylistScrollHeight() {
        if (mShortsPlaylistSheet == null || mShortsPlaylistScroll == null || mShortsNavBar == null) return;

        // nav bar top and video bottom are both measured relative to the shared parent (mRoot).
        int navBarTop = mShortsNavBar.getTop();

        int topBoundary = 0; // Shorts: allow the panel up to the screen top.
        if (mLayoutState == 1) {
            View videoView = getView();
            if (videoView != null) {
                topBoundary = videoView.getBottom(); // regular portrait: keep it below the video.
            }
        }

        int availableForSheet = navBarTop - topBoundary;
        int fixedChrome = mShortsPlaylistSheet.getHeight() - mShortsPlaylistScroll.getHeight();
        int availableForScroll = availableForSheet - fixedChrome;

        ViewGroup.LayoutParams params = mShortsPlaylistScroll.getLayoutParams();
        if (availableForScroll > 0 && mShortsPlaylistScroll.getHeight() > availableForScroll) {
            params.height = availableForScroll;
        } else {
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        }
        mShortsPlaylistScroll.setLayoutParams(params);
    }

    /** Full-screen height used as the page stride and poster park distance. */
    private int shortsPageHeight() {
        if (mRoot != null && mRoot.getHeight() > 0) return mRoot.getHeight();
        return getView() != null ? getView().getHeight() : 0;
    }

    /**
     * Apply a logical drag offset {@code d} to the whole pager (null-safe):
     * the current page sits at {@code d}, the next poster one screen below at {@code screenH + d},
     * the previous poster one screen above at {@code -screenH + d}.
     */
    private void setShortsPageTranslation(float d) {
        int screenH = shortsPageHeight();
        if (mVideoPageViews != null) {
            for (View v : mVideoPageViews) {
                if (v == null) continue;
                v.animate().cancel(); // a snap must win over any in-flight commit animation
                v.setTranslationY(d);
            }
        }
        if (mShortsNextPoster != null) {
            mShortsNextPoster.animate().cancel();
            mShortsNextPoster.setTranslationY(screenH + d);
        }
        if (mShortsPrevPoster != null) {
            mShortsPrevPoster.animate().cancel();
            mShortsPrevPoster.setTranslationY(-screenH + d);
        }
    }

    /** Animate the whole pager to logical drag offset {@code d} with velocity-scaled smooth deceleration. */
    private void animateShortsPageTo(float d, float velocityY, Runnable onEnd) {
        int screenH = shortsPageHeight();
        float currentY = (mVideoPageViews != null && mVideoPageViews.length > 0 && mVideoPageViews[0] != null)
                ? mVideoPageViews[0].getTranslationY() : 0f;
        long durationMs = KakashiMotion.computeFlingDurationMs(d - currentY, velocityY, 130, 260);
        boolean firedCallback = false;
        if (mVideoPageViews != null) {
            for (View v : mVideoPageViews) {
                if (v == null) continue;
                v.animate().cancel();
                android.view.ViewPropertyAnimator anim = v.animate()
                        .translationY(d)
                        .setDuration(durationMs)
                        .setInterpolator(KakashiMotion.DECEL_QUINT);
                if (onEnd != null && !firedCallback) {
                    anim.withEndAction(onEnd);
                    firedCallback = true;
                }
                anim.start();
            }
        }
        animatePoster(mShortsNextPoster, screenH + d, durationMs);
        animatePoster(mShortsPrevPoster, -screenH + d, durationMs);
    }

    private void animatePoster(View poster, float target, long durationMs) {
        if (poster == null) return;
        poster.animate().cancel();
        poster.animate()
                .translationY(target)
                .setDuration(durationMs)
                .setInterpolator(KakashiMotion.DECEL_QUINT)
                .start();
    }

    /** Load the prev/next Short thumbnails and record boundary availability for rubber-banding. */
    private void prepareShortsPosters() {
        SuggestionsController sc =
                PlaybackPresenter.instance(getContext()).getController(SuggestionsController.class);
        Video next = sc != null ? sc.getNext() : null;
        Video prev = sc != null ? sc.getPrevious() : null;
        mShortsHasNext = next != null;
        mShortsHasPrev = prev != null;
        loadPoster(mShortsNextPoster, next);
        loadPoster(mShortsPrevPoster, prev);
    }

    private void loadPoster(ImageView poster, Video video) {
        Activity host = getActivity();
        if (poster == null || !isAdded() || host == null || host.isFinishing()
                || (VERSION.SDK_INT >= 17 && host.isDestroyed())) {
            return;
        }
        String url = video != null ? video.getCardImageUrl() : null;
        if (url != null) {
            poster.animate().cancel();
            poster.setAlpha(1f);
            poster.setVisibility(View.VISIBLE);
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            Glide.with(this).load(url)
                    .format(com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565)
                    .override(Math.max(360, dm.widthPixels / 2), Math.max(640, dm.heightPixels / 2))
                    .dontAnimate()
                    .into(poster);
        } else {
            clearPosterImage(poster);
        }
    }

    private void clearPosterImage(ImageView poster) {
        if (poster == null) return;
        poster.setVisibility(View.INVISIBLE);
        Activity host = getActivity();
        if (isAdded() && host != null && !host.isFinishing()
                && (VERSION.SDK_INT < 17 || !host.isDestroyed())) {
            Glide.with(this).clear(poster);
        }
        poster.setImageDrawable(null);
    }

    private void hideShortsPosters() {
        clearPosterImage(mShortsNextPoster);
        clearPosterImage(mShortsPrevPoster);
    }

    /** On finger release, commit to next/prev using distance + fling velocity physics, or spring back. */
    private void onShortsSwipeReleased(float dy, float velocityY) {
        int screenH = shortsPageHeight();
        float density = getResources().getDisplayMetrics().density;
        int decision = SwipePhysicsPolicy.decideVerticalPage(
                dy, velocityY, screenH, density, mShortsHasPrev, mShortsHasNext);
        if (decision == SwipePhysicsPolicy.PAGE_NEXT) {
            mLastSwipeDirection = 1;
            KakashiMotion.hapticTick(mRoot);
            animateShortsPageTo(-screenH, velocityY, null);
            commitShortsNavigation(true);
        } else if (decision == SwipePhysicsPolicy.PAGE_PREV) {
            mLastSwipeDirection = -1;
            KakashiMotion.hapticTick(mRoot);
            animateShortsPageTo(screenH, velocityY, null);
            commitShortsNavigation(false);
        } else {
            animateShortsPageTo(0, velocityY, this::hideShortsPosters);
        }
    }

    private void commitShortsNavigation(boolean next) {
        Video current = PlaybackPresenter.instance(getContext()).getVideo();
        mSwipeFromVideoId = current != null ? current.videoId : null;
        if (next) {
            PlaybackPresenter.instance(getContext()).onNextClicked();
        } else {
            PlaybackPresenter.instance(getContext()).onPreviousClicked();
        }
        awaitShortsFrame();
    }

    /** Snap the page views (video surface + chrome) back to centre — posters are left untouched. */
    private void resetPageViewsToZero() {
        if (mVideoPageViews == null) return;
        for (View v : mVideoPageViews) {
            if (v == null) continue;
            v.animate().cancel();
            v.setTranslationY(0);
        }
    }

    /**
     * Keep the incoming poster covering the loading surface until the new Short is actually
     * playing (ExoPlayer reports isPlaying only once the first frame is rendered), then reveal
     * the live video. A timeout guards against a play signal that never comes.
     */
    private void awaitShortsFrame() {
        mAwaitingShortsFrame = true;
        mChromeHandler.removeCallbacks(mShortsFramePoll);
        mChromeHandler.removeCallbacks(mShortsFrameTimeout);
        mChromeHandler.postDelayed(mShortsFramePoll, SHORTS_FRAME_POLL_MS);
        mChromeHandler.postDelayed(mShortsFrameTimeout, SHORTS_FRAME_TIMEOUT_MS);
    }

    private final Runnable mShortsFramePoll = new Runnable() {
        @Override
        public void run() {
            Context ctx = getContext();
            if (!mAwaitingShortsFrame || !isAdded() || ctx == null) return;
            Video v = PlaybackPresenter.instance(ctx).getVideo();
            boolean switched = v != null && v.videoId != null
                    && !v.videoId.equals(mSwipeFromVideoId);
            if (switched && isPlaying()) {
                finishShortsTransition();
            } else {
                mChromeHandler.postDelayed(this, SHORTS_FRAME_POLL_MS);
            }
        }
    };

    private final Runnable mShortsFrameTimeout = this::finishShortsTransition;

    // Covers the black frame at position 0 that occurs when a Short loops via PLAYBACK_MODE_ONE.
    // In 31.94 upstream changed setPositionMs(100) → setPositionMs(0); the seek briefly blanks
    // the surface. We intercept setPositionMs, show a poster, and remove it once rendering resumes.
    @Override
    public void setPositionMs(long positionMs) {
        // Yield background Flash prefetchers immediately on every seek (SeekBar, horizontal swipe,
        // double-tap ±10s, chapters, timestamps) so ExoPlayer gets 100% network + Flash priority.
        SingleVideoDiskCache.onUserSeek(positionMs);
        if (mLayoutState == 2 && positionMs < 500L
                && isResumed() && getView() != null
                && !mAwaitingShortsFrame && !mAwaitingShortsLoop) {
            Video current = PlaybackPresenter.instance(getContext()).getVideo();
            loadPoster(mShortsNextPoster, current);
            awaitShortsLoopFrame();
        }
        super.setPositionMs(positionMs);
    }

    private void awaitShortsLoopFrame() {
        mAwaitingShortsLoop = true;
        mChromeHandler.removeCallbacks(mShortsLoopPoll);
        mChromeHandler.removeCallbacks(mShortsLoopTimeout);
        mChromeHandler.postDelayed(mShortsLoopPoll, SHORTS_FRAME_POLL_MS);
        mChromeHandler.postDelayed(mShortsLoopTimeout, SHORTS_FRAME_TIMEOUT_MS);
    }

    private final Runnable mShortsLoopPoll = new Runnable() {
        @Override
        public void run() {
            if (!mAwaitingShortsLoop) return;
            if (isPlaying() && getPositionMs() > 50) {
                finishShortsLoop();
            } else {
                mChromeHandler.postDelayed(this, SHORTS_FRAME_POLL_MS);
            }
        }
    };

    private final Runnable mShortsLoopTimeout = this::finishShortsLoop;

    private void finishShortsLoop() {
        mAwaitingShortsLoop = false;
        mChromeHandler.removeCallbacks(mShortsLoopPoll);
        mChromeHandler.removeCallbacks(mShortsLoopTimeout);
        fadeOutPoster(mShortsNextPoster);
    }

    /** New Short is rendering (or timed out): fade the covering poster away and warm the next one. */
    private void finishShortsTransition() {
        mAwaitingShortsFrame = false;
        mChromeHandler.removeCallbacks(mShortsFramePoll);
        mChromeHandler.removeCallbacks(mShortsFrameTimeout);
        fadeOutPoster(mShortsNextPoster);
        fadeOutPoster(mShortsPrevPoster);
        // The swipe hid the chrome + seek bar; bring them back for the freshly-loaded Short and
        // restart the auto-hide cycle (no-op if the overlay isn't in Shorts mode anymore).
        revealShortsChrome();
        warmNextShort();
    }

    private void fadeOutPoster(ImageView poster) {
        if (poster == null || poster.getVisibility() != View.VISIBLE) return;
        poster.animate().cancel();
        poster.animate().alpha(0f).setDuration(150).withEndAction(() -> {
            clearPosterImage(poster);
            poster.setAlpha(1f);
        }).start();
    }

    /**
     * Pre-fetch the next Short's format info so the following swipe loads faster. The format-info
     * cache is single-slot, so we only warm the most-likely direction (next).
     */
    private void warmNextShort() {
        Context ctx = getContext();
        if (!isAdded() || ctx == null) {
            return;
        }
        SuggestionsController sc =
                PlaybackPresenter.instance(ctx).getController(SuggestionsController.class);
        Video next = sc != null ? sc.getNext() : null;
        if (next != null) {
            MediaServiceManager.instance().loadFormatInfo(next, info -> {});
        }
    }

    /**
     * The overlay's metadata block (title/views/date over the video) duplicates the header below
     * the strip, and the quality badge + clock collide with the buttons in the narrow strip —
     * hide all three there; landscape full-screen keeps them (no header exists).
     */
    private void applyOverlayDecorVisibility(boolean strip) {
        if (getActivity() == null) {
            return;
        }
        // Modern styles show their own title/time, so the Leanback ones go in landscape too (#46).
        boolean hide = strip || mStyle.isModern();
        for (int id : new int[]{R.id.controls_card, R.id.quality_info, R.id.date_time}) {
            View view = getActivity().findViewById(id);
            if (view != null) {
                view.setVisibility(hide ? View.GONE : View.VISIBLE);
            }
        }
    }

    /**
     * Trim/restore the control rows for the current mode. The glue is recreated with the full
     * action set on every engine init, so re-apply whenever the instance or the mode changes.
     */
    private void syncCompactControls(boolean compact) {
        VideoPlayerGlue glue = getPlayerGlue();
        if (glue != null && (glue != mLastGlue || compact != mLastCompact || mStyle != mLastStyle)) {
            // Modern styles hide the row but keep the full action set: the settings sheet lists it.
            glue.setCompactControls(compact && !mStyle.isModern());
            mLastGlue = glue;
            mLastCompact = compact;
            mLastStyle = mStyle;
        }
    }

    private boolean isInPipMode() {
        Activity activity = getActivity();
        return VERSION.SDK_INT >= VERSION_CODES.N && activity != null && activity.isInPictureInPictureMode();
    }

    /** Screen wider than ~10:16, where a full-width 9:16 Shorts strip no longer fits (#30). */
    private boolean isWidePortrait() {
        Configuration config = getResources().getConfiguration();
        return config.screenWidthDp * 16 > config.screenHeightDp * 10;
    }

    /**
     * The panel views are siblings of this fragment in the activity layout and don't exist yet
     * while the fragment itself is being inflated — resolve them lazily.
     */
    private boolean initPanelViews() {
        Activity activity = getActivity();
        if (!isAdded() || activity == null) {
            return false;
        }
        if (mPanel != null) {
            return true;
        }

        mRoot = activity.findViewById(R.id.mobile_playback_root);
        mPanel = activity.findViewById(R.id.mobile_below_video_panel);
        mTitleView = activity.findViewById(R.id.mobile_video_title);
        mExpandView = activity.findViewById(R.id.mobile_video_expand);
        mFullscreenBtn = activity.findViewById(R.id.mobile_video_fullscreen);
        if (mFullscreenBtn != null) {
            mFullscreenBtn.setOnClickListener(v -> {
                if (getActivity() instanceof MobilePlaybackActivity) {
                    ((MobilePlaybackActivity) getActivity()).toggleFullscreen();
                }
            });
        }
        mSettingsBtn = activity.findViewById(R.id.mobile_video_settings);
        if (mSettingsBtn != null) {
            mSettingsBtn.setOnClickListener(v -> openAppSettings());
            updateSettingsButton();
        }
        mDescriptionView = activity.findViewById(R.id.mobile_video_description);
        mInfoView = activity.findViewById(R.id.mobile_video_info);
        mBellBtn = activity.findViewById(R.id.mobile_video_bell_btn);
        mLinkCards = activity.findViewById(R.id.mobile_video_link_cards);
        mChannelView = activity.findViewById(R.id.mobile_video_channel);
        mSubsView = activity.findViewById(R.id.mobile_video_subs);
        mViewsView = activity.findViewById(R.id.mobile_video_views);
        mUpNextList = activity.findViewById(R.id.mobile_up_next_list);

        if (mPanel == null || mRoot == null) {
            mPanel = null;
            return false;
        }

        mRootLayoutChangeListener = (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                v.post(this::onPostRotationLayout);
            }
        };
        mRoot.addOnLayoutChangeListener(mRootLayoutChangeListener);
        ensureSurfaceLayoutSyncAttached();

        // Keep the Shorts button rows and strip decor (title/quality/date) hidden across glue
        // rebuilds (#50). Outside Shorts both are handled by the layout/overlay paths already.
        mGlobalLayoutListener = () -> {
            if (!(mLayoutState == 1 && mStyle.isModern())) {
                anchorSeekBarToVideo();
            }
            updateExitFullscreenButton(); // the control row is inflated lazily and rebound by glue rebuilds
            if (mLayoutState != 2) return;
            applyShortsDocks();
            applyOverlayDecorVisibility(true);
        };
        mRoot.getViewTreeObserver().addOnGlobalLayoutListener(mGlobalLayoutListener);

        View titleRow = activity.findViewById(R.id.mobile_video_title_row);
        titleRow.setOnClickListener(v ->
                setDescriptionExpanded(mDescriptionView.getVisibility() != View.VISIBLE));
        // Description now lives inside the scrollable Up-Next header: do NOT attach
        // ScrollingMovementMethod (which would steal vertical drags from the RecyclerView).
        // Keeping clickable=true lets RecyclerView intercept vertical swipes cleanly while real
        // taps still open links or collapse the description.
        mDescriptionView.setClickable(true);
        // Tap collapses, but a drag-to-scroll must not: a plain OnClickListener also fires after a
        // scroll gesture (ScrollingMovementMethod doesn't consume the ACTION_UP), so the opened
        // description closed as soon as the user scrolled it. Only collapse on a real tap.
        final int touchSlop = android.view.ViewConfiguration.get(activity).getScaledTouchSlop();
        final float[] downXY = new float[2];
        final boolean[] moved = new boolean[1];
        final ClickableSpan[] downSpan = new ClickableSpan[1];
        mDescriptionView.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downXY[0] = event.getX();
                    downXY[1] = event.getY();
                    moved[0] = false;
                    downSpan[0] = TextLinks.spanAt(mDescriptionView, event);
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (Math.abs(event.getX() - downXY[0]) > touchSlop
                            || Math.abs(event.getY() - downXY[1]) > touchSlop) {
                        moved[0] = true;
                    }
                    break;
                case android.view.MotionEvent.ACTION_UP:
                    if (!moved[0]) {
                        // A tap on a link opens it; a tap anywhere else collapses the box.
                        if (downSpan[0] != null && downSpan[0] == TextLinks.spanAt(mDescriptionView, event)) {
                            downSpan[0].onClick(mDescriptionView);
                        } else {
                            setDescriptionExpanded(false);
                        }
                    }
                    break;
                default:
                    break;
            }
            return false; // let the text view keep scrolling
        });

        if (mInfoView != null) {
            mInfoView.setOnTouchListener((v, event) -> {
                if (event.getActionMasked() == android.view.MotionEvent.ACTION_UP) {
                    ClickableSpan span = TextLinks.spanAt(mInfoView, event);
                    if (span != null) {
                        span.onClick(mInfoView);
                    } else {
                        setDescriptionExpanded(mDescriptionView.getVisibility() != View.VISIBLE);
                    }
                }
                return true;
            });
        }
        if (mBellBtn != null) {
            mBellBtn.setOnClickListener(v -> showBellDialog());
        }

        mUpNextAdapter = new UpNextRowAdapter(
                video -> PlaybackPresenter.instance(getContext()).onSuggestionItemClicked(video),
                // Same video menu as the TV suggestions row (PlayerUIController), which also
                // keeps the playback-queue row in sync on Add to queue / Play next.
                video -> PlaybackPresenter.instance(getContext()).onSuggestionItemLongClicked(video));
        mUpNextList.setLayoutManager(new LinearLayoutManager(getContext()));
        mUpNextList.setAdapter(mUpNextAdapter);

        View channelRow = activity.findViewById(R.id.mobile_video_channel_row);
        if (channelRow != null) {
            channelRow.setOnClickListener(v -> {
                Video current = PlaybackPresenter.instance(getContext()).getVideo();
                if (current != null) ChannelPresenter.instance(getContext()).openChannel(current);
            });
        }

        mPortraitAvatarView = activity.findViewById(R.id.mobile_video_channel_avatar);
        mPortraitLikeBtn = activity.findViewById(R.id.mobile_video_like_btn);
        mPortraitDislikeBtn = activity.findViewById(R.id.mobile_video_dislike_btn);
        if (mPortraitLikeBtn != null) {
            mPortraitLikeBtn.setOnClickListener(v -> {
                KakashiMotion.likeBurst(v);
                noteUserLikeInteraction();
                PlaybackPresenter.instance(getContext())
                        .onButtonClicked(R.id.action_thumbs_up,
                                currentButtonState(R.id.action_thumbs_up));
            });
        }
        if (mPortraitDislikeBtn != null) {
            mPortraitDislikeBtn.setOnClickListener(v -> {
                noteUserLikeInteraction();
                PlaybackPresenter.instance(getContext())
                        .onButtonClicked(R.id.action_thumbs_down,
                                currentButtonState(R.id.action_thumbs_down));
            });
        }

        // Actions under the video. They go straight to the presenter, so they work whether or not
        // the matching button is enabled in the user's "Setup player buttons" list.
        mPortraitSubscribeBtn = activity.findViewById(R.id.mobile_video_subscribe_btn);
        bindPanelAction(activity, R.id.mobile_video_subscribe_btn, R.id.action_subscribe);
        View shareBtn = activity.findViewById(R.id.mobile_video_share_btn);
        if (shareBtn != null) {
            shareBtn.setOnClickListener(v -> MobileShareDialog.show(activity)); // "start at" option (#83)
        }
        bindPanelAction(activity, R.id.mobile_video_save_btn, R.id.action_playlist_add);
        mPortraitDownloadBtn = activity.findViewById(R.id.mobile_video_download_btn);
        if (mPortraitDownloadBtn != null) {
            mPortraitDownloadBtn.setOnClickListener(v -> {
                KakashiMotion.hapticTick(v);
                Video current = PlaybackPresenter.instance(getContext()).getVideo();
                if (current != null && current.videoId != null && !current.isLive) {
                    OfflineDownloads.saveWithNotice(activity, current.videoId, current.title, current.author);
                }
            });
        }
        mPortraitQualityBtn = activity.findViewById(R.id.mobile_video_quality_btn);
        if (mPortraitQualityBtn != null) {
            mPortraitQualityBtn.setOnClickListener(v -> {
                KakashiMotion.hapticTick(v);
                if (mModernChrome != null) {
                    mModernChrome.openVideoQualitySheet();
                } else {
                    PlaybackPresenter.instance(getContext())
                            .onButtonClicked(R.id.lb_control_high_quality, 0);
                }
            });
        }
        bindPanelAction(activity, R.id.mobile_video_queue_btn, R.id.action_playback_queue);
        bindPanelAction(activity, R.id.mobile_video_comments_card, R.id.action_chat);

        // Detach the header block into UpNextRowAdapter item #0 so swiping up to browse recommended
        // videos smoothly scrolls Title, Description, Channel, Action pills, and Comments away
        // directly under the pinned 16:9 video player (YouTube-native scroll feel).
        mPortraitHeaderBlock = activity.findViewById(R.id.mobile_video_header_block);
        if (mPortraitHeaderBlock != null && mUpNextAdapter != null) {
            if (mPortraitHeaderBlock.getParent() instanceof ViewGroup) {
                ((ViewGroup) mPortraitHeaderBlock.getParent()).removeView(mPortraitHeaderBlock);
            }
            mUpNextAdapter.setPortraitHeader(mPortraitHeaderBlock);
        }

        initShortsViews(activity);
        mModernChrome = ModernPlayerChrome.create(this, activity);
        initTapDetector(activity);
        mSwipe = SwipeGestures.create(activity, mSwipeSeekHost);
        mPinch = PinchZoom.create(activity, mPinchTarget, mPinchFillHost);
        mHoldSpeed = HoldSpeed.create(activity, mHoldSpeedHost);
        initCutoutGuard(activity);

        return true;
    }

    private void bindPanelAction(Activity activity, int viewId, int actionId) {
        View view = activity.findViewById(viewId);
        if (view != null) {
            view.setOnClickListener(v ->
                    PlaybackPresenter.instance(getContext()).onButtonClicked(actionId, currentButtonState(actionId)));
        }
    }

    private void initShortsViews(Activity activity) {
        mShortsActionRail = activity.findViewById(R.id.mobile_shorts_action_rail);
        mShortsBackBtn = activity.findViewById(R.id.mobile_shorts_back_btn);
        mShortsInfoBar = activity.findViewById(R.id.mobile_shorts_info_bar);
        mShortsTitleView = activity.findViewById(R.id.shorts_bar_title);
        mShortsChannelView = activity.findViewById(R.id.shorts_bar_channel);

        if (mShortsActionRail != null) {
            mShortsLikeBtn = mShortsActionRail.findViewById(R.id.mobile_shorts_like_btn);
            mShortsLikeCount = mShortsActionRail.findViewById(R.id.mobile_shorts_like_count);
            mShortsDislikeBtn = mShortsActionRail.findViewById(R.id.mobile_shorts_dislike_btn);
            mShortsCommentsBtn = mShortsActionRail.findViewById(R.id.mobile_shorts_comments_btn);
            mShortsCommentsCount = mShortsActionRail.findViewById(R.id.mobile_shorts_comments_count);
            mShortsChannelBtn = mShortsActionRail.findViewById(R.id.mobile_shorts_channel_btn);

            if (mShortsLikeBtn != null) {
                // Pass the CURRENT state so the controller toggles correctly (BUTTON_ON -> remove).
                mShortsLikeBtn.setOnClickListener(v -> {
                    noteUserLikeInteraction();
                    PlaybackPresenter.instance(getContext())
                            .onButtonClicked(R.id.action_thumbs_up, currentButtonState(R.id.action_thumbs_up));
                });
            }
            if (mShortsDislikeBtn != null) {
                mShortsDislikeBtn.setOnClickListener(v -> {
                    noteUserLikeInteraction();
                    PlaybackPresenter.instance(getContext())
                            .onButtonClicked(R.id.action_thumbs_down, currentButtonState(R.id.action_thumbs_down));
                });
            }
            if (mShortsCommentsBtn != null) {
                // Comments are triggered via the chat action (CommentsController listens for action_chat).
                mShortsCommentsBtn.setOnClickListener(v ->
                        PlaybackPresenter.instance(getContext()).onButtonClicked(R.id.action_chat, 0));
            }
            if (mShortsChannelBtn != null) {
                mShortsChannelBtn.setOnClickListener(v ->
                        PlaybackPresenter.instance(getContext()).onButtonClicked(R.id.action_channel, 0));
            }
        }

        // Back button: dismiss an open sheet if any, otherwise exit the player.
        if (mShortsBackBtn != null) {
            mShortsBackBtn.setOnClickListener(v -> {
                if (mShortsProfileSheet != null
                        && mShortsProfileSheet.getVisibility() == View.VISIBLE) {
                    closeShortsProfileSheet();
                } else if (mShortsPlaylistSheet != null
                        && mShortsPlaylistSheet.getVisibility() == View.VISIBLE) {
                    closeShortsPlaylistSheet();
                } else {
                    requireActivity().onBackPressed();
                }
            });
        }

        // Centred play/pause indicator (ImageView — visual only, not tappable directly).
        mShortsPlayPauseBtn = activity.findViewById(R.id.mobile_shorts_play_pause_btn);

        // Bottom navigation bar.
        mShortsNavBar = activity.findViewById(R.id.mobile_shorts_nav_bar);
        if (mShortsNavBar != null) {
            // Ensure nav bar draws on top of the profile sheet during slide-up animation.
            mShortsNavBar.bringToFront();
            mShortsNavBar.findViewById(R.id.shorts_nav_home).setOnClickListener(v ->
                    navigateToSection(MediaGroup.TYPE_HOME));
            boolean hideShorts = MobileShortsPrefs.isHidden(activity);
            ImageView shortsNavIcon = mShortsNavBar.findViewById(R.id.shorts_nav_shorts_icon);
            TextView shortsNavLabel = mShortsNavBar.findViewById(R.id.shorts_nav_shorts_label);
            if (shortsNavIcon != null) {
                shortsNavIcon.setImageResource(hideShorts
                        ? R.drawable.ic_nav_history : R.drawable.ic_shorts_nav_shorts);
            }
            if (shortsNavLabel != null) {
                shortsNavLabel.setText(hideShorts
                        ? R.string.header_history : R.string.header_shorts);
            }
            mShortsNavBar.findViewById(R.id.shorts_nav_shorts).setOnClickListener(v ->
                    navigateToSection(hideShorts ? MediaGroup.TYPE_HISTORY : MediaGroup.TYPE_SHORTS));
            mShortsNavBar.findViewById(R.id.shorts_nav_subscriptions).setOnClickListener(v ->
                    navigateToSection(MediaGroup.TYPE_SUBSCRIPTIONS));
            mShortsNavBar.findViewById(R.id.shorts_nav_playlists).setOnClickListener(v -> {
                if (mLayoutState == 2) {
                    if (mShortsPlaylistSheet != null
                            && mShortsPlaylistSheet.getVisibility() == View.VISIBLE) {
                        closeShortsPlaylistSheet();
                    } else {
                        openShortsPlaylistSheet();
                    }
                } else {
                    navigateToSection(MediaGroup.TYPE_USER_PLAYLISTS);
                }
            });
            mShortsNavBar.findViewById(R.id.shorts_nav_you).setOnClickListener(v -> {
                if (mLayoutState == 2) {
                    if (mShortsProfileSheet != null
                            && mShortsProfileSheet.getVisibility() == View.VISIBLE) {
                        closeShortsProfileSheet();
                    } else {
                        openShortsProfileSheet();
                    }
                } else {
                    openAppSettings();
                }
            });
        }

        // "You" profile sheet and scrim.
        mShortsProfileScrim = activity.findViewById(R.id.mobile_shorts_profile_scrim);
        mShortsProfileSheet = activity.findViewById(R.id.mobile_shorts_profile_sheet);
        if (mShortsProfileScrim != null) {
            mShortsProfileScrim.setOnClickListener(v -> closeShortsProfileSheet());
        }
        if (mShortsProfileSheet != null) {
            mShortsProfileSheet.findViewById(R.id.profile_sheet_handle).setOnClickListener(v ->
                    closeShortsProfileSheet());
            mShortsProfileSheet.findViewById(R.id.profile_row_channel).setOnClickListener(v -> {
                closeShortsProfileSheet();
                PlaybackPresenter.instance(getContext()).onButtonClicked(R.id.action_channel, 0);
            });
            mShortsProfileSheet.findViewById(R.id.profile_row_history).setOnClickListener(v ->
                    navigateToSection(MediaGroup.TYPE_HISTORY));
            mShortsProfileSheet.findViewById(R.id.profile_row_playlists).setOnClickListener(v ->
                    navigateToSection(MediaGroup.TYPE_USER_PLAYLISTS));
            mShortsProfileSheet.findViewById(R.id.profile_row_settings).setOnClickListener(v -> {
                closeShortsProfileSheet();
                openAppSettings(); // over the Short, so Back returns to it
            });
        }

        // "Save to playlist" panel and scrim.
        mShortsPlaylistScrim = activity.findViewById(R.id.mobile_shorts_playlist_scrim);
        mShortsPlaylistSheet = activity.findViewById(R.id.mobile_shorts_playlist_sheet);
        if (mShortsPlaylistScrim != null) {
            mShortsPlaylistScrim.setOnClickListener(v -> closeShortsPlaylistSheet());
        }
        if (mShortsPlaylistSheet != null) {
            mShortsPlaylistSheet.findViewById(R.id.playlist_sheet_handle).setOnClickListener(v ->
                    closeShortsPlaylistSheet());
            mShortsPlaylistScroll = mShortsPlaylistSheet.findViewById(R.id.playlist_sheet_scroll);
            mShortsPlaylistList = mShortsPlaylistSheet.findViewById(R.id.playlist_sheet_list);
            mShortsPlaylistEmpty = mShortsPlaylistSheet.findViewById(R.id.playlist_sheet_empty);
        }

        // Filmstrip posters for the swipe pager.
        mShortsNextPoster = activity.findViewById(R.id.mobile_shorts_next_poster);
        mShortsPrevPoster = activity.findViewById(R.id.mobile_shorts_prev_poster);

        // Interactive swipe-down-to-dismiss for the Shorts profile & playlist bottom sheets.
        if (mShortsProfileSheet != null) {
            mProfileSheetDrag = SheetDragDismissHelper.create(
                    mShortsProfileSheet, mShortsProfileScrim, null, () -> {
                        mShortsProfileSheet.setVisibility(View.GONE);
                        if (mShortsProfileScrim != null) mShortsProfileScrim.setVisibility(View.GONE);
                    });
        }
        if (mShortsPlaylistSheet != null) {
            mPlaylistSheetDrag = SheetDragDismissHelper.create(
                    mShortsPlaylistSheet, mShortsPlaylistScrim,
                    () -> mShortsPlaylistScroll != null && mShortsPlaylistScroll.canScrollVertically(-1),
                    () -> {
                        mShortsPlaylistSheet.setVisibility(View.GONE);
                        if (mShortsPlaylistScrim != null) mShortsPlaylistScrim.setVisibility(View.GONE);
                    });
        }

        // System touchSlop (~8dp) for crisp, responsive drag engagement without dead-zone stickiness.
        mDragThresholdPx = ViewConfiguration.get(activity).getScaledTouchSlop();

        // All views that translate together as one Shorts page.
        // Nav bar is excluded — it stays fixed at the bottom of the screen.
        mVideoPageViews = new View[]{
            getView(),          // video surface + Leanback overlay
            mShortsActionRail,
            mShortsBackBtn,
            mShortsPlayPauseBtn,
            mShortsInfoBar
        };
    }
}
