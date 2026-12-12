package com.liskovsoft.smartyoutubetv2.mobile.ui.channel;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Regression tests for Channel tab column spans: regular channel video/live/playlist tabs must
 * render 1 full-width video per row on portrait phones so titles stay completely readable,
 * while Shorts tabs keep a compact 3+ column 9:16 grid.
 */
public class ChannelTabsSpanTest {

    @Test
    public void phonePortraitChannelVideosUseOneColumnPerRow() {
        assertEquals(1, ChannelTabsAdapter.resolveSpanForTab(1, false));
        // Shorts tab stays compact 3-column vertical grid even when regular videos are 1/row.
        assertEquals(3, ChannelTabsAdapter.resolveSpanForTab(1, true));
    }

    @Test
    public void phoneLandscapeAndTabletsScaleCleanly() {
        assertEquals(2, ChannelTabsAdapter.resolveSpanForTab(2, false));
        assertEquals(3, ChannelTabsAdapter.resolveSpanForTab(2, true));
        assertEquals(3, ChannelTabsAdapter.resolveSpanForTab(3, false));
        assertEquals(4, ChannelTabsAdapter.resolveSpanForTab(3, true));
        assertEquals(4, ChannelTabsAdapter.resolveSpanForTab(4, false));
        assertEquals(6, ChannelTabsAdapter.resolveSpanForTab(4, true));
    }
}
