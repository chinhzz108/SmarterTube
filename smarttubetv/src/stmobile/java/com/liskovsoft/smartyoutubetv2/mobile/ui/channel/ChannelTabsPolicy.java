package com.liskovsoft.smartyoutubetv2.mobile.ui.channel;

import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Pure, Android-runtime-free classification and scroll-collapse policy for the YouTube-style
 * phone Channel screen (Home / Videos / Shorts / Live / Playlists).
 */
public final class ChannelTabsPolicy {
    public static final int TAB_HOME = 0;
    public static final int TAB_VIDEOS = 1;
    public static final int TAB_SHORTS = 2;
    public static final int TAB_LIVE = 3;
    public static final int TAB_PLAYLISTS = 4;
    public static final int TAB_SEARCH = 5;

    /** Standard YouTube browse params for channel tabs (matching BrowseApiHelper). */
    public static final String PARAMS_VIDEOS = "EgZ2aWRlb3PyBgQKAjoA";
    public static final String PARAMS_SHORTS = "EgZzaG9ydHPyBgUKA5oBAA%3D%3D";
    public static final String PARAMS_LIVE = "EgdzdHJlYW1z8gYECgJ6AA%3D%3D";
    public static final String PARAMS_PLAYLISTS = "EglwbGF5bGlzdHPyBgQKAkIA";

    private static final float TOOLBAR_TITLE_FADE_START = 0.45f;

    private ChannelTabsPolicy() {
    }

    public static boolean shouldShowTab(int tabType, boolean hideShorts) {
        return !(hideShorts && tabType == TAB_SHORTS);
    }

    public static int[] buildStandardTabOrder(boolean hideShorts) {
        if (hideShorts) {
            return new int[] { TAB_HOME, TAB_VIDEOS, TAB_LIVE, TAB_PLAYLISTS };
        }
        return new int[] { TAB_HOME, TAB_VIDEOS, TAB_SHORTS, TAB_LIVE, TAB_PLAYLISTS };
    }

    @Nullable
    public static String paramsForTab(int tabType) {
        switch (tabType) {
            case TAB_VIDEOS:
                return PARAMS_VIDEOS;
            case TAB_SHORTS:
                return PARAMS_SHORTS;
            case TAB_LIVE:
                return PARAMS_LIVE;
            case TAB_PLAYLISTS:
                return PARAMS_PLAYLISTS;
            default:
                return null;
        }
    }

    /**
     * Maps an incoming channel {@code VideoGroup} (from YouTube TV or Web browse API) into its
     * canonical YouTube tab bucket. Custom/featured/popular shelves map to {@link #TAB_HOME} so
     * they appear as horizontal rows inside Home instead of cluttering the tab strip or
     * overwriting the primary Latest Videos tab.
     */
    public static int classifyGroup(
            @Nullable String title,
            boolean isShorts,
            boolean isPlaylist,
            boolean isMostlyLive) {
        if (isShorts) {
            return TAB_SHORTS;
        }
        String t = title == null ? "" : title.trim().toLowerCase(Locale.ROOT);
        if (isShortsTitle(t)) {
            return TAB_SHORTS;
        }
        if (isPlaylist || isPlaylistTitle(t)) {
            return TAB_PLAYLISTS;
        }
        if (isMostlyLive || isLiveTitle(t)) {
            return TAB_LIVE;
        }
        if (isHomeFeaturedTitle(t)) {
            return TAB_HOME;
        }
        if (isVideosTitle(t)) {
            return TAB_VIDEOS;
        }
        return TAB_HOME;
    }

    private static boolean isShortsTitle(String t) {
        return t.equals("shorts")
                || t.startsWith("shorts ")
                || t.contains("short video")
                || t.contains("video ngắn");
    }

    private static boolean isPlaylistTitle(String t) {
        return t.contains("playlist")
                || t.contains("danh sách phát")
                || t.contains("releases")
                || t.contains("bản phát hành")
                || t.contains("phát hành")
                || t.contains("album")
                || t.contains("podcast")
                || t.contains("singles")
                || t.contains("đĩa đơn")
                || t.contains("tuyển tập")
                || t.contains("loạt video")
                || t.contains("khóa học")
                || t.contains("courses")
                || t.contains("bộ sưu tập");
    }

    private static boolean isLiveTitle(String t) {
        return t.equals("live")
                || t.startsWith("live ")
                || t.contains("live now")
                || t.contains("past live")
                || t.contains("live stream")
                || t.contains("streams")
                || t.contains("upcoming")
                || t.contains("trực tiếp")
                || t.contains("phát trực tiếp")
                || t.contains("đang phát")
                || t.contains("sắp diễn ra")
                || t.contains("buổi phát");
    }

    private static boolean isHomeFeaturedTitle(String t) {
        return t.contains("popular")
                || t.contains("phổ biến")
                || t.contains("for you")
                || t.contains("dành cho bạn")
                || t.contains("featured")
                || t.contains("nổi bật")
                || t.contains("recommended")
                || t.contains("đề xuất")
                || t.contains("member")
                || t.contains("hội viên")
                || t.contains("home")
                || t.contains("trang chủ");
    }

    private static boolean isVideosTitle(String t) {
        return t.isEmpty()
                || t.equals("videos")
                || t.equals("video")
                || t.equals("uploads")
                || t.equals("tải lên")
                || t.equals("video tải lên")
                || t.equals("recently uploaded")
                || t.equals("mới tải lên")
                || t.equals("latest")
                || t.equals("latest videos")
                || t.equals("mới nhất")
                || t.equals("video mới nhất")
                || t.equals("all videos")
                || t.equals("tất cả video");
    }

    /** Smoothly fades the collapsible channel header from 1 (expanded) to 0 (collapsed). */
    public static float computeHeaderAlpha(int verticalOffset, int totalScrollRange) {
        if (totalScrollRange <= 0) {
            return 1f;
        }
        float collapsed = Math.min(1f, Math.max(0f, Math.abs(verticalOffset) / (float) totalScrollRange));
        return 1f - collapsed;
    }

    /**
     * Fades the pinned toolbar channel title from 0 to 1 during the second half of header
     * collapse so the channel name stays visible once the identity header scrolls off-screen.
     * When the identity header is hidden, the toolbar title stays fully opaque.
     */
    public static float computeToolbarTitleAlpha(
            boolean headerVisible,
            boolean hasHeaderName,
            int verticalOffset,
            int totalScrollRange) {
        if (!headerVisible || !hasHeaderName || totalScrollRange <= 0) {
            return 1f;
        }
        float collapsed = Math.min(1f, Math.max(0f, Math.abs(verticalOffset) / (float) totalScrollRange));
        if (collapsed <= TOOLBAR_TITLE_FADE_START) {
            return 0f;
        }
        return Math.min(1f, (collapsed - TOOLBAR_TITLE_FADE_START) / (1f - TOOLBAR_TITLE_FADE_START));
    }

    /**
     * Pull-to-refresh should only trigger when the collapsible AppBar is fully expanded,
     * the ViewPager2 is idle (not horizontally dragging), and the active page is at the top.
     */
    public static boolean shouldEnableSwipeRefresh(
            int appBarOffset,
            int pagerScrollState,
            boolean childCanScrollUp) {
        return appBarOffset == 0 && pagerScrollState == 0 && !childCanScrollUp;
    }
}
