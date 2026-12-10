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
}
