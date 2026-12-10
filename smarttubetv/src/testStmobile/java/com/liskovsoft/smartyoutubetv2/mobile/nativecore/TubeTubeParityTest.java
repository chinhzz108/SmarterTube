package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.zip.CRC32;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Round 2 cross-language parity & edge-case tests verifying identical semantics between
 * TubeTube's Rust core wire formats and pure-Java fallback implementations.
 */
public class TubeTubeParityTest {

    @Test
    public void unpackFeedBlobJava_decompressesRustFormatLzBlocksWithOverlapAndCopy() {
        // Synthesize a valid Rust TTFC v1 compressed blob (flags = 1) containing:
        // 1) literal run "abcde" (len 5)
        // 2) non-overlapping backref (mlen 5, dist 5 -> "abcde")
        // 3) overlapping RLE backref (mlen 10, dist 2 -> "dedededede")
        String expectedStr = "abcdeabcdededededede";
        byte[] expected = expectedStr.getBytes(TubeTubeRustBridge.UTF_8);

        ByteArrayOutputStream lz = new ByteArrayOutputStream();
        lz.write(5); // 5 literals
        lz.write(expected, 0, 5);
        lz.write(0x80 | (5 - 4)); // mlen=5
        lz.write(5);
        lz.write(0); // dist=5
        lz.write(0x80 | (10 - 4)); // mlen=10
        lz.write(2);
        lz.write(0); // dist=2 (overlapping!)
        byte[] lzBody = lz.toByteArray();

        CRC32 crc = new CRC32();
        crc.update(expected);
        int crcVal = (int) crc.getValue();

        byte[] blob = new byte[22 + lzBody.length];
        blob[0] = 'T'; blob[1] = 'T'; blob[2] = 'F'; blob[3] = 'C';
        blob[4] = 1; // version
        blob[5] = 1; // TTFC_FLAG_COMPRESSED
        long savedAt = 1796900000123L;
        for (int i = 0; i < 8; i++) blob[6 + i] = (byte) ((savedAt >>> (i * 8)) & 0xFF);
        for (int i = 0; i < 4; i++) blob[14 + i] = (byte) ((expected.length >>> (i * 8)) & 0xFF);
        for (int i = 0; i < 4; i++) blob[18 + i] = (byte) ((crcVal >>> (i * 8)) & 0xFF);
        System.arraycopy(lzBody, 0, blob, 22, lzBody.length);

        long[] outTs = new long[1];
        byte[] unpacked = TubeTubeRustBridge.unpackFeedBlobJava(blob, outTs);
        assertArrayEquals(expected, unpacked);
        assertEquals(savedAt, outTs[0]);

        // Unknown flag bit or zip-bomb header must be rejected.
        byte[] badFlag = blob.clone();
        badFlag[5] = 0x04;
        assertNull(TubeTubeRustBridge.unpackFeedBlobJava(badFlag, outTs));
    }

    @Test
    public void scanRichLinksJava_matchesRustParityOnEdgeCasesAndOrder() {
        // Bare scheme punctuation must NOT emit a URL.
        assertEquals(0, TubeTubeRustBridge.scanRichLinksJava("See https://... or http://!?", true).length);

        // NBSP and ideographic space must terminate URLs cleanly.
        String nbsp = "https://youtu.be/abc\u00A0next\u3000https://example.org/x";
        int[] urls = TubeTubeRustBridge.scanRichLinksJava(nbsp, false);
        assertEquals(2 * 4, urls.length);
        assertEquals("https://youtu.be/abc", nbsp.substring(urls[1], urls[2]));
        assertEquals("https://example.org/x", nbsp.substring(urls[5], urls[6]));

        // Entities must be returned in ascending start order (matching Rust linear scan)
        // and hashtags overlapping a URL must be suppressed.
        String mixed = "02:35 #Tag https://youtu.be/abc #taghttp://x.co/1";
        int[] quads = TubeTubeRustBridge.scanRichLinksJava(mixed, true);
        int prevStart = -1;
        for (int i = 0; i < quads.length; i += 4) {
            assertTrue("Quads must be sorted by start", quads[i + 1] > prevStart);
            prevStart = quads[i + 1];
            // Ensure #taghttp didn't overlap with http://x.co/1
            if (quads[i] == TubeTubeRustBridge.LINK_TYPE_HASHTAG) {
                assertEquals("#Tag", mixed.substring(quads[i + 1], quads[i + 2]));
            }
        }
    }

    @Test
    public void inlineFnv1aFingerprints_matchUtf8ByteHashBitForBit() {
        Video v1 = new Video();
        v1.videoId = "dQw4w9WgXcQ";
        Video v2 = new Video();
        v2.title = "🔥 Tiếng Việt Đẹp";

        long actualVideos = TubeTubeRustBridge.feedFingerprintVideos(Arrays.asList(v1, v2));
        byte[] expectedVideoBytes = ("dQw4w9WgXcQ\n🔥 Tiếng Việt Đẹp\n").getBytes(TubeTubeRustBridge.UTF_8);
        assertEquals(TubeTubeRustBridge.fnv1a64Java(expectedVideoBytes, 0, expectedVideoBytes.length),
                actualVideos);

        VideoGroup g = VideoGroup.from(Collections.singletonList(v1));
        g.setTitle("Trang chủ 🎵");
        long actualGroups = TubeTubeRustBridge.feedFingerprintGroups(Collections.singletonList(g));
        byte[] expectedGroupBytes = ("#Trang chủ 🎵:dQw4w9WgXcQ,\n").getBytes(TubeTubeRustBridge.UTF_8);
        assertEquals(TubeTubeRustBridge.fnv1a64Java(expectedGroupBytes, 0, expectedGroupBytes.length),
                actualGroups);
    }

    @Test
    public void extractFoldedTitles_matchesBuildFoldedSettingsIndex() {
        String[] titles = {"Phụ đề Tiếng Việt", "Tốc độ phát", "Độ phân giải"};
        String[] empty = {"", "", ""};
        byte[] folded = TubeTubeRustBridge.buildFoldedSettingsIndex(titles, empty, empty, empty);
        String[] extracted = TubeTubeRustBridge.extractFoldedTitles(folded, titles.length);
        assertArrayEquals(new String[]{"phu de tieng viet", "toc do phat", "do phan giai"}, extracted);
    }
}
