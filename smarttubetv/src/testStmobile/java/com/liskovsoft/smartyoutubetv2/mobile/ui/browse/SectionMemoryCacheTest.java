package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;

import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class SectionMemoryCacheTest {

    @Test
    public void returnsFreshGridSnapshotAndExpiresAfterTtl() {
        SectionMemoryCache cache = new SectionMemoryCache();
        Video v = new Video();
        v.videoId = "abc12345678";
        v.title = "Test";

        long t0 = 1_000_000L;
        cache.putGrid("acct1", MediaGroup.TYPE_SUBSCRIPTIONS, Collections.singletonList(v), 42L, null, t0);

        SectionMemoryCache.Snapshot fresh = cache.getFresh("acct1", MediaGroup.TYPE_SUBSCRIPTIONS, t0 + 60_000L);
        assertNotNull(fresh);
        assertEquals(1, fresh.gridVideos.size());
        assertEquals(42L, fresh.fingerprint);

        SectionMemoryCache.Snapshot expired = cache.getFresh(
                "acct1", MediaGroup.TYPE_SUBSCRIPTIONS, t0 + SectionMemoryCache.DEFAULT_TTL_MS + 1L);
        assertNull(expired);
    }

    @Test
    public void isolatesAccountsAndSupportsShorterHistoryTtl() {
        SectionMemoryCache cache = new SectionMemoryCache();
        Video v = new Video();
        v.videoId = "hist001";

        long t0 = 5_000_000L;
        cache.putGrid("acct1", MediaGroup.TYPE_HISTORY, Collections.singletonList(v), 99L, null, t0);

        assertNull(cache.getFresh("acct2", MediaGroup.TYPE_HISTORY, t0 + 5_000L));
        assertNotNull(cache.getFresh("acct1", MediaGroup.TYPE_HISTORY, t0 + 20_000L));
        assertNull(cache.getFresh("acct1", MediaGroup.TYPE_HISTORY, t0 + SectionMemoryCache.HISTORY_TTL_MS + 5_000L));

        cache.invalidate("acct1", MediaGroup.TYPE_HISTORY);
        assertNull(cache.get("acct1", MediaGroup.TYPE_HISTORY));
    }

    @Test
    public void notificationsNeverUseStaleMemoryTtl() {
        assertEquals(0L, SectionMemoryCache.ttlForSection(MediaGroup.TYPE_NOTIFICATIONS));
        assertEquals(0L, SectionMemoryCache.ttlForSection(MediaGroup.TYPE_PLAYBACK_QUEUE));
    }

    @Test
    public void backwardClockSkewInvalidatesSnapshotInsteadOfKeepingItForever() {
        SectionMemoryCache cache = new SectionMemoryCache();
        Video v = new Video();
        v.videoId = "skew001";
        cache.putGrid("acct1", MediaGroup.TYPE_HOME, Collections.singletonList(v), 11L, null, 2_000_000L);
        assertNull(cache.getFresh("acct1", MediaGroup.TYPE_HOME, 1_999_000L));
    }

    @Test
    public void demotesOlderTabsOffJavaHeapAndRestoresSeamlesslyAfterCompaction() {
        SectionMemoryCache cache = new SectionMemoryCache();
        long t0 = 10_000_000L;
        int[] sections = {
                MediaGroup.TYPE_HOME,
                MediaGroup.TYPE_SUBSCRIPTIONS,
                MediaGroup.TYPE_MUSIC,
                MediaGroup.TYPE_GAMING
        };
        for (int i = 0; i < sections.length; i++) {
            Video v = new Video();
            v.videoId = "vid_sec_" + i;
            v.title = "Title " + i;
            cache.putGrid("acct1", sections[i], Collections.singletonList(v), 100L + i, null, t0);
        }
        // Only MAX_HOT_JAVA_ENTRIES (2) stay on the Java ART Heap; older tabs moved off-heap.
        assertEquals(SectionMemoryCache.MAX_HOT_JAVA_ENTRIES, cache.hotJavaEntryCount());

        // Compact ALL tabs off the Java Heap (as on TRIM_MEMORY_UI_HIDDEN / background MP3).
        cache.compactToOffHeap();
        assertEquals(0, cache.hotJavaEntryCount());

        // Restoring Home (which was demoted off-heap) returns exact data & fingerprint!
        SectionMemoryCache.Snapshot restored = cache.getFresh("acct1", MediaGroup.TYPE_HOME, t0 + 15_000L);
        assertNotNull(restored);
        assertEquals(1, restored.gridVideos.size());
        assertEquals("vid_sec_0", restored.gridVideos.get(0).videoId);
        assertEquals(100L, restored.fingerprint);
        // Expired off-heap entry is rejected via peekMeta without returning stale data.
        assertNull(cache.getFresh("acct1", MediaGroup.TYPE_MUSIC, t0 + SectionMemoryCache.DEFAULT_TTL_MS + 1L));
    }
}
