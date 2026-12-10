package com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide "the player is minimised to the bar" flag (#96). Derived live, never persisted.
 * Notifies registered MiniPlayerBars immediately so the bar appears in-place on Home with zero
 * polling delay as the video finishes gliding down onto it.
 */
public final class MiniPlayerState {
    private static volatile boolean sMinimised;
    private static final CopyOnWriteArrayList<Runnable> sListeners = new CopyOnWriteArrayList<>();
    private static final Handler sMain = new Handler(Looper.getMainLooper());

    private MiniPlayerState() {}

    public static boolean isMinimised() {
        return sMinimised;
    }

    public static void setMinimised(boolean minimised) {
        boolean changed = sMinimised != minimised;
        sMinimised = minimised;
        if (changed) {
            notifyListeners();
        }
    }

    public static void addListener(Runnable listener) {
        if (listener != null) {
            sListeners.addIfAbsent(listener);
        }
    }

    public static void removeListener(Runnable listener) {
        if (listener != null) {
            sListeners.remove(listener);
        }
    }

    private static void notifyListeners() {
        if (sListeners.isEmpty()) {
            return;
        }
        Runnable dispatch = () -> {
            for (Runnable r : sListeners) {
                r.run();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch.run();
        } else {
            sMain.post(dispatch);
        }
    }
}
