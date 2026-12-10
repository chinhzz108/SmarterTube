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
}
