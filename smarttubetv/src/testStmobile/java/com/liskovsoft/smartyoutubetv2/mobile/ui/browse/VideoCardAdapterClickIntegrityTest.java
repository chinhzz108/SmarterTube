package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;

import java.util.Arrays;

/**
 * Regression tests ensuring tapping a video card ALWAYS opens the exact video the user saw
 * under their finger — even if a background Stale-While-Revalidate (SWR) feed refresh swaps
 * the adapter slot between ACTION_DOWN and ACTION_UP.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class VideoCardAdapterClickIntegrityTest {

    private static Video makeVideo(String videoId, String title) {
        Video v = new Video();
        v.videoId = videoId;
        v.title = title;
        return v;
    }

    @Test
    public void midTapSwrSwapStillOpensPressedVideo() {
        Video cachedA = makeVideo("vidA", "Video A");
        Video liveSwappedX = makeVideo("vidX", "Completely Different Video X");

        // User pressed Video A, then SWR replaced slot 0 with Video X before click fired.
        Video resolved = VideoCardAdapter.resolveClickedVideo(cachedA, liveSwappedX, liveSwappedX);
        assertSame(cachedA, resolved);
        assertEquals("vidA", resolved.videoId);
    }

    @Test
    public void sameVideoHydrationReturnsFreshLiveInstance() {
        Video stubA = makeVideo("vidA", "Video A (cached)");
        Video hydratedA = makeVideo("vidA", "Video A (live hydrated)");

        // SWR hydrated slot 0 with the SAME videoId -> safely upgrades to live object.
        Video resolved = VideoCardAdapter.resolveClickedVideo(stubA, stubA, hydratedA);
        assertSame(hydratedA, resolved);
    }

    @Test
    public void staleBoundVideoProtectsWhenAdapterMutatedWithoutTouchDown() {
        Video boundA = makeVideo("vidA", "Video A");
        Video mutatedB = makeVideo("vidB", "Video B");

        Video resolved = VideoCardAdapter.resolveClickedVideo(null, boundA, mutatedB);
        assertSame(boundA, resolved);
    }

    @Test
    public void sameVideoIdentityHandlesVideoPlaylistAndChannelCards() {
        Video v1 = makeVideo("abc", "t1");
        Video v2 = makeVideo("abc", "t2");
        Video v3 = makeVideo("xyz", "t3");

        assertTrue(VideoCardAdapter.sameVideoIdentity(v1, v2));
        assertFalse(VideoCardAdapter.sameVideoIdentity(v1, v3));

        Video p1 = new Video();
        p1.playlistId = "PL123";
        Video p2 = new Video();
        p2.playlistId = "PL123";
        Video p3 = new Video();
        p3.playlistId = "PL999";
        assertTrue(VideoCardAdapter.sameVideoIdentity(p1, p2));
        assertFalse(VideoCardAdapter.sameVideoIdentity(p1, p3));
    }

    @Test
    public void matchesPrefixRejectsReorderedNonContinuationList() {
        VideoCardAdapter adapter = new VideoCardAdapter(360, null, null);
        Video a = makeVideo("a", "A");
        Video b = makeVideo("b", "B");
        Video c = makeVideo("c", "C");
        adapter.setVideos(Arrays.asList(a, b));
        assertTrue(adapter.matchesPrefix(Arrays.asList(a, b, c)));
        assertFalse(adapter.matchesPrefix(Arrays.asList(c, b, a)));
        assertFalse(adapter.matchesPrefix(Arrays.asList(a)));
    }
}
