package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;

import android.app.Application;

import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;

import java.util.Collections;

/**
 * Regression tests for BugHunter Round 4 Browse L1 cache fixes:
 * - Strong VideoGroup retention in grid L1 Snapshot (prevents WeakReference GC killing pagination)
 * - In-flight SectionPrefetcher never evicts a live fresh Java L1 tab.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class SectionMemoryCacheGuardTest {

    @Test
    public void gridSnapshotRetainsStrongVideoGroupAndPrefetcherDoesNotEvictFreshLiveL1() {
        SectionMemoryCache cache = new SectionMemoryCache();
        long now = 1_000_000L;

        Video liveVideo = new Video();
        liveVideo.videoId = "liveVid1234";
        liveVideo.title = "Live Page 3";
        VideoGroup liveGroup = VideoGroup.from(liveVideo);

        cache.putGrid("acct1", MediaGroup.TYPE_SUBSCRIPTIONS,
                Collections.singletonList(liveVideo), liveGroup, 12345L, null, now);

        // Background prefetcher finishes late with a 1-page stub -> must NOT evict live L1!
        Video stalePrefetch = new Video();
        stalePrefetch.videoId = "prefVid9999";
        cache.putGridOffHeapAndDisk(
                RuntimeEnvironment.getApplication(),
                "acct1",
                MediaGroup.TYPE_SUBSCRIPTIONS,
                "sec_subs_acct1",
                Collections.singletonList(stalePrefetch),
                99999L,
                now + 500L);

        SectionMemoryCache.Snapshot restored = cache.getFresh("acct1", MediaGroup.TYPE_SUBSCRIPTIONS, now + 1_000L);
        assertNotNull("Fresh live Java L1 snapshot must survive late background prefetcher write", restored);
        assertSame("Strong VideoGroup reference must survive L1 save/restore", liveGroup, restored.gridGroup);
        assertEquals("liveVid1234", restored.gridVideos.get(0).videoId);
    }
}
