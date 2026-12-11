package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

/**
 * Pure policy for the Gear-sheet one-tap "Auto-skip intro & sponsors" toggle (backed by
 * SponsorBlock segment skipping).
 *
 * Ensures toggling ON always activates core opening/intro/sponsor categories if the user had
 * previously set all categories to do-nothing, and cleanly determines effective ON/OFF state.
 */
final class AutoSkipPolicy {
    /** Core segment categories skipped when the Gear toggle is turned ON (matches SponsorSegment). */
    static final String[] CORE_SKIP_CATEGORIES = {
            "sponsor",
            "intro",
            "outro",
            "selfpromo",
            "interaction",
            "preview",
            "music_offtopic"
    };

    private AutoSkipPolicy() {
    }

    /** Effective ON state for the current video: globally enabled, channel not excluded, and >=1 skip action active. */
    static boolean isEffectivelyEnabled(boolean globalEnabled,
                                        boolean channelExcluded,
                                        boolean hasActiveSkipAction) {
        return globalEnabled && !channelExcluded && hasActiveSkipAction;
    }

    /** Next toggle state when the user taps the Gear row. */
    static boolean nextStateOnTap(boolean currentlyEffective) {
        return !currentlyEffective;
    }

    /** If turning ON while all categories were set to DO_NOTHING, restore default skip actions. */
    static boolean shouldRestoreDefaultActions(boolean turningOn, boolean hasActiveSkipAction) {
        return turningOn && !hasActiveSkipAction;
    }

    /** If turning ON while all seekbar color markers were cleared, restore default markers. */
    static boolean shouldRestoreDefaultColorMarkers(boolean turningOn, boolean hasColorMarkers) {
        return turningOn && !hasColorMarkers;
    }
}
