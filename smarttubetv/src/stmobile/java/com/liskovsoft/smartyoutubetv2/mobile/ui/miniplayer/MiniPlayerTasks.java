package com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;

import com.liskovsoft.smartyoutubetv2.mobile.ui.browse.MobileBrowseActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.playback.MobilePlaybackActivity;

import java.util.List;

/**
 * The player lives in its own task (taskAffinity in the manifest) so it can stay parked while the
 * browse screens are used (#96). These helpers find the other (browse) task, bring it forward, and
 * keep Android Recents showing at most ONE TubeTube entry at all times (never splitting into two
 * duplicate app cards in portrait, fullscreen, or mini-player mode).
 */
public final class MiniPlayerTasks {
    private MiniPlayerTasks() {}

    /** Pure decision: whether a given task should be hidden from Android Recents. */
    static boolean shouldExcludeTaskFromRecents(boolean isPlayerTask,
                                                boolean playerInForeground,
                                                boolean hasBrowseTask,
                                                boolean hasPlayerTask) {
        if (!hasBrowseTask || !hasPlayerTask) {
            // Only one task exists (e.g. normal browse or opened directly from an external link):
            // never hide the lone task from Recents.
            return false;
        }
        // Both browse and player tasks exist: show ONLY the active foreground one so Android
        // Recents (Đa nhiệm) never displays two duplicate TubeTube app cards.
        return playerInForeground ? !isPlayerTask : isPlayerTask;
    }

    private static boolean isPlayerTask(ActivityManager.AppTask task) {
        try {
            ActivityManager.RecentTaskInfo info = task.getTaskInfo();
            Intent base = info != null ? info.baseIntent : null;
            ComponentName root = base != null ? base.getComponent() : null;
            return root != null && MobilePlaybackActivity.class.getName().equals(root.getClassName());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Ensures Android Recents displays only a single TubeTube card:
     * - While watching a video (portrait or fullscreen): shows the player task, hides the browse task.
     * - While browsing (including with Mini-Player parked): shows the browse task, hides the player task.
     */
    public static void syncRecentsVisibility(Context context, boolean playerInForeground) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return;
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.AppTask> tasks = am != null ? am.getAppTasks() : null;
            if (tasks == null || tasks.isEmpty()) {
                return;
            }
            boolean hasBrowse = false;
            boolean hasPlayer = false;
            for (ActivityManager.AppTask task : tasks) {
                if (isPlayerTask(task)) {
                    hasPlayer = true;
                } else {
                    hasBrowse = true;
                }
            }
            for (ActivityManager.AppTask task : tasks) {
                boolean exclude = shouldExcludeTaskFromRecents(
                        isPlayerTask(task), playerInForeground, hasBrowse, hasPlayer);
                task.setExcludeFromRecents(exclude);
            }
        } catch (RuntimeException ignored) {
            // Best-effort OEM compatibility guard.
        }
    }

    /** Removes any lingering player task snapshot from Recents once playback finishes for real. */
    public static void finishPlayerTasks(Context context) {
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
                if (isPlayerTask(task)) {
                    task.setExcludeFromRecents(true);
                    task.finishAndRemoveTask();
                } else {
                    task.setExcludeFromRecents(false);
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    /** The app's browse task (any task whose root is not the player), or null when there is none. */
    private static ActivityManager.AppTask findBrowseTask(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return null; // getAppTasks() is API 21 (#116)
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.AppTask> tasks = am != null ? am.getAppTasks() : null;
            if (tasks == null) {
                return null;
            }
            for (ActivityManager.AppTask task : tasks) {
                if (!isPlayerTask(task)) {
                    return task;
                }
            }
        } catch (RuntimeException e) {
            // Task lookup is best effort; callers fall back to starting Home.
        }
        return null;
    }

    public static boolean hasBrowseTask(Context context) {
        return findBrowseTask(context) != null;
    }

    /** Extra on the expand intent: the player slides up into view (see MobilePlaybackActivity). */
    public static final String EXTRA_EXPAND = "mini_player_expand";

    /** Expand: bring the (parked) player to the front; it animates itself in without system double-transition. */
    public static void expandPlayer(Context context) {
        Intent intent = new Intent(context, MobilePlaybackActivity.class).putExtra(EXTRA_EXPAND, true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            Bundle opts = ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle();
            context.startActivity(intent, opts);
        } else {
            context.startActivity(intent);
        }
    }

    /** Bring the browse task to the front as it was left. False when there is none. */
    public static boolean bringBrowseForward(Context context) {
        syncRecentsVisibility(context, false);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            // No task list on Android 4.4: Home is singleTask, so starting it brings its task forward.
            context.startActivity(new Intent(context, MobileBrowseActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        }
        ActivityManager.AppTask task = findBrowseTask(context);
        if (task == null) {
            return false;
        }
        try {
            task.moveToFront();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
