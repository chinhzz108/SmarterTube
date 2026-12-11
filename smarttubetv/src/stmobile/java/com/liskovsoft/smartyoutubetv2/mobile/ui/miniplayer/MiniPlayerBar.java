package com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.bumptech.glide.Glide;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.views.PlaybackView;
import com.liskovsoft.smartyoutubetv2.common.app.views.ViewManager;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.KakashiMotion;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.SwipePhysicsPolicy;
import com.liskovsoft.smartyoutubetv2.mobile.ui.playback.MobilePlaybackFragment;
import com.liskovsoft.smartyoutubetv2.mobile.ui.playback.ModernSeekBar;
import com.liskovsoft.smartyoutubetv2.tv.R;

/**
 * Kakashi Mini-Player bar docked cleanly above the Bottom Navigation Bar on Home (via
 * {@code R.id.mini_player_slot}) or at the bottom of Search/Channel screens while a video is
 * minimised. Supports buttery interactive touch gestures:
 * - Tap or swipe UP -> expand smoothly back into the player
 * - Swipe LEFT or RIGHT -> slide off with fade + haptic tick to close playback
 */
public final class MiniPlayerBar {
    private static final long POLL_MS = 500;

    private final Activity mActivity;
    private final View mRoot;
    private final ImageView mPoster;
    private final TextView mTitle;
    private final TextView mChannel;
    private final ProgressBar mProgress;
    private final ImageButton mPlayPause;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mPoll = this::poll;
    private final Runnable mStateListener = this::onStateChanged;
    private String mPosterUrl;
    private boolean mVisible;
    private boolean mResumed;
    private VelocityTracker mTouchVelocity;

    private MiniPlayerBar(Activity activity, View root) {
        mActivity = activity;
        mRoot = root;
        mPoster = root.findViewById(R.id.mini_player_poster);
        mTitle = root.findViewById(R.id.mini_player_title);
        mChannel = root.findViewById(R.id.mini_player_channel);
        mProgress = root.findViewById(R.id.mini_player_progress);
        mPlayPause = root.findViewById(R.id.mini_player_play_pause);

        KakashiMotion.clipRounded(mRoot, 16f);
        KakashiMotion.clipRounded(mPoster, 10f);
        mPlayPause.setOnClickListener(v -> {
            KakashiMotion.hapticTick(v);
            KakashiMotion.popBounce(v);
            togglePlayback();
        });
        root.findViewById(R.id.mini_player_close).setOnClickListener(v -> {
            KakashiMotion.hapticTick(v);
            close();
        });
        attachSwipeGestures();
    }

    /**
     * Mount the mini-player bar into {@code R.id.mini_player_slot} (above the Home bottom nav) if
     * available; otherwise re-parent the activity's content into [content, bar].
     */
    public static MiniPlayerBar attach(Activity activity) {
        ViewGroup slot = activity.findViewById(R.id.mini_player_slot);
        if (slot != null) {
            View bar = LayoutInflater.from(activity).inflate(R.layout.mobile_mini_player, slot, false);
            slot.addView(bar);
            return new MiniPlayerBar(activity, bar);
        }

        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null || content.getChildCount() == 0) {
            return null;
        }
        View screen = content.getChildAt(0);
        content.removeView(screen);

        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(screen, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        View bar = LayoutInflater.from(activity).inflate(R.layout.mobile_mini_player, column, false);
        column.addView(bar);
        content.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return new MiniPlayerBar(activity, bar);
    }

    private void attachSwipeGestures() {
        final int slop = ViewConfiguration.get(mActivity).getScaledTouchSlop();
        final float density = mActivity.getResources().getDisplayMetrics().density;

        mRoot.setOnTouchListener(new View.OnTouchListener() {
            private float mDownRawX;
            private float mDownRawY;
            private float mOriginRawX;
            private float mOriginRawY;
            private int mMode; // 0 = tap/undecided, 1 = horizontal dismiss, 2 = vertical expand

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        resetVelocity();
                        mTouchVelocity = VelocityTracker.obtain();
                        addRaw(e);
                        mDownRawX = e.getRawX();
                        mDownRawY = e.getRawY();
                        mMode = 0;
                        mRoot.animate().cancel();
                        return true;

                    case MotionEvent.ACTION_MOVE: {
                        addRaw(e);
                        float dx = e.getRawX() - mDownRawX;
                        float dy = e.getRawY() - mDownRawY;
                        if (mMode == 0) {
                            if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                                mMode = 1;
                                mOriginRawX = e.getRawX();
                            } else if (-dy > slop && Math.abs(dy) > Math.abs(dx) * 1.15f) {
                                mMode = 2;
                                mOriginRawY = e.getRawY();
                            }
                        }
                        if (mMode == 1) {
                            float tx = e.getRawX() - mOriginRawX;
                            mRoot.setTranslationX(tx);
                            int w = Math.max(mRoot.getWidth(), 1);
                            float fade = Math.max(0.15f, 1f - Math.abs(tx) / (w * 0.65f));
                            mRoot.setAlpha(fade);
                            return true;
                        }
                        if (mMode == 2) {
                            float ty = e.getRawY() - mOriginRawY;
                            // Soft upward lift under thumb before expanding.
                            float lift = ty < 0f ? KakashiMotion.applyRubberBand(ty, 48f * density) : 0f;
                            mRoot.setTranslationY(lift);
                            return true;
                        }
                        return true;
                    }

                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        float vx = 0f;
                        float vy = 0f;
                        if (mTouchVelocity != null) {
                            addRaw(e);
                            mTouchVelocity.computeCurrentVelocity(1000);
                            vx = mTouchVelocity.getXVelocity();
                            vy = mTouchVelocity.getYVelocity();
                        }
                        resetVelocity();

                        if (e.getActionMasked() == MotionEvent.ACTION_UP && mMode == 0) {
                            KakashiMotion.hapticTick(mRoot);
                            expand();
                            return true;
                        }
                        if (mMode == 1) {
                            float dx = mRoot.getTranslationX();
                            int w = Math.max(mRoot.getWidth(), 1);
                            int action = e.getActionMasked() == MotionEvent.ACTION_UP
                                    ? SwipePhysicsPolicy.decideMiniPlayerGesture(dx, 0f, vx, vy, w, density, true)
                                    : SwipePhysicsPolicy.MINI_STAY;
                            if (action == SwipePhysicsPolicy.MINI_DISMISS) {
                                KakashiMotion.hapticTick(mRoot);
                                float targetX = dx >= 0f ? w : -w;
                                long dur = KakashiMotion.computeFlingDurationMs(Math.abs(targetX - dx), vx, 110, 200);
                                mRoot.animate()
                                        .translationX(targetX)
                                        .alpha(0f)
                                        .setDuration(dur)
                                        .setInterpolator(KakashiMotion.DECEL_QUINT)
                                        .withEndAction(() -> {
                                            mRoot.setTranslationX(0f);
                                            mRoot.setAlpha(1f);
                                            close();
                                        })
                                        .start();
                            } else {
                                mRoot.animate()
                                        .translationX(0f)
                                        .alpha(1f)
                                        .setDuration(200)
                                        .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                                        .start();
                            }
                            mMode = 0;
                            return true;
                        }
                        if (mMode == 2) {
                            float rawDy = e.getRawY() - mOriginRawY;
                            int w = Math.max(mRoot.getWidth(), 1);
                            int action = e.getActionMasked() == MotionEvent.ACTION_UP
                                    ? SwipePhysicsPolicy.decideMiniPlayerGesture(0f, rawDy, vx, vy, w, density, false)
                                    : SwipePhysicsPolicy.MINI_STAY;
                            mRoot.animate()
                                    .translationY(0f)
                                    .setDuration(180)
                                    .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                                    .start();
                            if (action == SwipePhysicsPolicy.MINI_EXPAND) {
                                KakashiMotion.hapticTick(mRoot);
                                expand();
                            }
                            mMode = 0;
                            return true;
                        }
                        if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                            mRoot.animate().cancel();
                            mRoot.setTranslationX(0f);
                            mRoot.setTranslationY(0f);
                            mRoot.setAlpha(1f);
                        }
                        mMode = 0;
                        return true;
                    }
                    default:
                        return false;
                }
            }

            private void addRaw(MotionEvent ev) {
                if (mTouchVelocity == null) return;
                MotionEvent copy = MotionEvent.obtain(ev);
                copy.setLocation(ev.getRawX(), ev.getRawY());
                mTouchVelocity.addMovement(copy);
                copy.recycle();
            }
        });
    }

    private void resetVelocity() {
        if (mTouchVelocity != null) {
            mTouchVelocity.recycle();
            mTouchVelocity = null;
        }
    }

    public void onStart() {
        MiniPlayerState.addListener(mStateListener);
        refresh(true);
    }

    public void onResume() {
        mResumed = true;
        MiniPlayerState.addListener(mStateListener);
        mHandler.removeCallbacks(mPoll);
        poll();
    }

    public void onPause() {
        mResumed = false;
        mHandler.removeCallbacks(mPoll);
    }

    public void onStop() {
        MiniPlayerState.removeListener(mStateListener);
        mHandler.removeCallbacks(mPoll);
        resetVelocity();
        mRoot.animate().cancel();
        mRoot.setTranslationX(0f);
        mRoot.setTranslationY(0f);
        mRoot.setAlpha(1f);
    }

    private void onStateChanged() {
        refresh(true);
        if (mResumed && MiniPlayerState.isMinimised()) {
            mHandler.removeCallbacks(mPoll);
            mHandler.postDelayed(mPoll, POLL_MS);
        }
    }

    private void poll() {
        refresh(false);
        if (mResumed && MiniPlayerState.isMinimised()) {
            mHandler.postDelayed(mPoll, POLL_MS);
        }
    }

    private void refresh(boolean instant) {
        PlaybackPresenter presenter = PlaybackPresenter.instance(mActivity);
        PlaybackView view = presenter.getView();
        Video video = presenter.getVideo();
        boolean initialized = view != null && view.isEngineInitialized();
        boolean minimised = MiniPlayerState.isMinimised();

        if (MiniPlayerPolicy.isStale(minimised, view != null, initialized)) {
            MiniPlayerState.setMinimised(false);
            minimised = false;
        }
        if (!MiniPlayerPolicy.shouldShowBar(minimised, video != null, view != null, initialized)) {
            mVisible = false;
            mRoot.setVisibility(View.GONE);
            return;
        }

        if (!mVisible) {
            mVisible = true;
            mRoot.animate().cancel();
            mRoot.setTranslationX(0f);
            mRoot.setVisibility(View.VISIBLE);
            if (instant) {
                mRoot.setTranslationY(0f);
                mRoot.setAlpha(1f);
            } else {
                float liftPx = 14f * mActivity.getResources().getDisplayMetrics().density;
                mRoot.setTranslationY(liftPx);
                mRoot.setAlpha(0f);
                mRoot.animate()
                        .translationY(0f)
                        .alpha(1f)
                        .setDuration(200)
                        .setInterpolator(KakashiMotion.SMOOTH_DECEL)
                        .start();
            }
        } else {
            mRoot.setVisibility(View.VISIBLE);
        }

        String title = video.getTitleFull() != null ? video.getTitleFull() : video.getTitle();
        mTitle.setText(title != null ? title : "");
        mChannel.setText(video.getAuthor() != null ? video.getAuthor() : "");
        mPlayPause.setImageResource(view.getPlayWhenReady() ? R.drawable.ic_mini_pause : R.drawable.ic_mini_play);
        long duration = view.getDurationMs();
        long position = view.getPositionMs();
        mProgress.setProgress(duration > 0 ? (int) (1000L * Math.max(0L, position) / duration) : 0);
        long buffered = view instanceof MobilePlaybackFragment
                ? ((MobilePlaybackFragment) view).getBufferedPositionMs() : 0L;
        mProgress.setSecondaryProgress(
                ModernSeekBar.computeBufferedProgress(position, buffered, duration, 1000));

        String url = video.cardImageUrl != null ? video.cardImageUrl : video.bgImageUrl;
        if (url == null && video.videoId != null) {
            url = "https://i.ytimg.com/vi/" + video.videoId + "/mqdefault.jpg";
        }
        if (url != null && !url.equals(mPosterUrl)) {
            mPosterUrl = url;
            float d = mActivity.getResources().getDisplayMetrics().density;
            Glide.with(mActivity).load(url)
                    .format(com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565)
                    .override(Math.round(72f * d), Math.round(44f * d))
                    .dontAnimate()
                    .centerCrop()
                    .into(mPoster);
        }
    }

    private void expand() {
        MiniPlayerTasks.expandPlayer(mActivity);
    }

    private void togglePlayback() {
        PlaybackView view = PlaybackPresenter.instance(mActivity).getView();
        if (view != null) {
            view.setPlayWhenReady(!view.getPlayWhenReady());
            refresh(true);
        }
    }

    private void close() {
        PlaybackView view = PlaybackPresenter.instance(mActivity).getView();
        MiniPlayerState.setMinimised(false);
        mVisible = false;
        mRoot.setVisibility(View.GONE);
        mPosterUrl = null;
        if (!mActivity.isFinishing()
                && (android.os.Build.VERSION.SDK_INT < 17 || !mActivity.isDestroyed())) {
            Glide.with(mActivity).clear(mPoster);
        }
        mPoster.setImageDrawable(null);
        if (view != null) {
            view.blockEngine(false);
            view.finishReally();
        }
        MiniPlayerTasks.syncRecentsVisibility(mActivity, false);
        ViewManager.instance(mActivity).addTop(mActivity);
    }
}
