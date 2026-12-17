package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.View;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.Lifecycle;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.prefs.PlayerData;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;
import com.liskovsoft.smartyoutubetv2.common.app.views.BrowseView;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.FreeformTouchPolicy;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.ImmersiveBars;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.KakashiMotion;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.WindowMetricsSync;
import com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer.MiniPlayerPolicy;
import com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer.MiniPlayerState;
import com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer.MiniPlayerTasks;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobilePlayerStylePrefs;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.liskovsoft.smartyoutubetv2.tv.ui.playback.PlaybackActivity;

import java.lang.ref.WeakReference;

/**
 * Phone playback host for the stmobile flavor.
 *
 * Reuses the shared {@link PlaybackActivity} (the whole player — engine, controls, PIP —
 * is kept intact) and adds the phone behaviors: screen orientation by video type (Shorts lock
 * portrait, regular videos rotate freely for the upright strip layout) and touch-friendly
 * overlay handling (a tap on the faded player only reveals the controls — see
 * {@link MobilePlaybackFragment#interceptPlayerTouch}).
 *
 * Known limitation: orientation is decided when the activity is created / re-entered, so a
 * single player session that crosses a Short/regular-video boundary (e.g. autoplay) keeps
 * the first video's orientation until the activity is recreated.
 */
public class MobilePlaybackActivity extends PlaybackActivity {
    private static WeakReference<MobilePlaybackActivity> sCurrentInstance;
    private MobilePlaybackFragment mMobileFragment;
    // Full-screen button (#46): the orientation it forced, and a sensor watch that hands rotation
    // back to the device once the phone is physically turned to match.
    private int mForcedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private OrientationEventListener mOrientationWatch;
    // Hidden system bars (#47): how long a rotation takes to settle, and how long to wait before
    // hiding bars the system has shown again (so a ROM that keeps showing them isn't a tight loop).
    private static final long ROTATION_SETTLE_MS = 600;
    private static final long REHIDE_DELAY_MS = 300;
    private final Runnable mReassertFullscreen = this::reassertFullscreen;
    // Explicit orientation tracked straight from onCreate/onConfigurationChanged so layout & bars
    // never read a lagging Resources.getConfiguration().orientation mid-rotation.
    private int mCurrentOrientation = Configuration.ORIENTATION_UNDEFINED;

    @Override
    protected boolean isEdgeSlideEnabled() {
        // Player uses its own swipe gestures & Back button; Slidr's 18% left-edge zone
        // swallows taps inside compact Freeform / Gaming Sidebar floating windows.
        return false;
    }

    @Override
    protected void initTheme() {
        super.initTheme();
        // Last setTheme in the super.onCreate chain so PlaybackActivity's opaque player theme
        // does not clobber our transparent windowBackground (needed for live Home reveal on drag).
        setTheme(R.style.Theme_TubeTube_Player);
    }

    @Override
    public void setTheme(int resid) {
        // MotherActivity.onCreate() applies R.style.FitSystemWindows (fitsSystemWindows=true)
        // whenever TV Fullscreen mode is off, which injects a 138px left cutout inset onto every
        // inflated view inside the player and skews landscape fullscreen off-center.
        if (resid == R.style.FitSystemWindows) {
            return;
        }
        super.setTheme(resid);
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        MobilePlaybackActivity prev = sCurrentInstance != null ? sCurrentInstance.get() : null;
        if (prev != null && prev != this && !prev.isFinishing()) {
            prev.finishDuplicateQuietly();
        }
        sCurrentInstance = new WeakReference<>(this);
        super.onCreate(savedInstanceState);
        MiniPlayerState.setMinimised(false);
        mCurrentOrientation = getResources().getConfiguration().orientation;
        syncDisplayMetricsToWindow(null);
        // Keep window background opaque black at rest/during rotation so Home never bleeds through
        // corners; setWindowTranslucent(true) flips it transparent only during drag-to-minimize.
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        // Clear MotherActivity's FitSystemWindows default so landscape/upright fullscreen renders
        // truly edge-to-edge without an extra status/cutout letterbox band.
        getWindow().getDecorView().setFitsSystemWindows(false);

        Fragment fragment =
                getSupportFragmentManager().findFragmentByTag(getString(R.string.playback_tag));
        if (fragment instanceof MobilePlaybackFragment) {
            mMobileFragment = (MobilePlaybackFragment) fragment;
        }

        applyOrientationForCurrentVideo();
        watchSystemBars();
        reapplyFullscreen();
        MiniPlayerTasks.syncRecentsVisibility(this, true);
        registerBackCallback();
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN,
                    R.anim.kakashi_player_enter, R.anim.kakashi_player_stay);
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        MiniPlayerState.setMinimised(false);
        if (mMobileFragment != null) {
            mMobileFragment.exitBackgroundAudioOnlyIfVisible("onNewIntent");
        }
        resetSlide();
        mSlideUpPending = intent != null && intent.getBooleanExtra(MiniPlayerTasks.EXTRA_EXPAND, false);
        applyOrientationForCurrentVideo();
    }

    /**
     * Phone Back UX (issue #23): pressing Back leaves the video for good.
     *
     * The shared {@link PlaybackActivity#finish()} keeps the player engine alive on Back when
     * background audio is on (the phone default, {@code BACKGROUND_MODE_SOUND}) and navigates to
     * the player's "parent view". That left audio playing after Back and parked a still-running
     * player activity beneath the channel page — pressing Back on the channel then revealed the
     * live player again, a channel↔player loop. Here we instead stop playback and finish the
     * player ({@link #finishReally()}), so Back drops back to the previous screen with no lingering
     * audio and nothing to loop into.
     *
     * Left to the base class:
     * - PIP (either already in PIP, or the user picked {@code BACKGROUND_MODE_PIP}) — Back should
     *   enter/keep PIP, an explicit opt-in feature, not be hijacked into a stop.
     * - Home / lock-screen background audio — that runs through onUserLeaveHint/onStop, a different
     *   path that this override doesn't touch, so listening with the screen off still works.
     */
    @Override
    public void onBackPressed() {
        handleBack("onBackPressed");
    }

    /**
     * Back can arrive two ways: the legacy {@link #onBackPressed()}, or (predictive back, target
     * SDK 33+/Android 14+) the AndroidX dispatcher, which does NOT call a subclass's
     * onBackPressed override — it runs enabled callbacks and otherwise falls back to the
     * platform's own onBackPressed. Registering a callback makes both routes share this logic.
     */
    private void registerBackCallback() {
        mBackCallback = new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                handleBack("dispatcher");
            }
        };
        getOnBackPressedDispatcher().addCallback(this, mBackCallback);
    }

    private OnBackPressedCallback mBackCallback;

    private void handleBack(String source) {
        boolean pipMode = getPlayerData().getBackgroundMode() == PlayerData.BACKGROUND_MODE_PIP;
        boolean inPip = isInPipMode();
        if (inPip) {
            Log.d(TAG_MINI, "Back(" + source + "): already in PiP window -> base");
            // The base class must run without this callback re-entering handleBack().
            mBackCallback.setEnabled(false);
            try {
                super.onBackPressed();
            } finally {
                mBackCallback.setEnabled(true);
            }
            return;
        }

        if (mMobileFragment != null && mMobileFragment.isScreenLocked()) {
            mMobileFragment.revealLockedUnlockPill();
            return;
        }
        if (mMobileFragment != null && mMobileFragment.isModernSheetOpen()) {
            mMobileFragment.closeModernSheet();
            return;
        }
        if (mMobileFragment != null && mMobileFragment.closeOpenPortraitSheets()) {
            return;
        }
        if (mMobileFragment != null && mMobileFragment.isUprightFullscreen()) {
            mMobileFragment.setUprightFullscreen(false); // Back leaves upright full-screen first
            return;
        }

        PlaybackPresenter presenter = PlaybackPresenter.instance(this);
        Video video = presenter.getVideo();
        boolean shorts = video != null && video.isShorts;
        if (!shorts && isLandscapeOrientation()) {
            toggleFullscreen(); // Back leaves landscape full-screen back to portrait first (like YouTube)
            return;
        }
        boolean enabled = MobilePlayerStylePrefs.isMiniPlayerEnabled(this);
        boolean hasVideo = video != null;
        boolean engine = presenter.isEngineInitialized();
        boolean minimise = MiniPlayerPolicy.shouldMinimise(enabled, hasVideo, shorts, false, engine);
        if (!minimise && pipMode && !shorts) {
            // Mini-player off (or no live engine) with Background mode = PiP: the base class
            // enters PiP on Back, as it always did.
            Log.d(TAG_MINI, "Back(" + source + "): enabled=" + enabled + " bgModePip -> base (PiP)");
            mBackCallback.setEnabled(false);
            try {
                super.onBackPressed();
            } finally {
                mBackCallback.setEnabled(true);
            }
            return;
        }
        Log.d(TAG_MINI, "Back(" + source + "): enabled=" + enabled + " hasVideo=" + hasVideo
                + " shorts=" + shorts + " engineInit=" + engine + " bgMode="
                + getPlayerData().getBackgroundMode() + " -> " + (minimise ? "minimise" : "finishReally"));
        if (minimise) {
            minimise();
            return;
        }

        finishReally();
    }

    private static final String TAG_MINI = "MiniPlayer";

    /**
     * Mini-player (#96): park this player (it stays alive in its own task, engine blocked as for
     * PiP / background audio) and bring the browse task forward as it was left. The browse
     * screens then show the bar. With no browse task (opened by a link) Home is started instead.
     */
    private void minimise() {
        minimiseWithVelocity(0f);
    }

    /**
     * Triggered by an interactive swipe-down drag on the portrait video: continues sliding smoothly
     * from the current dragged offset with velocity-scaled duration, minimizing into the mini-player
     * (or closing cleanly if the mini-player is turned off).
     */
    public void minimiseOrCloseFromDrag(float velocityY) {
        PlaybackPresenter presenter = PlaybackPresenter.instance(this);
        Video video = presenter.getVideo();
        boolean enabled = MobilePlayerStylePrefs.isMiniPlayerEnabled(this);
        boolean hasVideo = video != null;
        boolean shorts = video != null && video.isShorts;
        boolean engine = presenter.isEngineInitialized();
        if (MiniPlayerPolicy.shouldMinimise(enabled, hasVideo, shorts, false, engine)) {
            minimiseWithVelocity(velocityY);
        } else {
            slideDownWithVelocity(velocityY, this::finishReally);
        }
    }

    /**
     * Called when the user taps a bottom-nav tab (Home / Explore / Subscriptions / Library)
     * directly inside the Portrait player: glides down smoothly to Home FIRST, and delivers the
     * target section AFTER Home is forward (zero Home reload when Home is already active!).
     */
    public void minimiseToHomeSection(int sectionType) {
        if (mSlidingDown) {
            return;
        }
        PlaybackPresenter presenter = PlaybackPresenter.instance(this);
        Video video = presenter.getVideo();
        boolean enabled = MobilePlayerStylePrefs.isMiniPlayerEnabled(this);
        boolean hasVideo = video != null;
        boolean shorts = video != null && video.isShorts;
        boolean engine = presenter.isEngineInitialized();
        if (MiniPlayerPolicy.shouldMinimise(enabled, hasVideo, shorts, false, engine)) {
            beginInteractiveMinimize();
            MiniPlayerState.setMinimised(true);
            if (mMobileFragment != null) {
                mMobileFragment.blockEngine(true);
            }
            getViewManager().blockTop(null);
            getViewManager().removeTop(this);
            glideMinimizeToMiniPlayer(0f, () -> {
                MiniPlayerTasks.bringHomeForwardForSection(this, sectionType);
                suppressSystemTransition();
            });
        } else {
            MiniPlayerTasks.bringHomeForwardForSection(this, sectionType);
            finishReally();
        }
    }

    private void minimiseWithVelocity(float velocityY) {
        if (mSlidingDown) {
            return; // a second Back or release during the glide
        }
        // Reveal live Home behind us (API 30+) and show the Mini-Player bar immediately on Home
        // BEFORE the video finishes gliding down onto it — zero black screen, zero double jump!
        beginInteractiveMinimize();
        MiniPlayerState.setMinimised(true);
        if (mMobileFragment != null) {
            mMobileFragment.blockEngine(true);
        }
        getViewManager().blockTop(null);
        getViewManager().removeTop(this);
        glideMinimizeToMiniPlayer(velocityY, () -> {
            boolean moved = MiniPlayerTasks.bringBrowseForward(this);
            Log.d(TAG_MINI, "minimise(): fragment=" + (mMobileFragment != null) + " browseMoved=" + moved
                    + (moved ? "" : " -> starting Home"));
            if (!moved) {
                MiniPlayerTasks.bringHomeForwardForSection(this, MiniPlayerTasks.SECTION_UNCHANGED);
            }
            suppressSystemTransition();
        });
    }

    private static final long MINIMIZE_GLIDE_MS = 165;
    private boolean mSlidingDown;
    private int mGlideGeneration;
    private boolean mSlideUpPending;
    private boolean mTranslucentActive;
    private Runnable mPendingMinimizeEnd;

    /** Enables dynamic translucency on API 30+ so the live Home screen shows behind the dragging video. */
    private void setWindowTranslucent(boolean translucent) {
        if (isInMultiWindowCompat()) {
            // OEM freeform hosts (e.g. OriginOS) can drop input focus or pass touches through
            // to the underlying game when a floating window flips translucent at runtime.
            translucent = false;
        }
        getWindow().setBackgroundDrawable(new ColorDrawable(translucent ? Color.TRANSPARENT : Color.BLACK));
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || mTranslucentActive == translucent) {
            return;
        }
        try {
            boolean ok = setTranslucent(translucent);
            mTranslucentActive = translucent && ok;
            Log.d(TAG_MINI, "setTranslucent(" + translucent + ") -> " + ok);
        } catch (RuntimeException ignored) {
            mTranslucentActive = false;
        }
    }

    /** Content container fallback used for slide helpers. */
    public View getSlideTarget() {
        View content = findViewById(android.R.id.content);
        return content != null ? content : getWindow().getDecorView();
    }

    private View getVideoSurfaceContainer() {
        if (mMobileFragment != null && mMobileFragment.getView() != null) {
            return mMobileFragment.getView();
        }
        return findViewById(R.id.playback_controls_fragment);
    }

    /** Called the instant a downward drag engages on the portrait video or title header. */
    public void beginInteractiveMinimize() {
        // Only turn translucent when a TubeTube browse screen is alive directly behind us in the
        // same task; on cold external YouTube links (no Home behind us), keep opaque black so the
        // phone Launcher never bleeds through.
        setWindowTranslucent(MiniPlayerTasks.hasBrowseTask(this));
        View video = getVideoSurfaceContainer();
        View panel = findViewById(R.id.mobile_below_video_panel);
        View nav = findViewById(R.id.mobile_shorts_nav_bar);
        View chrome = findViewById(R.id.mobile_modern_chrome);
        if (video != null) video.animate().cancel();
        if (panel != null) panel.animate().cancel();
        if (nav != null) nav.animate().cancel();
        if (chrome != null) chrome.animate().cancel();
    }

    /**
     * Live 1:1 finger-tracking YouTube-style morph:
     * - Below-video details & player bottom bar melt away rapidly so live Home shines through
     * - Root dark backdrop fades cleanly to transparent
     * - GPU TextureView video shrinks smoothly toward the bottom-left Mini-Player dock
     */
    public void updateInteractiveMinimize(float dragY) {
        View root = findViewById(R.id.mobile_playback_root);
        View video = getVideoSurfaceContainer();
        if (root == null || video == null) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        float h = Math.max(root.getHeight(), 1);
        float clamped = Math.max(0f, dragY);
        float progress = Math.min(1f, clamped / (h * 0.48f));

        // 1. Fade dark backdrop smoothly so Home appears live behind the dragging video.
        int bgAlpha = Math.round(255f * (float) Math.pow(1f - progress, 1.45f));
        root.setBackgroundColor(Color.argb(Math.max(0, Math.min(255, bgAlpha)), 11, 15, 21));

        // 2. Melt below-video panel, nav bar, and modern controls away early in the drag.
        float panelAlpha = Math.max(0f, 1f - progress * 2.4f);
        View panel = findViewById(R.id.mobile_below_video_panel);
        if (panel != null) {
            panel.setAlpha(panelAlpha);
            panel.setTranslationY(clamped * 0.28f);
        }
        View nav = findViewById(R.id.mobile_shorts_nav_bar);
        if (nav != null) {
            nav.setAlpha(panelAlpha);
            nav.setTranslationY(clamped * 0.28f);
        }
        View chrome = findViewById(R.id.mobile_modern_chrome);
        if (chrome != null) {
            chrome.setAlpha(panelAlpha);
        }

        // 3. Shrink & glide the live TextureView video smoothly toward the bottom Mini-Player slot.
        float scale = 1f - 0.36f * progress;
        video.setPivotX(video.getWidth() * 0.20f);
        video.setPivotY(0f);
        video.setScaleX(scale);
        video.setScaleY(scale);
        video.setTranslationY(clamped * 0.88f);
        video.setAlpha(1f);
        if (progress > 0.03f) {
            KakashiMotion.clipRounded(video, 12f * progress);
        }
    }

    /** Springs back smoothly to full portrait playback if the user cancels the downward drag. */
    public void cancelInteractiveMinimize() {
        mGlideGeneration++;
        View root = findViewById(R.id.mobile_playback_root);
        View video = getVideoSurfaceContainer();
        View panel = findViewById(R.id.mobile_below_video_panel);
        View nav = findViewById(R.id.mobile_shorts_nav_bar);
        View chrome = findViewById(R.id.mobile_modern_chrome);
        if (root != null) {
            root.setBackgroundColor(Color.BLACK);
        }
        if (panel != null) {
            panel.animate().alpha(1f).translationY(0f).setDuration(165)
                    .setInterpolator(KakashiMotion.SMOOTH_DECEL).start();
        }
        if (nav != null) {
            nav.animate().alpha(1f).translationY(0f).setDuration(165)
                    .setInterpolator(KakashiMotion.SMOOTH_DECEL).start();
        }
        if (chrome != null) {
            chrome.animate().alpha(1f).setDuration(140).start();
        }
        if (video != null) {
            video.animate()
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(175)
                    .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                    .withEndAction(() -> {
                        KakashiMotion.clipRounded(video, 0f);
                        setWindowTranslucent(false);
                    })
                    .start();
        } else {
            setWindowTranslucent(false);
        }
    }

    /**
     * Completes the single-stage glide straight onto the already-visible Mini-Player bar on Home
     * (used for both swipe-down release and Back button minimize).
     */
    private void glideMinimizeToMiniPlayer(float velocityY, Runnable then) {
        View root = findViewById(R.id.mobile_playback_root);
        View video = getVideoSurfaceContainer();
        if (root == null || video == null || root.getHeight() <= 0 || mSlidingDown) {
            then.run();
            return;
        }
        mSlidingDown = true;
        mPendingMinimizeEnd = then;
        final int glideGen = ++mGlideGeneration;
        float density = getResources().getDisplayMetrics().density;
        float rootH = root.getHeight();
        // Target right over the docked Mini-Player bar (just above the 60dp Home bottom nav).
        float targetY = Math.max(0f, rootH - (132f * density) - video.getTop());
        float currentY = video.getTranslationY();
        float remaining = Math.max(0f, targetY - currentY);
        long dur = velocityY > 250f
                ? KakashiMotion.computeFlingDurationMs(remaining, velocityY, 95, 155)
                : MINIMIZE_GLIDE_MS;

        // Clear backdrop immediately so Home + live Mini-Player bar sit directly underneath.
        root.setBackgroundColor(Color.TRANSPARENT);
        View panel = findViewById(R.id.mobile_below_video_panel);
        if (panel != null) {
            panel.animate().alpha(0f).translationY(panel.getTranslationY() + 36f * density)
                    .setDuration(Math.min(110, dur)).start();
        }
        View nav = findViewById(R.id.mobile_shorts_nav_bar);
        if (nav != null) {
            nav.animate().alpha(0f).setDuration(Math.min(100, dur)).start();
        }
        View chrome = findViewById(R.id.mobile_modern_chrome);
        if (chrome != null) {
            chrome.animate().alpha(0f).setDuration(80).start();
        }

        video.setPivotX(video.getWidth() * 0.18f);
        video.setPivotY(0f);
        video.animate().cancel();
        video.animate()
                .translationY(targetY)
                .scaleX(0.42f)
                .scaleY(0.42f)
                .alpha(0f)
                .setDuration(dur)
                .setInterpolator(KakashiMotion.DECEL_QUINT)
                .withEndAction(() -> {
                    if (glideGen != mGlideGeneration) {
                        return; // cancelled by a new video launch or expand before glide finished
                    }
                    mSlidingDown = false;
                    mPendingMinimizeEnd = null;
                    then.run();
                })
                .start();
    }

    /** Fallback close glide when Mini-Player is disabled or player hasn't initialized yet. */
    private void slideDownWithVelocity(float velocityY, Runnable then) {
        beginInteractiveMinimize();
        glideMinimizeToMiniPlayer(velocityY, then);
    }

    /** Play the smooth translucent rise-up once, when expanding back from the Mini-Player bar. */
    private void slideUpIfRequested() {
        resetVisualStateOnly();
        if (!mSlideUpPending) {
            setWindowTranslucent(false);
            return;
        }
        mSlideUpPending = false;
        View root = findViewById(R.id.mobile_playback_root);
        View video = getVideoSurfaceContainer();
        View panel = findViewById(R.id.mobile_below_video_panel);
        View nav = findViewById(R.id.mobile_shorts_nav_bar);
        if (root == null || video == null) {
            setWindowTranslucent(false);
            return;
        }
        final int expandGen = ++mGlideGeneration;
        setWindowTranslucent(true);
        root.post(() -> {
            if (expandGen != mGlideGeneration || mSlidingDown || isFinishing()
                    || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) {
                return;
            }
            int h = root.getHeight();
            if (h <= 0) {
                resetVisualStateOnly();
                setWindowTranslucent(false);
                return;
            }
            root.setBackgroundColor(Color.argb(180, 11, 15, 21));
            video.setPivotX(video.getWidth() * 0.5f);
            video.setPivotY(0f);
            video.setTranslationY(h * 0.10f);
            video.setScaleX(0.96f);
            video.setScaleY(0.96f);
            video.setAlpha(0.85f);
            if (panel != null) {
                panel.setAlpha(0f);
                panel.setTranslationY(h * 0.04f);
                panel.animate().alpha(1f).translationY(0f).setDuration(165)
                        .setInterpolator(KakashiMotion.SMOOTH_DECEL).start();
            }
            if (nav != null) {
                nav.setAlpha(0f);
                nav.animate().alpha(1f).setDuration(165).start();
            }
            video.animate()
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(165)
                    .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                    .withEndAction(() -> {
                        if (expandGen != mGlideGeneration) {
                            return;
                        }
                        resetVisualStateOnly();
                        setWindowTranslucent(false);
                    })
                    .start();
        });
    }

    private void resetVisualStateOnly() {
        View target = getSlideTarget();
        if (target != null) {
            target.animate().cancel();
            target.setTranslationY(0f);
            target.setScaleX(1f);
            target.setScaleY(1f);
            target.setAlpha(1f);
        }
        View root = findViewById(R.id.mobile_playback_root);
        if (root != null) {
            root.setBackgroundColor(Color.BLACK);
        }
        View video = getVideoSurfaceContainer();
        if (video != null) {
            video.animate().cancel();
            video.setTranslationY(0f);
            video.setScaleX(1f);
            video.setScaleY(1f);
            video.setAlpha(1f);
            KakashiMotion.clipRounded(video, 0f);
        }
        View panel = findViewById(R.id.mobile_below_video_panel);
        if (panel != null) {
            panel.animate().cancel();
            panel.setTranslationY(0f);
            panel.setAlpha(1f);
        }
        View nav = findViewById(R.id.mobile_shorts_nav_bar);
        if (nav != null) {
            nav.animate().cancel();
            nav.setTranslationY(0f);
            nav.setAlpha(1f);
        }
        View chrome = findViewById(R.id.mobile_modern_chrome);
        if (chrome != null) {
            chrome.animate().cancel();
            chrome.setAlpha(1f);
        }
    }

    private void resetSlide() {
        mGlideGeneration++;
        mPendingMinimizeEnd = null;
        resetVisualStateOnly();
        setWindowTranslucent(false);
        mSlidingDown = false;
    }

    /** Clears any in-flight drag/minimize scale, alpha, rounded clip, or window translucency on rotation. */
    public void resetVisualTransformsForRotation() {
        boolean interruptedMinimize = mSlidingDown && mPendingMinimizeEnd != null;
        resetSlide();
        if (interruptedMinimize) {
            // Rotation interrupted an in-flight minimize glide before Home was brought forward:
            // roll back the minimized flags cleanly so the player stays active in foreground.
            MiniPlayerState.setMinimised(false);
            if (mMobileFragment != null) {
                mMobileFragment.blockEngine(false);
            }
            getViewManager().addTop(this);
        }
    }

    @SuppressWarnings("deprecation")
    private void suppressSystemTransition() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);
            } else {
                overridePendingTransition(0, 0);
            }
        } catch (RuntimeException ignored) {
            // cosmetic only
        }
    }

    @Override
    protected void onStop() {
        boolean bgSound = getPlayerData().getBackgroundMode() == PlayerData.BACKGROUND_MODE_SOUND;
        boolean engineInit = mMobileFragment != null && mMobileFragment.isEngineInitialized();
        boolean playWhenReady = engineInit && mMobileFragment.getPlayWhenReady();
        if (BackgroundAudioPolicy.shouldBlockEngineOnStop(
                bgSound, engineInit, playWhenReady, isInPipMode(),
                isFinishing(), isChangingConfigurations())) {
            // Proactively block engine teardown across ALL app-leave paths (Home, gesture nav,
            // Recents, quick-switch pill, notification tap, Gaming Sidebar, screen lock) even on
            // Android ROMs where onUserLeaveHint() is skipped or gated by pending-view state.
            mMobileFragment.blockEngine(true);
            if (!MiniPlayerState.isMinimised()) {
                getViewManager().blockTop(this);
            }
        }
        Log.d(TAG_MINI, "player onStop: minimised=" + MiniPlayerState.isMinimised() + " finishing="
                + isFinishing() + " bgSound=" + bgSound + " play=" + playWhenReady
                + " engineBlocked=" + PlaybackPresenter.instance(this).isEngineBlocked()
                + " engineInit=" + PlaybackPresenter.instance(this).isEngineInitialized());
        boolean interruptedMinimize = mSlidingDown && mPendingMinimizeEnd != null;
        resetSlide(); // parked / stopped: never leave the player offset
        if (interruptedMinimize) {
            // App was backgrounded/locked mid-glide before Home was brought forward: roll back
            // the minimised flag so reopening from Recents restores the player instead of looping.
            MiniPlayerState.setMinimised(false);
            if (!bgSound || !playWhenReady) {
                getViewManager().addTop(this);
            }
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        Log.d(TAG_MINI, "player onDestroy: minimised=" + MiniPlayerState.isMinimised() + " finishing=" + isFinishing());
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null) {
            decor.removeCallbacks(mReassertFullscreen);
            decor.setOnSystemUiVisibilityChangeListener(null);
            ViewCompat.setOnApplyWindowInsetsListener(decor, null);
        }
        if (isFinishing() && (sCurrentInstance == null || sCurrentInstance.get() == this)) {
            SleepTimerController.cancel();
        }
        if (sCurrentInstance != null && sCurrentInstance.get() == this) {
            sCurrentInstance = null;
        }
        super.onDestroy();
    }

    /**
     * While minimised the app is not "left" in the Home sense: skip the base class's background
     * handling, which would pin this player as the screen the app reopens to.
     */
    @Override
    public void onUserLeaveHint() {
        if (MiniPlayerState.isMinimised()) {
            return;
        }
        super.onUserLeaveHint();
    }

    private boolean mFinishingForReal;

    /** Finishes a stale parked duplicate cleanly without touching the foreground activity. */
    private void finishDuplicateQuietly() {
        mFinishingForReal = true;
        if (mMobileFragment != null) {
            mMobileFragment.blockEngine(false);
        }
        super.finishReally();
    }

    /**
     * Closing the player (Back with the mini-player off, bar close, PiP dismiss): in single-task
     * mode, Home/Channel/Search already sit in this same task (either directly behind us when
     * expanded, or already in foreground above us when closed from the Mini-Player bar). Suppress
     * the base class's redundant parent relaunch so finishing simply reveals/keeps the live browse
     * screen untouched.
     */
    @Override
    public void finishReally() {
        boolean hasBrowse = MiniPlayerTasks.hasBrowseTask(this);
        Log.d(TAG_MINI, "finishReally(): hasBrowse=" + hasBrowse + " minimised=" + MiniPlayerState.isMinimised());
        SleepTimerController.cancel();
        MiniPlayerState.setMinimised(false);
        getViewManager().blockTop(null);
        if (mMobileFragment != null) {
            // Unblock engine so PlaybackFragment.onFinish() actually releases ExoPlayer now instead
            // of leaving a dying Fragment #1 alive to collide with a newly opened Fragment #2.
            mMobileFragment.blockEngine(false);
        }
        mFinishingForReal = hasBrowse;
        super.finishReally();
        MiniPlayerTasks.syncRecentsVisibility(this, false);
    }

    @Override
    public void startActivity(Intent intent, Bundle options) {
        if (mFinishingForReal
                && (intent.getComponent() == null
                    || !MobilePlaybackActivity.class.getName().equals(intent.getComponent().getClassName()))) {
            return;
        }
        if (intent != null && intent.getComponent() != null
                && getPackageName().equals(intent.getComponent().getPackageName())) {
            String target = intent.getComponent().getClassName();
            if (MiniPlayerTasks.isSingleTaskReusableTarget(target)
                    && (intent.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) == 0) {
                intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            }
        }
        super.startActivity(intent, options);
    }

    /**
     * PIP fix (#33): don't relaunch Home when the player drops into PIP.
     *
     * The shared base launches the parent activity here. On the phone, Home
     * ({@code MobileBrowseActivity}) is {@code singleTask} and already sits at the root of this
     * task, so it is revealed automatically the moment the player pins to a PIP window. Relaunching
     * it races with that task-pinning transition and can clear the player out of the task — the
     * player is destroyed, its engine released, and the pop-up shows Home instead of the video.
     *
     * We still do the one thing {@code startParentView} does that matters here: drop the player
     * from the ViewManager stack, so returning from PIP resolves correctly.
     */
    @Override
    protected void startParentViewOnPip() {
        getViewManager().removeTop(this);
    }

    /**
     * PIP audio-leak fix: stop playback when the PIP window is dismissed (the X).
     *
     * Entering PIP calls {@code blockEngine(true)} so the ExoPlayer survives the activity being
     * stopped — that's what keeps the video playing in the pop-up ({@code maybeReleasePlayer()}
     * deliberately no-ops while the engine is blocked). But closing the PIP window does NOT finish
     * this activity: the overridden {@link PlaybackActivity#finish()} treats a blocked engine as
     * "keep playing", so the activity just parks in the stopped state ({@code onStop} runs with
     * {@code isFinishing() == false} and no {@code onDestroy}) and the blocked engine keeps
     * playing audio behind the now-closed window.
     *
     * The reliable discriminator (verified on device) is the lifecycle state when PIP mode ends:
     * dismissing the window delivers {@code onPictureInPictureModeChanged(false)} while the activity
     * is only CREATED (stopped, not returning to the foreground); expanding PIP back to fullscreen
     * delivers it at STARTED/RESUMED. So on the dismiss case we unblock the engine and finish for
     * real ({@link #finishReally()} releases the now-unblocked player and tears the activity down).
     * Screen-off / Home background audio in {@code BACKGROUND_MODE_SOUND} never enters PIP, so this
     * path doesn't touch it.
     */
    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode);

        if (!isInPictureInPictureMode
                && !getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) {
            if (mMobileFragment != null) {
                mMobileFragment.blockEngine(false);
            }
            finishReally();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // Intercept Back BEFORE PlaybackActivity/Leanback's TV PlayerUIController can swallow it
        // (upstream TV requires 2-3 Back presses to hide controls / exit). On a phone, 1 Back
        // press must immediately: (1) close any open sheet, (2) exit fullscreen back to portrait,
        // or (3) minimize portrait playback to the Mini-Player.
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && !isInPipMode()) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                if (mMobileFragment != null && mMobileFragment.isScreenLocked()) {
                    mMobileFragment.revealLockedUnlockPill();
                } else if (mMobileFragment != null && mMobileFragment.isModernSheetOpen()) {
                    mMobileFragment.closeModernSheet();
                } else if (mMobileFragment != null && mMobileFragment.closeOpenPortraitSheets()) {
                    // closed You / Save-to-playlist sheet
                } else {
                    handleBack("keyevent");
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        // While the overlay is faded out its buttons are still hit-testable (Leanback hides by
        // alpha, not visibility) — consume the tap so it only reveals the controls instead of
        // pressing an invisible button.
        if (mMobileFragment != null && mMobileFragment.interceptPlayerTouch(event)) {
            return true;
        }

        return super.dispatchTouchEvent(event);
    }

    /**
     * Full-screen button (#46, Modern player styles): force landscape from portrait, or portrait
     * from landscape. Once the phone is physically turned to match, rotation goes back to the
     * sensor (if auto-rotate is on), so turning the phone back later works as usual. With
     * auto-rotate off, this button is the only way into landscape, and the forced orientation stays
     * until it's pressed again.
     */
    public void toggleFullscreen() {
        boolean portrait = !isLandscapeOrientation();
        if (mMobileFragment != null) {
            // Vertical video: upright full-screen instead of landscape bars (and back again).
            boolean vertical = mMobileFragment.isVideoVertical();
            VerticalFullscreenPolicy.Action action = VerticalFullscreenPolicy.onFullscreenButton(portrait,
                    vertical, mMobileFragment.isUprightFullscreen());
            Log.d("VerticalFs", "fullscreen tap: " + mMobileFragment.videoSizeDebug() + " vertical=" + vertical
                    + " portrait=" + portrait + " -> " + action);
            switch (action) {
                case ENTER_PORTRAIT_FULL:
                    mMobileFragment.setUprightFullscreen(true);
                    return;
                case EXIT_PORTRAIT_FULL:
                    mMobileFragment.setUprightFullscreen(false);
                    return;
                default:
                    break;
            }
        }
        mForcedOrientation = portrait
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        setRequestedOrientation(mForcedOrientation);
        watchForMatchingOrientation();
    }

    private void watchForMatchingOrientation() {
        stopOrientationWatch();
        if (!isAutoRotateOn()) {
            return; // rotation lock: keep the forced orientation
        }
        mOrientationWatch = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int degrees) {
                if (degrees == ORIENTATION_UNKNOWN) {
                    return;
                }
                boolean physicalLandscape = (degrees >= 60 && degrees <= 120) || (degrees >= 240 && degrees <= 300);
                boolean physicalPortrait = degrees <= 30 || degrees >= 330;
                boolean matches = mForcedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        ? physicalLandscape : physicalPortrait;
                if (matches) {
                    releaseForcedOrientation();
                }
            }
        };
        if (mOrientationWatch.canDetectOrientation()) {
            mOrientationWatch.enable();
        } else {
            mOrientationWatch = null;
        }
    }

    private void releaseForcedOrientation() {
        stopOrientationWatch();
        mForcedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        applyOrientationForCurrentVideo();
    }

    private void stopOrientationWatch() {
        if (mOrientationWatch != null) {
            mOrientationWatch.disable();
            mOrientationWatch = null;
        }
    }

    private boolean isAutoRotateOn() {
        return Settings.System.getInt(getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, 0) == 1;
    }

    /**
     * Hidden system bars over the player (#47): hide them again when focus comes back (shade or a
     * dialog closed) and after a rotation, which doesn't recreate this activity. See
     * {@link ImmersiveBars}. Not a MobileActivity, so this does what MobileActivity does there.
     */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            if (mMobileFragment != null) {
                mMobileFragment.exitBackgroundAudioOnlyIfVisible("windowFocus");
            }
            reapplyFullscreen();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        mCurrentOrientation = newConfig.orientation;
        resetVisualTransformsForRotation();
        syncDisplayMetricsToWindow(newConfig);
        reapplyFullscreen();
        super.onConfigurationChanged(newConfig);
        // MotherActivity.applyCustomConfig() overwrites Resources DisplayMetrics with cached
        // first-orientation portrait dimensions; immediately realign widthPixels/heightPixels.
        syncDisplayMetricsToWindow(newConfig);
        // Re-request insets & re-assert system bar visibility once the new orientation lays out
        // and settles (handles ROMs that re-peek status bars mid-rotation).
        View decor = getWindow().getDecorView();
        ViewCompat.requestApplyInsets(decor);
        decor.removeCallbacks(mReassertFullscreen);
        decor.post(mReassertFullscreen);
        decor.postDelayed(mReassertFullscreen, ROTATION_SETTLE_MS);
    }

    /**
     * Hide the bars again whenever the system reports them showing while the player has focus
     * (#47). Focus is lost while the notification shade or another screen is open, so those are
     * left alone. Bars peeking after a swipe aren't reported, so the swipe still works.
     */
    private void watchSystemBars() {
        View decor = getWindow().getDecorView();
        decor.setOnSystemUiVisibilityChangeListener(visibility -> {
            if (isFullscreenPlayer() && (visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0 && hasWindowFocus()) {
                decor.removeCallbacks(mReassertFullscreen);
                decor.postDelayed(mReassertFullscreen, REHIDE_DELAY_MS);
            }
        });
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(decor, (v, insets) -> {
            if (isFullscreenPlayer() && hasWindowFocus()
                    && (insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.statusBars())
                    || insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars()))) {
                v.removeCallbacks(mReassertFullscreen);
                v.postDelayed(mReassertFullscreen, REHIDE_DELAY_MS);
            }
            return androidx.core.view.ViewCompat.onApplyWindowInsets(v, insets);
        });
    }

    /** True when the player's target/current configuration (or freeform window) is landscape. */
    public boolean isLandscapeOrientation() {
        int orientation = mCurrentOrientation != Configuration.ORIENTATION_UNDEFINED
                ? mCurrentOrientation
                : getResources().getConfiguration().orientation;
        if (isInMultiWindowCompat()) {
            int[] bounds = WindowMetricsSync.readWindowBounds(this);
            return FreeformTouchPolicy.isLandscapeWindow(true, bounds[0], bounds[1], orientation);
        }
        return orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    private boolean isInMultiWindowCompat() {
        return WindowMetricsSync.isInMultiWindow(this);
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode) {
        super.onMultiWindowModeChanged(isInMultiWindowMode);
        if (isInMultiWindowMode) {
            setWindowTranslucent(false);
        }
        syncDisplayMetricsToWindow(null);
        applyOrientationForCurrentVideo();
        reapplyFullscreen();
        if (mMobileFragment != null) {
            mMobileFragment.applyMobileLayout();
        }
    }

    /** True only when watching edge-to-edge fullscreen video (landscape or upright fullscreen). */
    public boolean isFullscreenPlayer() {
        if (isInPipMode() || isInMultiWindowCompat()) {
            return false;
        }
        boolean landscape = isLandscapeOrientation();
        boolean uprightFull = mMobileFragment != null && mMobileFragment.isUprightFullscreen();
        return landscape || uprightFull;
    }

    public void reapplyFullscreen() {
        if (isInPipMode() || isInMultiWindowCompat()) {
            return;
        }
        if (isFullscreenPlayer()) {
            ImmersiveBars.applyFullscreenPlayer(this);
        } else {
            ImmersiveBars.showSystemBarsEdgeToEdge(this);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP
                    && android.os.Build.VERSION.SDK_INT < 30) {
                getWindow().setStatusBarColor(0xFF0B0F15);
                getWindow().setNavigationBarColor(0xFF0B0F15);
            }
        }
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null) {
            ViewCompat.requestApplyInsets(decor);
        }
    }

    /**
     * Keeps Resources DisplayMetrics widthPixels/heightPixels aligned to the real window
     * orientation and keeps density consistent across rotation (countering MotherActivity.initDpi(),
     * which copies cached first-orientation portrait metrics over landscape on every rotation).
     */
    @SuppressWarnings("deprecation")
    private void syncDisplayMetricsToWindow(@Nullable Configuration config) {
        if (isInMultiWindowCompat()) {
            // In Freeform / Split-Screen, never copy MotherActivity's TV-scaled full-screen cache
            // (e.g. 2800x1260 captured during a landscape game); align directly to real window bounds.
            WindowMetricsSync.syncToWindow(this, config);
            return;
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        DisplayMetrics cached = getCachedDisplayMetrics();
        if (cached != null && cached.density > 0f) {
            dm.density = cached.density;
            dm.scaledDensity = cached.scaledDensity;
            dm.densityDpi = cached.densityDpi;
        }
        int orientation = config != null && config.orientation != Configuration.ORIENTATION_UNDEFINED
                ? config.orientation
                : (mCurrentOrientation != Configuration.ORIENTATION_UNDEFINED
                        ? mCurrentOrientation
                        : getResources().getConfiguration().orientation);
        boolean landscape = orientation == Configuration.ORIENTATION_LANDSCAPE;

        int winW = 0;
        int winH = 0;
        if (Build.VERSION.SDK_INT >= 30) {
            Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
            winW = bounds.width();
            winH = bounds.height();
        } else {
            Point p = new Point();
            getWindowManager().getDefaultDisplay().getRealSize(p);
            winW = p.x;
            winH = p.y;
        }
        int[] synced = PlayerRotationPolicy.syncMetricsDimensions(landscape, winW, winH);
        if (synced[0] > 0 && synced[1] > 0) {
            dm.widthPixels = synced[0];
            dm.heightPixels = synced[1];
        }
    }

    private void reassertFullscreen() {
        if (isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) {
            return;
        }
        if (!isInPipMode() && !isInMultiWindowCompat() && isFullscreenPlayer()) {
            ImmersiveBars.reassertFullscreenPlayer(this);
        }
    }

    @Override
    protected void onPause() {
        getSlideTarget().animate().cancel(); // never leave a slide running while paused
        super.onPause();
        stopOrientationWatch();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Safety net: if a minimised player was unexpectedly uncovered without an explicit expand
        // or new-video launch (onNewIntent/onCreate clears minimised), stay minimised and lift
        // the live browse screen back immediately (or move task to back if none exists).
        if (MiniPlayerState.isMinimised() && !mFinishingForReal && !isFinishing()) {
            if (MiniPlayerTasks.bringBrowseForward(this)) {
                // super.onResume() ran PlaybackFragment.onResume() -> blockEngine(false);
                // re-assert the Mini-Player block immediately so the backgrounded player stays alive.
                if (mMobileFragment != null) {
                    mMobileFragment.blockEngine(true);
                }
                return;
            }
            // No browse task exists behind us (e.g. cold external link launch): clear the orphaned
            // minimised state and restore the player cleanly instead of moveTaskToBack() lockout.
            MiniPlayerState.setMinimised(false);
        }
        getViewManager().blockTop(null);
        mCurrentOrientation = getResources().getConfiguration().orientation;
        syncDisplayMetricsToWindow(null);
        mSlidingDown = false;
        MiniPlayerState.setMinimised(false);
        MiniPlayerTasks.syncRecentsVisibility(this, true);
        slideUpIfRequested();
        reapplyFullscreen();
        if (mForcedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            watchForMatchingOrientation();
        }
    }

    void applyOrientationForCurrentVideo() {
        if (isInMultiWindowCompat()) {
            // Preserve Freeform / Gaming Sidebar floating window without forcing host game rotation.
            stopOrientationWatch();
            mForcedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
            return;
        }
        Video video = PlaybackPresenter.instance(this).getVideo();

        if (video != null && video.isShorts) {
            // Shorts are 9:16 — lock to portrait so they fill the screen.
            stopOrientationWatch();
            mForcedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        } else {
            // Regular videos rotate freely: landscape = full-screen, upright = 16:9 strip with
            // the up-next panel below (MobilePlaybackFragment.applyMobileLayout). The manifest
            // lists "orientation" in configChanges, so rotation never recreates the activity
            // (no rebuffer) — the fragment just re-applies constraints.
            // A full-screen button press (#46) keeps its forced orientation across videos.
            setRequestedOrientation(mForcedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    ? mForcedOrientation : ActivityInfo.SCREEN_ORIENTATION_FULL_USER);
        }
    }
}
