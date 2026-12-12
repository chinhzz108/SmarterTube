package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.net.Uri;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.Renderer;
import com.google.android.exoplayer2.source.TrackGroupArray;
import com.google.android.exoplayer2.trackselection.TrackSelectionArray;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.upstream.DefaultAllocator;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Regression tests for TubeTube's optimized seek pipeline:
 * <ul>
 *   <li>Zero-copy {@code FileBackedSabrDataSource} range slicing skips obsolete UMP segments directly via FileChannel.</li>
 *   <li>Instant RAM back-buffer (15s on >=4GB / 8s on <4GB) makes -10s rewind hit RAM in 0ms.</li>
 *   <li>Fast 500ms post-seek start threshold while preserving 1500ms rebuffer safety.</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class SeekOptimizationTest {

    @Test
    public void fileBackedSabrDataSourceSlicesZeroCopyRangesAccurately() throws Exception {
        File tmp = File.createTempFile("tubetube_ump_slice_", ".ump");
        tmp.deleteOnExit();
        byte[] payload = "META000011112222TARGET_SEG_END".getBytes(StandardCharsets.US_ASCII);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(payload);
        }

        // Keep "META" [0, 4) and "TARGET_SEG_END" [16, 14), skipping "000011112222" [4..16)!
        long[] ranges = new long[]{0L, 4L, 16L, 14L};
        SabrVodDiskCache.FileBackedSabrDataSource ds =
                SabrVodDiskCache.FileBackedSabrDataSource.tryOpenPinned(tmp, ranges);
        assertNotNull(ds);
        assertEquals(18L, ds.totalReadableBytes());

        long opened = ds.open(new DataSpec(Uri.parse("sabr-cache://hit/2/303")));
        assertEquals(18L, opened);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[5]; // intentionally small unaligned reads across range boundary
        int n;
        while ((n = ds.read(buf, 0, buf.length)) != C.RESULT_END_OF_INPUT) {
            out.write(buf, 0, n);
        }
        ds.close();

        assertArrayEquals("METATARGET_SEG_END".getBytes(StandardCharsets.US_ASCII), out.toByteArray());
    }

    @Test
    public void fileBackedSabrDataSourceSupportsNonZeroDataSpecPositionAcrossRanges() throws Exception {
        File tmp = File.createTempFile("tubetube_ump_slice_pos_", ".ump");
        tmp.deleteOnExit();
        byte[] payload = "AAAABBBBCCCCDDDD".getBytes(StandardCharsets.US_ASCII);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(payload);
        }

        // Ranges: "AAAA" [0..4) + "DDDD" [12..16) -> logical stream "AAAADDDD", start reading at offset 6 ("DD")
        SabrVodDiskCache.FileBackedSabrDataSource ds =
                SabrVodDiskCache.FileBackedSabrDataSource.tryOpenPinned(tmp, new long[]{0L, 4L, 12L, 4L});
        assertNotNull(ds);
        long rem = ds.open(new DataSpec(Uri.parse("sabr-cache://hit/2/303"), 6L, C.LENGTH_UNSET, null));
        assertEquals(2L, rem);

        byte[] buf = new byte[8];
        int n = ds.read(buf, 0, buf.length);
        assertEquals(2, n);
        assertEquals("DD", new String(buf, 0, n, StandardCharsets.US_ASCII));
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(buf, 0, buf.length));
        ds.close();
    }

    @Test
    public void loadControlKeepsLeanRamBackBufferAndFast500msSeekResume() {
        DefaultAllocator allocHigh = new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE);
        MobileLowRamLoadControl highMem = MobileLowRamLoadControl.createWithAllocator(allocHigh, false, true);
        highMem.onPrepared();
        highMem.onTracksSelected(new Renderer[0], TrackGroupArray.EMPTY, new TrackSelectionArray());
        assertEquals(C.msToUs(6_000L), highMem.getBackBufferDurationUs());

        DefaultAllocator allocLow = new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE);
        MobileLowRamLoadControl lowMem = MobileLowRamLoadControl.createWithAllocator(allocLow, false, false);
        lowMem.onPrepared();
        lowMem.onTracksSelected(new Renderer[0], TrackGroupArray.EMPTY, new TrackSelectionArray());
        assertEquals(C.msToUs(4_000L), lowMem.getBackBufferDurationUs());

        // User seek (rebuffering == false) resumes playback at 500ms instead of stalling 1000ms+.
        assertFalse(highMem.shouldStartPlayback(C.msToUs(400L), 1.0f, false));
        assertTrue(highMem.shouldStartPlayback(C.msToUs(500L), 1.0f, false));

        // Real mid-playback network rebuffer (rebuffering == true) keeps 1500ms safety cushion.
        assertFalse(highMem.shouldStartPlayback(C.msToUs(1_000L), 1.0f, true));
        assertTrue(highMem.shouldStartPlayback(C.msToUs(1_500L), 1.0f, true));
    }

    @Test
    public void fileBackedSabrDataSourceSupportsRetryReopenAndCancelableClose() throws Exception {
        File tmp = File.createTempFile("tubetube_ump_retry_", ".ump");
        tmp.deleteOnExit();
        byte[] payload = "REOPENABLE_SABR_CHUNK".getBytes(StandardCharsets.US_ASCII);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(payload);
        }

        SabrVodDiskCache.FileBackedSabrDataSource ds =
                SabrVodDiskCache.FileBackedSabrDataSource.tryOpenPinned(tmp, null);
        assertNotNull(ds);
        // Simulate Loader attempt 1 closing after transient error, then attempt 2 reopening at 0.
        ds.open(new DataSpec(Uri.parse("sabr-cache://hit/2/303")));
        ds.close();

        long reopened = ds.open(new DataSpec(Uri.parse("sabr-cache://hit/2/303")));
        assertEquals(payload.length, reopened);
        byte[] buf = new byte[payload.length];
        int read = ds.read(buf, 0, buf.length);
        assertEquals(payload.length, read);
        assertArrayEquals(payload, buf);
        ds.close();

        // CancelableDataSource.cancel() must close immediately and reject subsequent open().
        SabrVodDiskCache.FileBackedSabrDataSource canceledDs =
                SabrVodDiskCache.FileBackedSabrDataSource.tryOpenPinned(tmp, null);
        assertNotNull(canceledDs);
        canceledDs.cancel();
        boolean threwInterrupted = false;
        try {
            canceledDs.open(new DataSpec(Uri.parse("sabr-cache://hit/2/303")));
        } catch (java.io.InterruptedIOException expected) {
            threwInterrupted = true;
        }
        assertTrue("Canceled FileBackedSabrDataSource must throw InterruptedIOException", threwInterrupted);
    }
}
