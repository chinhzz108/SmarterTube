package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RustFeedCacheTest {

    @Test
    public void shelvesPayloadV2_roundTripsExactFieldsTenthsPlaylistsAndZeroIds() {
        Video v1 = new Video();
        v1.videoId = "abc12345678";
        v1.title = "Nhạc Trẻ Remix\tHay Nhất";
        v1.author = "Kênh A";
        v1.secondTitle = "Kênh A • 1.2M views";
        v1.cardImageUrl = "https://i.ytimg.com/vi/abc12345678/hqdefault.jpg";
        v1.badge = "10:25";
        v1.channelId = "UC123";
        v1.percentWatched = 0.4f; // tenths precision must not truncate to 0!
        v1.isShorts = false;
        v1.isLive = true;

        // Playlist card with videoId == null must be preserved by Binary v2!
        Video pl = new Video();
        pl.videoId = null;
        pl.playlistId = "PL_test_001";
        pl.title = "Saved Playlist";
        pl.badge = "25 videos";

        VideoGroup g1 = VideoGroup.from(Arrays.asList(v1, pl));
        g1.setId(0);
        g1.setTitle("Shelf Zero A");

        Video v2 = new Video();
        v2.videoId = "def98765432";
        v2.title = "Second Shelf Video";
        VideoGroup g2 = VideoGroup.from(Collections.singletonList(v2));
        g2.setId(0); // second distinct shelf also having id=0 must NOT collide!
        g2.setTitle("Shelf Zero B");

        byte[] raw = RustFeedCache.encodeShelvesPayload(Arrays.asList(g1, g2));
        byte[] blob = TubeTubeRustBridge.packFeedBlob(1796870000000L, raw);
        long[] outTs = new long[1];
        byte[] unpacked = TubeTubeRustBridge.unpackFeedBlob(blob, outTs);
        List<VideoGroup> decoded = RustFeedCache.decodeShelvesPayload(unpacked);

        assertEquals(1796870000000L, outTs[0]);
        assertEquals(2, decoded.size());
        assertEquals("Shelf Zero A", decoded.get(0).getTitle());
        assertEquals("Shelf Zero B", decoded.get(1).getTitle());
        assertEquals(2, decoded.get(0).getVideos().size());

        Video restored = decoded.get(0).getVideos().get(0);
        assertEquals("abc12345678", restored.videoId);
        assertEquals("Nhạc Trẻ Remix\tHay Nhất", restored.title);
        assertEquals("10:25", restored.badge);
        assertEquals(0.4f, restored.percentWatched, 0.01f);
        assertFalse(restored.isShorts);
        assertTrue(restored.isLive);

        Video restoredPl = decoded.get(0).getVideos().get(1);
        assertNull(restoredPl.videoId);
        assertEquals("PL_test_001", restoredPl.playlistId);
        assertEquals("Saved Playlist", restoredPl.title);
    }

    @Test
    public void shelvesPayload_backwardCompatiblyDecodesLegacyTsvFiles() {
        Video v1 = new Video();
        v1.videoId = "abc12345678";
        v1.title = "Nhạc Trẻ Remix\tHay Nhất";
        v1.author = "Kênh A";
        v1.secondTitle = "Kênh A • 1.2M views";
        v1.cardImageUrl = "https://i.ytimg.com/vi/abc12345678/hqdefault.jpg";
        v1.badge = "10:25";
        v1.channelId = "UC123";
        v1.percentWatched = 42f;
        VideoGroup g = VideoGroup.from(Collections.singletonList(v1));
        g.setId(77);
        g.setTitle("Recommended");

        byte[] legacyRaw = RustFeedCache.encodeShelvesPayloadLegacyTsv(Collections.singletonList(g));
        List<VideoGroup> decoded = RustFeedCache.decodeShelvesPayload(legacyRaw);
        assertEquals(1, decoded.size());
        assertEquals(77, decoded.get(0).getId());
        assertEquals("Nhạc Trẻ Remix Hay Nhất", decoded.get(0).getVideos().get(0).title);
        assertEquals(42f, decoded.get(0).getVideos().get(0).percentWatched, 0.1f);
    }

    @Test
    public void flatVideosPayload_roundTripsWithTimestamps() {
        Video v = new Video();
        v.videoId = "xyz98765432";
        v.title = "New Upload";
        v.author = "Creator";
        v.cardImageUrl = "https://i.ytimg.com/vi/xyz98765432/hqdefault.jpg";
        v.badge = "04:10";
        v.channelId = "UC999";
        v.percentWatched = 12.7f;

        byte[] raw = RustFeedCache.encodeFlatVideosPayload(
                Collections.singletonList(v), new long[]{1796871111111L});
        List<RustFeedCache.TimestampedVideo> out = new ArrayList<>();
        RustFeedCache.decodeFlatVideosPayload(raw, out);
        assertEquals(1, out.size());
        assertEquals(1796871111111L, out.get(0).pickedUpAtMs);
        assertEquals("xyz98765432", out.get(0).video.videoId);
        assertEquals(12.7f, out.get(0).video.percentWatched, 0.05f);
        assertTrue("Creator".equals(out.get(0).video.author));
    }
}
