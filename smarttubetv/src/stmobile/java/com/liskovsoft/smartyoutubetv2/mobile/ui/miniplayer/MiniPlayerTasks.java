package com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.smartyoutubetv2.mobile.ui.browse.MobileBrowseActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.playback.MobilePlaybackActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.search.MobileSearchActivity;
import com.liskovsoft.smartyoutubetv2.tv.R;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Single-task coordinator for the in-app Mini-Player.
 *
 * All phone screens (Home, Search, Channel, ChannelUploads, Settings, Player) share ONE single
 * Android task. Keeping everything in one task guarantees:
 * 1. Leaving TubeTube to Launcher/another app and returning ALWAYS keeps Home/Channel/Search
 *    directly behind the video — dragging the video down reveals TubeTube live and NEVER drops
 *    out to Launcher.
 * 2. Minimising simply reorders the active browse screen above the parked player inside the same
 *    task via {@code FLAG_ACTIVITY_REORDER_TO_FRONT}.
 * 3. Android Recents (Đa nhiệm) natively shows a single TubeTube card at all times.
 */
public final class MiniPlayerTasks {
    private MiniPlayerTasks() {}

    /** Extra on the expand intent: the player slides up into view (see MobilePlaybackActivity). */
    public static final String EXTRA_EXPAND = "mini_player_expand";

    /** Optional section id delivered to MobileBrowseActivity after minimising from a player nav tab. */
    public static final String EXTRA_TARGET_SECTION = "mini_player_target_section";
    public static final int SECTION_UNCHANGED = Integer.MIN_VALUE;

    private static final List<Class<? extends Activity>> sBrowseStack = new ArrayList<>();
    private static final Map<Class<? extends Activity>, Integer> sInstanceCounts = new HashMap<>();

    /** Records a live browse-family activity (hostsMiniPlayer() == true) in Z-order. */
    public static synchronized void onBrowseActivityCreated(@NonNull Class<? extends Activity> cls) {
        Integer prev = sInstanceCounts.get(cls);
        sInstanceCounts.put(cls, (prev != null ? prev : 0) + 1);
        if (!sBrowseStack.contains(cls)) {
            sBrowseStack.add(cls);
        }
    }

    /** Moves a resumed browse-family activity to the top of the live return stack. */
    public static synchronized void onBrowseActivityResumed(@NonNull Class<? extends Activity> cls) {
        sBrowseStack.remove(cls);
        sBrowseStack.add(cls);
    }

    /** Removes a destroyed browse-family activity only when its last live instance is gone. */
    public static synchronized void onBrowseActivityDestroyed(@NonNull Class<? extends Activity> cls) {
        Integer prev = sInstanceCounts.get(cls);
        int next = prev != null ? prev - 1 : 0;
        if (next <= 0) {
            sInstanceCounts.remove(cls);
            sBrowseStack.remove(cls);
        } else {
            sInstanceCounts.put(cls, next);
        }
    }

    /** Pure decision: activities that must reuse their single instance in the shared task. */
    public static boolean isSingleTaskReusableTarget(@Nullable String className) {
        return MobilePlaybackActivity.class.getName().equals(className)
                || MobileBrowseActivity.class.getName().equals(className)
                || MobileSearchActivity.class.getName().equals(className);
    }

    /** Pure decision: resolves which live browse activity to bring forward when minimising. */
    @Nullable
    static Class<? extends Activity> resolveReturnTarget(List<Class<? extends Activity>> stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        return stack.get(stack.size() - 1);
    }

    /**
     * Pure decision: when a non-Home browse screen finishes while a video is minimised below it,
     * returns the previous live browse screen to lift above the parked player before finishing.
     */
    @Nullable
    static Class<? extends Activity> resolvePreviousBrowseTarget(
            List<Class<? extends Activity>> stack,
            Class<? extends Activity> finishingClass) {
        if (stack == null || stack.isEmpty() || finishingClass == null) {
            return null;
        }
        for (int i = stack.size() - 1; i >= 0; i--) {
            Class<? extends Activity> candidate = stack.get(i);
            if (candidate != null && !candidate.equals(finishingClass)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Pure decision kept for backwards compatibility: in unified single-task mode we never exclude
     * the app's single task from Android Recents.
     */
    static boolean shouldExcludeTaskFromRecents(boolean isPlayerTask,
                                                boolean playerInForeground,
                                                boolean hasBrowseTask,
                                                boolean hasPlayerTask) {
        return false;
    }

    /** Ensures the single app task always remains visible in Android Recents. */
    public static void syncRecentsVisibility(Context context, boolean playerInForeground) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return;
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.AppTask> tasks = am != null ? am.getAppTasks() : null;
            if (tasks == null) {
                return;
            }
            for (ActivityManager.AppTask task : tasks) {
                task.setExcludeFromRecents(false);
            }
        } catch (RuntimeException ignored) {
            // Best-effort OEM compatibility guard.
        }
    }

    /**
     * Safe no-op for task removal in single-task mode (the player shares the task with Home, so we
     * never call finishAndRemoveTask()). Simply makes sure the shared task stays visible in Recents.
     */
    public static void finishPlayerTasks(Context context) {
        syncRecentsVisibility(context, false);
    }

    /** True when at least one browse screen (Home/Search/Channel) is alive behind the player. */
    public static synchronized boolean hasBrowseTask(Context context) {
        return !sBrowseStack.isEmpty();
    }

    /** True when MobileBrowseActivity (Home) is currently alive in the task. */
    public static synchronized boolean hasHomeAlive() {
        return sBrowseStack.contains(MobileBrowseActivity.class);
    }

    /** Expand: bring the parked player back to the top of the same task with no system double-anim. */
    public static void expandPlayer(Context context) {
        MiniPlayerState.setMinimised(false);
        Intent intent = new Intent(context, MobilePlaybackActivity.class)
                .putExtra(EXTRA_EXPAND, true)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            Bundle opts = ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle();
            context.startActivity(intent, opts);
        } else {
            context.startActivity(intent);
        }
    }

    /**
     * Reorders the most recent live browse screen (Home / Channel / Search) above the parked
     * player inside the same task. Returns false only when no browse screen exists yet (e.g. cold
     * launch from an external YouTube URL).
     */
    public static boolean bringBrowseForward(Context context) {
        syncRecentsVisibility(context, false);
        Class<? extends Activity> target;
        synchronized (MiniPlayerTasks.class) {
            target = resolveReturnTarget(sBrowseStack);
        }
        if (target == null) {
            return false;
        }
        // When invoked from a backgrounded sign-in activity (returning from Custom Tabs), lift the
        // app task first so the reorder brings TubeTube back ahead of the browser.
        if (!(context instanceof MobilePlaybackActivity)) {
            moveAppTaskToFront(context);
        }
        return reorderActivityToFront(context, target, SECTION_UNCHANGED, true);
    }

    /**
     * Reorders MobileBrowseActivity (Home) above the parked player (or launches it in the same task
     * if it was not created yet) and delivers {@code targetSectionId} without reloading already-loaded
     * Home content.
     */
    public static void bringHomeForwardForSection(Context context, int targetSectionId) {
        syncRecentsVisibility(context, false);
        reorderActivityToFront(context, MobileBrowseActivity.class, targetSectionId, true);
    }

    /**
     * Called when a non-Home browse activity (Channel, ChannelUploads, Search) is finishing while
     * the player is minimised below it: lifts the previous browse screen above the parked player so
     * finishing never exposes the minimised video.
     */
    public static boolean bringPreviousBrowseBeforeFinish(Activity finishing) {
        if (finishing == null || finishing instanceof MobileBrowseActivity) {
            return false;
        }
        Class<? extends Activity> prev;
        synchronized (MiniPlayerTasks.class) {
            prev = resolvePreviousBrowseTarget(sBrowseStack, finishing.getClass());
        }
        if (prev == null) {
            return false;
        }
        Intent intent = new Intent(finishing, prev)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
                Bundle opts = ActivityOptions.makeCustomAnimation(
                        finishing, R.anim.kakashi_slide_in_left, R.anim.kakashi_slide_out_right).toBundle();
                finishing.startActivity(intent, opts);
            } else {
                finishing.startActivity(intent);
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean reorderActivityToFront(Context context,
                                                  Class<? extends Activity> target,
                                                  int targetSectionId,
                                                  boolean noAnim) {
        if (context == null || target == null) {
            return false;
        }
        Intent intent = new Intent(context, target)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        if (noAnim) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        }
        if (targetSectionId != SECTION_UNCHANGED) {
            intent.putExtra(EXTRA_TARGET_SECTION, targetSectionId);
        }
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        try {
            if (noAnim && Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
                Bundle opts = ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle();
                context.startActivity(intent, opts);
            } else {
                context.startActivity(intent);
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void moveAppTaskToFront(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return;
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.AppTask> tasks = am != null ? am.getAppTasks() : null;
            if (tasks != null && !tasks.isEmpty()) {
                tasks.get(0).moveToFront();
            }
        } catch (RuntimeException ignored) {
        }
    }
}
