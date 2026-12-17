package com.liskovsoft.smartyoutubetv2.mobile.ui.channel;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Regression tests for YouTube-style channel tab classification, ordering, and collapsible header
 * alpha / pull-to-refresh gating.
 */
public class ChannelTabsPolicyTest {

    @Test
    public void standardTabOrderRespectsHideShortsPreference() {
        assertArrayEquals(
                new int[] {
                        ChannelTabsPolicy.TAB_HOME,
                        ChannelTabsPolicy.TAB_VIDEOS,
                        ChannelTabsPolicy.TAB_SHORTS,
                        ChannelTabsPolicy.TAB_LIVE,
                        ChannelTabsPolicy.TAB_PLAYLISTS
                },
                ChannelTabsPolicy.buildStandardTabOrder(false));

        assertArrayEquals(
                new int[] {
                        ChannelTabsPolicy.TAB_HOME,
                        ChannelTabsPolicy.TAB_VIDEOS,
                        ChannelTabsPolicy.TAB_LIVE,
                        ChannelTabsPolicy.TAB_PLAYLISTS
                },
                ChannelTabsPolicy.buildStandardTabOrder(true));

        assertTrue(ChannelTabsPolicy.shouldShowTab(ChannelTabsPolicy.TAB_SHORTS, false));
        assertFalse(ChannelTabsPolicy.shouldShowTab(ChannelTabsPolicy.TAB_SHORTS, true));
        assertTrue(ChannelTabsPolicy.shouldShowTab(ChannelTabsPolicy.TAB_PLAYLISTS, true));
    }

    @Test
    public void classifyGroupMapsEnglishVietnameseAndTypedGroups() {
        // Primary uploads / videos
        assertEquals(ChannelTabsPolicy.TAB_VIDEOS,
                ChannelTabsPolicy.classifyGroup("Videos", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_VIDEOS,
                ChannelTabsPolicy.classifyGroup("Uploads", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_VIDEOS,
                ChannelTabsPolicy.classifyGroup("Video tải lên", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_VIDEOS,
                ChannelTabsPolicy.classifyGroup("", false, false, false));

        // Popular / For You / custom shelves stay on Home instead of replacing Latest Videos
        assertEquals(ChannelTabsPolicy.TAB_HOME,
                ChannelTabsPolicy.classifyGroup("Popular videos", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_HOME,
                ChannelTabsPolicy.classifyGroup("Tải lên phổ biến", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_HOME,
                ChannelTabsPolicy.classifyGroup("For you", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_HOME,
                ChannelTabsPolicy.classifyGroup("Dành cho bạn", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_HOME,
                ChannelTabsPolicy.classifyGroup("Highlights 2026", false, false, false));

        // Shorts
        assertEquals(ChannelTabsPolicy.TAB_SHORTS,
                ChannelTabsPolicy.classifyGroup("Shorts", true, false, false));
        assertEquals(ChannelTabsPolicy.TAB_SHORTS,
                ChannelTabsPolicy.classifyGroup("Shorts", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_SHORTS,
                ChannelTabsPolicy.classifyGroup("Video ngắn", false, false, false));

        // Live
        assertEquals(ChannelTabsPolicy.TAB_LIVE,
                ChannelTabsPolicy.classifyGroup("Live", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_LIVE,
                ChannelTabsPolicy.classifyGroup("Past live streams", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_LIVE,
                ChannelTabsPolicy.classifyGroup("Trực tiếp", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_LIVE,
                ChannelTabsPolicy.classifyGroup("Custom row", false, false, true));

        // Playlists / Releases
        assertEquals(ChannelTabsPolicy.TAB_PLAYLISTS,
                ChannelTabsPolicy.classifyGroup("Created playlists", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_PLAYLISTS,
                ChannelTabsPolicy.classifyGroup("Danh sách phát đã tạo", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_PLAYLISTS,
                ChannelTabsPolicy.classifyGroup("Bản phát hành", false, false, false));
        assertEquals(ChannelTabsPolicy.TAB_PLAYLISTS,
                ChannelTabsPolicy.classifyGroup("Season 1", false, true, false));
    }

    @Test
    public void paramsForTabAreDefinedOnlyForLazyContentTabs() {
        assertNull(ChannelTabsPolicy.paramsForTab(ChannelTabsPolicy.TAB_HOME));
        assertNull(ChannelTabsPolicy.paramsForTab(ChannelTabsPolicy.TAB_SEARCH));
        assertNotNull(ChannelTabsPolicy.paramsForTab(ChannelTabsPolicy.TAB_VIDEOS));
        assertNotNull(ChannelTabsPolicy.paramsForTab(ChannelTabsPolicy.TAB_SHORTS));
        assertNotNull(ChannelTabsPolicy.paramsForTab(ChannelTabsPolicy.TAB_LIVE));
        assertNotNull(ChannelTabsPolicy.paramsForTab(ChannelTabsPolicy.TAB_PLAYLISTS));
    }

    @Test
    public void headerAndToolbarTitleAlphaFadeSmoothlyOnCollapse() {
        assertEquals(1f, ChannelTabsPolicy.computeHeaderAlpha(0, 200), 0.001f);
        assertEquals(0.5f, ChannelTabsPolicy.computeHeaderAlpha(-100, 200), 0.001f);
        assertEquals(0f, ChannelTabsPolicy.computeHeaderAlpha(-200, 200), 0.001f);
        assertEquals(1f, ChannelTabsPolicy.computeHeaderAlpha(0, 0), 0.001f);

        // When header is hidden, toolbar title stays opaque.
        assertEquals(1f, ChannelTabsPolicy.computeToolbarTitleAlpha(false, true, 0, 200), 0.001f);
        // When header is expanded and has a name, toolbar title stays hidden until 45% collapsed.
        assertEquals(0f, ChannelTabsPolicy.computeToolbarTitleAlpha(true, true, 0, 200), 0.001f);
        assertEquals(0f, ChannelTabsPolicy.computeToolbarTitleAlpha(true, true, -90, 200), 0.001f);
        assertTrue(ChannelTabsPolicy.computeToolbarTitleAlpha(true, true, -145, 200) > 0.4f);
        assertEquals(1f, ChannelTabsPolicy.computeToolbarTitleAlpha(true, true, -200, 200), 0.001f);
    }

    @Test
    public void swipeRefreshOnlyEnabledWhenExpandedIdleAndAtTop() {
        assertTrue(ChannelTabsPolicy.shouldEnableSwipeRefresh(0, 0, false));
        assertFalse(ChannelTabsPolicy.shouldEnableSwipeRefresh(-12, 0, false));
        assertFalse(ChannelTabsPolicy.shouldEnableSwipeRefresh(0, 1, false));
        assertFalse(ChannelTabsPolicy.shouldEnableSwipeRefresh(0, 0, true));
    }
}
