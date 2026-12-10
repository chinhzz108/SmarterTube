package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TubeTubeRustBridgeTest {

    @Test
    public void foldText_stripsVietnameseDiacriticsAndDStroke() {
        assertEquals("toc do phat & phu de tieng viet dep",
                TubeTubeRustBridge.foldText("Tốc độ phát & Phụ đề Tiếng Việt Đẹp"));
        assertEquals("cap nhat phien ban",
                TubeTubeRustBridge.foldText("Cập nhật phiên bản"));
    }

    @Test
    public void scoreSettingsBatch_matchesVietnameseWithoutAccentsAndTypos() {
        String[] titles = {"Phụ đề", "Video quality", "Cập nhật ứng dụng"};
        String[] contexts = {"Trình phát", "Player", "Cài đặt"};
        String[] summaries = {"Tiếng Việt", "1080p", "v1.0.10"};
        String[] extras = {"", "720p 1080p 4K", ""};

        int[] vnScores = TubeTubeRustBridge.scoreSettingsBatch(titles, contexts, summaries, extras, "phu de");
        assertEquals(0, vnScores[0]);
        assertEquals(-1, vnScores[1]);
        assertEquals(-1, vnScores[2]);

        int[] typoScores = TubeTubeRustBridge.scoreSettingsBatch(titles, contexts, summaries, extras, "qualiti");
        assertEquals(-1, typoScores[0]);
        assertEquals(4, typoScores[1]);
        assertEquals(-1, typoScores[2]);
    }

    @Test
    public void filterDedupIndices_dropsShortsAndDuplicatesPreservingOrder() {
        String[] ids = {"a1", "s1", "a2", "a1", "", "a3", ""};
        boolean[] shorts = {false, true, false, false, false, false, false};

        assertArrayEquals(new int[]{0, 2, 4, 5, 6},
                TubeTubeRustBridge.filterDedupIndices(ids, shorts, true));
        assertArrayEquals(new int[]{0, 1, 2, 4, 5, 6},
                TubeTubeRustBridge.filterDedupIndices(ids, shorts, false));
    }

    @Test
    public void rubberBand_isMonotonicSymmetricAndBounded() {
        float r1 = TubeTubeRustBridge.rubberBand(40f, 100f);
        float r2 = TubeTubeRustBridge.rubberBand(400f, 100f);
        assertTrue(r1 > 0f && r1 < r2 && r2 < 100f);
        assertEquals(-r1, TubeTubeRustBridge.rubberBand(-40f, 100f), 0.0001f);
    }

    @Test
    public void scanRichLinks_extractsUrlHashtagAndTimestamp() {
        String text = "Watch 02:35 https://youtu.be/dQw4w9WgXcQ. #Kakashi";
        int[] quads = TubeTubeRustBridge.scanRichLinks(text, true);
        assertEquals(3 * 4, quads.length);
        boolean hasUrl = false, hasTag = false, hasTs = false;
        for (int i = 0; i < quads.length; i += 4) {
            if (quads[i] == TubeTubeRustBridge.LINK_TYPE_URL) {
                assertEquals("https://youtu.be/dQw4w9WgXcQ", text.substring(quads[i + 1], quads[i + 2]));
                hasUrl = true;
            } else if (quads[i] == TubeTubeRustBridge.LINK_TYPE_HASHTAG) {
                assertEquals("#Kakashi", text.substring(quads[i + 1], quads[i + 2]));
                hasTag = true;
            } else if (quads[i] == TubeTubeRustBridge.LINK_TYPE_TIMESTAMP) {
                assertEquals("02:35", text.substring(quads[i + 1], quads[i + 2]));
                assertEquals(155, quads[i + 3]);
                hasTs = true;
            }
        }
        assertTrue(hasUrl && hasTag && hasTs);
    }

    @Test
    public void feedBlobPackUnpack_roundTripsAndDetectsCorruption() {
        byte[] raw = "vid1\tTitle\tAuthor\thttps://i.ytimg.com/vi/vid1/hqdefault.jpg\t3:45\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] blob = TubeTubeRustBridge.packFeedBlob(1700000000000L, raw);
        long[] tsOut = new long[1];
        byte[] unpacked = TubeTubeRustBridge.unpackFeedBlob(blob, tsOut);
        assertArrayEquals(raw, unpacked);
        assertEquals(1700000000000L, tsOut[0]);

        blob[blob.length - 1] ^= 0x55;
        assertEquals(null, TubeTubeRustBridge.unpackFeedBlob(blob, tsOut));
    }

    @Test
    public void commentProtobufParams_areUrlSafeNonEmpty() {
        String c = TubeTubeRustBridge.encodeCreateCommentParams("dQw4w9WgXcQ");
        String r = TubeTubeRustBridge.encodeCreateReplyParams("dQw4w9WgXcQ", "UgxTest123");
        assertTrue(!c.isEmpty() && !c.contains("+") && !c.contains("/"));
        assertTrue(!r.isEmpty() && r.length() > c.length());
    }

    @Test
    public void flatBufferV03Apis_workEndToEnd() {
        String[] titles = {"Phụ đề", "Video quality"};
        String[] contexts = {"Trình phát", "Player"};
        String[] summaries = {"Tiếng Việt", "1080p"};
        String[] extras = {"", "Subtitles"};
        byte[] folded = TubeTubeRustBridge.buildFoldedSettingsIndex(titles, contexts, summaries, extras);
        assertArrayEquals(new int[]{0, -1}, TubeTubeRustBridge.scoreSettingsFlat(folded, "phu de"));
        assertArrayEquals(new int[]{-1, 7}, TubeTubeRustBridge.scoreSettingsFlat(folded, "subtitls"));

        byte[] ids = "v1\ns1\nv2\nv1\nv3\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        boolean[] shorts = {false, true, false, false, false};
        assertArrayEquals(new int[]{0, 2, 4}, TubeTubeRustBridge.filterDedupFlat(ids, shorts, true));

        long fp1 = TubeTubeRustBridge.feedFingerprintBytes("v1\nv2\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        long fp2 = TubeTubeRustBridge.feedFingerprintBytes("v2\nv1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(fp1 != 0L && fp1 != fp2);

        byte[] packedTexts = TubeTubeRustBridge.packTextsForBatch(java.util.Arrays.asList(
                "Xem 01:30 #Kakashi", "https://youtu.be/abc12345678"));
        int[] batch = TubeTubeRustBridge.scanRichLinksBatch(packedTexts, true);
        assertEquals(3 * 5, batch.length);
        boolean foundTs = false, foundTag = false, foundUrl = false;
        for (int i = 0; i < batch.length; i += 5) {
            int itemIdx = batch[i];
            int type = batch[i + 1];
            int secs = batch[i + 4];
            if (itemIdx == 0 && type == TubeTubeRustBridge.LINK_TYPE_TIMESTAMP && secs == 90) foundTs = true;
            if (itemIdx == 0 && type == TubeTubeRustBridge.LINK_TYPE_HASHTAG) foundTag = true;
            if (itemIdx == 1 && type == TubeTubeRustBridge.LINK_TYPE_URL) foundUrl = true;
        }
        assertTrue(foundTs && foundTag && foundUrl);
    }

    @Test
    public void malformedBuffersAndCombiningOnlyQueries_handledSafely() {
        byte[] hugeCount = new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x7F};
        assertEquals(0, TubeTubeRustBridge.scoreSettingsFlat(hugeCount, "test").length);
        assertEquals(0, TubeTubeRustBridge.scanRichLinksBatch(hugeCount, true).length);

        String[] titles = {"Phụ đề"};
        String[] empty = {""};
        byte[] folded = TubeTubeRustBridge.buildFoldedSettingsIndex(titles, empty, empty, empty);
        assertArrayEquals(new int[]{-1}, TubeTubeRustBridge.scoreSettingsFlat(folded, "\u0301 \u0301"));

        // Trailing newline / empty buffer must not emit phantom indices
        assertEquals(0, TubeTubeRustBridge.filterDedupFlat(new byte[0], new boolean[]{false}, false).length);
        assertArrayEquals(new int[]{0, 1}, TubeTubeRustBridge.filterDedupFlat(
                "a\nb\n".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                new boolean[]{false, false, false}, false));
    }

    @Test
    public void feedFingerprintGroups_isDeterministicAcrossDifferentGroupIds() {
        com.liskovsoft.smartyoutubetv2.common.app.models.data.Video v1 =
                new com.liskovsoft.smartyoutubetv2.common.app.models.data.Video();
        v1.videoId = "vidA";
        com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup g1 =
                com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup.from(
                        java.util.Collections.singletonList(v1));
        g1.setId(101);
        g1.setTitle("Home");

        com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup g2 =
                com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup.from(
                        java.util.Collections.singletonList(v1));
        g2.setId(999);
        g2.setTitle("Home");

        assertEquals(
                TubeTubeRustBridge.feedFingerprintGroups(java.util.Collections.singletonList(g1)),
                TubeTubeRustBridge.feedFingerprintGroups(java.util.Collections.singletonList(g2)));
    }
}
