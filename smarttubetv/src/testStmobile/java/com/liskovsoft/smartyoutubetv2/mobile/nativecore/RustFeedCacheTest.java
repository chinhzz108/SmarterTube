package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RustFeedCacheTest {

    @Test
    public void shelvesPayload_roundTripsThroughTtfcBlob() {
        List<Video> videos = new ArrayList<>();
        Video v1 = new Video();
        v1.videoId = "abc12345678";
        v1.title = "Nhạc Trẻ Remix\tHay Nhất";
        v1.author = "Kênh A";
        v1.secondTitle = "Kênh A • 1.2M views";
        v1.cardImageUrl = "https://i.ytimg.com/vi/abc12345678/hqdefault.jpg";
        v1.badge = "10:25";
        v1.channelId = "UC123";
        v1.percentWatched = 42f;
        v1.isShorts = false;
        videos.add(v1);

        VideoGroup g = VideoGroup.from(videos);
        g.setId(77);
        g.setTitle("Recommended");

        byte[] raw = RustFeedCache.encodeShelvesPayload(Collections.singletonList(g));
        byte[] blob = TubeTubeRustBridge.packFeedBlob(1796870000000L, raw);
        long[] outTs = new long[1];
        byte[] unpacked = TubeTubeRustBridge.unpackFeedBlob(blob, outTs);
        List<VideoGroup> decoded = RustFeedCache.decodeShelvesPayload(unpacked);

        assertEquals(1796870000000L, outTs[0]);
        assertEquals(1, decoded.size());
        assertEquals(77, decoded.get(0).getId());
        assertEquals("Recommended", decoded.get(0).getTitle());
        assertEquals(1, decoded.get(0).getVideos().size());
        Video restored = decoded.get(0).getVideos().get(0);
        assertEquals("abc12345678", restored.videoId);
        assertEquals("Nhạc Trẻ Remix Hay Nhất", restored.title);
        assertEquals("10:25", restored.badge);
        assertEquals(42f, restored.percentWatched, 0.1f);
        assertFalse(restored.isShorts);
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

        byte[] raw = RustFeedCache.encodeFlatVideosPayload(
                Collections.singletonList(v), new long[]{1796871111111L});
        List<RustFeedCache.TimestampedVideo> out = new ArrayList<>();
        RustFeedCache.decodeFlatVideosPayload(raw, out);
        assertEquals(1, out.size());
        assertEquals(1796871111111L, out.get(0).pickedUpAtMs);
        assertEquals("xyz98765432", out.get(0).video.videoId);
        assertTrue("Creator".equals(out.get(0).video.author));
    }
}
