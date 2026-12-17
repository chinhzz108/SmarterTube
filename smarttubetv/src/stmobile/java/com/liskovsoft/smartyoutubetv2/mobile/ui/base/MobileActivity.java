package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer.MiniPlayerBar;
import com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer.MiniPlayerState;
import com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer.MiniPlayerTasks;

import com.liskovsoft.smartyoutubetv2.common.misc.MotherActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileThemePrefs;
import com.liskovsoft.smartyoutubetv2.tv.R;

/**
 * Base for phone (stmobile) activities.
 *
 * Applies the AppCompat phone theme instead of MotherActivity's Leanback TV theme, and
 * restores the device's true display density (MotherActivity scales density for 10-foot
 * TV layouts, which makes everything tiny on a phone).
 *
 * Also forces the activity's {@link Configuration} uiMode bits to match the in-app
 * Theme pref. MotherActivity extends {@link androidx.fragment.app.FragmentActivity}
 * (not AppCompatActivity), so {@code AppCompatDelegate.setDefaultNightMode} does NOT
 * automatically drive uiMode/recreate here - we have to do it ourselves via
 * {@link #attachBaseContext}. SYSTEM leaves the inherited uiMode untouched (so the
 * system Settings -> Display -> Dark mode toggle still drives the app), LIGHT/DARK
 * force the corresponding bit.
 */
public abstract class MobileActivity extends MotherActivity {
    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(applyThemeOverride(newBase));
    }

    private Context applyThemeOverride(Context base) {
        if (base == null) {
            return null;
        }
        MobileThemePrefs.Mode mode = MobileThemePrefs.getMode(base);
        boolean pureBlack = MobileThemePrefs.isPureBlack(base);
        if (mode == MobileThemePrefs.Mode.SYSTEM && !pureBlack) {
            return base; // Inherit whatever uiMode the system gave us.
        }
        Configuration overrideConfig = new Configuration();
        if (pureBlack) {
            // Selects values-round-night (true-black colours). `round` is otherwise unused on
            // phones/tablets, and that directory only matches together with the night bit.
            overrideConfig.screenLayout = base.getResources().getConfiguration().screenLayout
                    | Configuration.SCREENLAYOUT_ROUND_YES;
        }
        if (mode == MobileThemePrefs.Mode.SYSTEM) {
            return base.createConfigurationContext(overrideConfig);
        }
        // setTo(empty) would clobber locale/density - createConfigurationContext merges
        // an empty config with the base, so we only set the bits we want to change.
        int nightBit = (mode == MobileThemePrefs.Mode.DARK)
                ? Configuration.UI_MODE_NIGHT_YES
                : Configuration.UI_MODE_NIGHT_NO;
        // Preserve non-night uiMode bits (e.g. UI_MODE_TYPE_NORMAL) from base.
        int baseUiMode = base.getResources().getConfiguration().uiMode
                & ~Configuration.UI_MODE_NIGHT_MASK;
        overrideConfig.uiMode = baseUiMode | nightBit;
        return base.createConfigurationContext(overrideConfig);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        restoreRealDensity();
        allowLandscapeOnTablets();
        if (showsSystemBars() && !isInMultiWindowCompat()) {
            applyKakashiSystemBars();
        }
    }

    /** Matches status & navigation bar chrome to the Kakashi obsidian / mist palette. */
    private void applyKakashiSystemBars() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return;
        }
        Window window = getWindow();
        if (window == null) {
            return;
        }
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int statusColor = ContextCompat.getColor(this, R.color.brand_primary);
        int navColor = ContextCompat.getColor(this, R.color.kakashi_nav_surface);
        window.setStatusBarColor(statusColor);
        window.setNavigationBarColor(navColor);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            View decor = window.getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (!night) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!night) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            decor.setSystemUiVisibility(flags);
        }
    }

    /** Whether this screen uses the smooth horizontal Kakashi slide transition. */
    protected boolean usesSlideTransition() {
        return true;
    }

    private boolean mLiftedPrevBrowseOnFinish;

    @Override
    public void startActivity(Intent intent, @Nullable Bundle options) {
        if (intent != null && intent.getComponent() != null
                && getPackageName().equals(intent.getComponent().getPackageName())) {
            String target = intent.getComponent().getClassName();
            if (MiniPlayerTasks.isSingleTaskReusableTarget(target)
                    && (intent.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) == 0) {
                intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            }
            if (target.endsWith("MobilePlaybackActivity")) {
                MiniPlayerState.setMinimised(false);
            }
        }
        super.startActivity(intent, options);
        if (usesSlideTransition() && options == null && intent != null
                && intent.getComponent() != null
                && getPackageName().equals(intent.getComponent().getPackageName())) {
            String target = intent.getComponent().getClassName();
            if (target.endsWith("MobilePlaybackActivity")) {
                if (!intent.getBooleanExtra(MiniPlayerTasks.EXTRA_EXPAND, false)) {
                    overridePendingTransition(R.anim.kakashi_player_enter, R.anim.kakashi_player_stay);
                }
            } else if (!target.endsWith("MobileAppDialogActivity")) {
                overridePendingTransition(R.anim.kakashi_slide_in_right, R.anim.kakashi_slide_out_left);
            }
        }
    }

    @Override
    public void finish() {
        boolean liftedPrev = false;
        if (hostsMiniPlayer() && !mLiftedPrevBrowseOnFinish && MiniPlayerState.isMinimised()) {
            mLiftedPrevBrowseOnFinish = true;
            liftedPrev = MiniPlayerTasks.bringPreviousBrowseBeforeFinish(this);
        }
        super.finish();
        if (!liftedPrev && usesSlideTransition() && !isTaskRoot()) {
            overridePendingTransition(R.anim.kakashi_slide_in_left, R.anim.kakashi_slide_out_right);
        }
    }

    private MiniPlayerBar mMiniPlayerBar;

    /** Whether this screen shows the mini-player bar (#96) while a video is minimised. */
    protected boolean hostsMiniPlayer() {
        return false;
    }

    /** Public accessor for process-level lifecycle tracking (see MobileApplication). */
    public final boolean isMiniPlayerHost() {
        return hostsMiniPlayer();
    }

    @Override
    protected void onPostCreate(@Nullable Bundle savedInstanceState) {
        super.onPostCreate(savedInstanceState);
        if (hostsMiniPlayer()) {
            mMiniPlayerBar = MiniPlayerBar.attach(this);
        }
        // After the subclass's setContentView. A no-op unless the OS draws us edge-to-edge (#37).
        if (appliesSystemBarInsets()) {
            SystemBarInsets.apply(this);
        }
    }

    /** Whether {@link SystemBarInsets} pads this activity's content clear of the system bars. */
    protected boolean appliesSystemBarInsets() {
        return true;
    }

    /**
     * Whether this activity forces Android system bars visible. Translucent dialogs/sheets opened
     * over the fullscreen player opt out (via {@code appliesSystemBarInsets() == false}) so they
     * don't re-show status/nav bars behind themselves.
     */
    protected boolean showsSystemBars() {
        return appliesSystemBarInsets();
    }

    /**
     * The content activities (browse/search/channel/sign-in) are locked to portrait in
     * the manifest - the right default on a phone. On a tablet (smallestWidth >= 600dp)
     * we want them to rotate so the {@code values-sw600dp-land} resources (4-column grids)
     * can apply. A runtime {@code setRequestedOrientation} overrides the manifest lock.
     *
     * Guarded on the activity actually being portrait-locked, so activities that opt into
     * {@code screenOrientation="behind"} (the settings dialog, playback) keep their own
     * orientation behaviour untouched.
     */
    private boolean isInMultiWindowCompat() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInMultiWindowMode();
    }

    private void allowLandscapeOnTablets() {
        if (isInMultiWindowCompat()) {
            // Never lock portrait inside Freeform / Gaming Sidebar floating windows or Split-Screen.
            if (getRequestedOrientation() == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            }
            return;
        }
        boolean isTablet = getResources().getConfiguration().smallestScreenWidthDp >= 600;
        if (isTablet && getRequestedOrientation() == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER);
        }
    }

    @Override
    protected boolean isEdgeSlideEnabled() {
        // Phone screens have native system Back & toolbar arrows; Slidr's 18% left-edge zone
        // swallows taps inside compact Freeform / Gaming Sidebar floating windows.
        return false;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        // Sync before super so child fragments reading DisplayMetrics inside onConfigurationChanged
        // see real freeform bounds, and again after super because MotherActivity.applyCustomConfig()
        // overwrites DisplayMetrics with its cached full-screen TV metrics.
        restoreRealDensity(newConfig);
        super.onConfigurationChanged(newConfig);
        restoreRealDensity(newConfig);
    }

    @Override
    public void onMultiWindowModeChanged(boolean isInMultiWindowMode) {
        super.onMultiWindowModeChanged(isInMultiWindowMode);
        restoreRealDensity(null);
        if (isInMultiWindowMode) {
            if (getRequestedOrientation() == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            }
        } else {
            allowLandscapeOnTablets();
            if (showsSystemBars()) {
                ImmersiveBars.showSystemBars(this);
                applyKakashiSystemBars();
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (mMiniPlayerBar != null) {
            mMiniPlayerBar.onStart();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        restoreRealDensity();
        if (mMiniPlayerBar != null) {
            mMiniPlayerBar.onResume();
        }
        if (showsSystemBars() && !isInMultiWindowCompat()) {
            ImmersiveBars.showSystemBars(this);
            applyKakashiSystemBars();
        }
        // Register in the ViewManager activity stack (the TV LeanbackActivity does the same).
        // Without this the stack only tracks TV/Leanback activities, so the player's
        // startParentView() can't see a phone screen as its caller and falls back to Home.
        if (registersInViewStack()) {
            getViewManager().addTop(this);
            // Keep Recents showing only this browse task while browsing (hides parked player task).
            MiniPlayerTasks.syncRecentsVisibility(this, false);
        }
    }

    @Override
    protected void onPause() {
        if (mMiniPlayerBar != null) {
            mMiniPlayerBar.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (mMiniPlayerBar != null) {
            mMiniPlayerBar.onStop();
        }
        super.onStop();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && showsSystemBars() && !isInMultiWindowCompat()) {
            ImmersiveBars.showSystemBars(this);
            applyKakashiSystemBars();
        }
    }

    /**
     * Whether this activity is a navigation destination that belongs in the ViewManager's
     * activity stack. Transient overlays (the settings dialog) return {@code false}: adding them
     * makes them a Back target, so pressing Back on the player would relaunch the just-closed
     * dialog — the player's {@code finishReally() → startParentView()} walks this very stack and
     * would pop to the dialog sitting just under it. Mirrors TV, where AppDialogActivity extends
     * MotherActivity (no addTop), not LeanbackActivity.
     */
    protected boolean registersInViewStack() {
        return true;
    }

    @Override
    protected void initTheme() {
        setTheme(R.style.Theme_SmarterTube_Mobile);
    }

    protected void restoreRealDensity() {
        restoreRealDensity(null);
    }

    protected void restoreRealDensity(@Nullable Configuration config) {
        WindowMetricsSync.syncToWindow(this, config);
    }
}
