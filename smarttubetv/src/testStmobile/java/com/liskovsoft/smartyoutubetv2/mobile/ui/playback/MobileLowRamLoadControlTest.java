package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.Renderer;
import com.google.android.exoplayer2.source.TrackGroupArray;
import com.google.android.exoplayer2.trackselection.TrackSelectionArray;
import com.google.android.exoplayer2.upstream.Allocation;
import com.google.android.exoplayer2.upstream.DefaultAllocator;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for {@link MobileLowRamLoadControl} ensuring high-bitrate 1080p60/1440p60
 * multi-segment SABR/DASH chunks NEVER trigger a starvation loop (draining RAM below 8s into
 * STATE_BUFFERING despite minutes buffered on Flash disk) while keeping heap strictly capped.
 */
public class MobileLowRamLoadControlTest {

    private static List<Allocation> allocateBytes(DefaultAllocator allocator, int targetBytes) {
        int segSize = allocator.getIndividualAllocationLength();
        int count = (targetBytes + segSize - 1) / segSize;
        List<Allocation> allocs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            allocs.add(allocator.allocate());
        }
        return allocs;
    }

    @Test
    public void neverStarvesBelow8sRunwayWhenByteTargetIsReached() {
        DefaultAllocator allocator = new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE);
        MobileLowRamLoadControl loadControl =
                MobileLowRamLoadControl.createWithAllocator(allocator, false, true);
        loadControl.onPrepared();

        // Simulate empty tracks (non-video = ~3.5 MB target; without onTracksSelected, fallback safetyCap = 48 MB).
        // Allocate 32 MB to simulate a full high-bitrate video SampleQueue reaching the RAM target.
        List<Allocation> held = allocateBytes(allocator, 32 * 1024 * 1024);
        assertTrue(allocator.getTotalBytesAllocated() >= 32 * 1024 * 1024);

        // At 4.0s buffered (above the old broken 1.5s guard, below our 8.0s safe runway):
        // LoadControl MUST keep loading so audio/video NEVER drain to 0s and stutter!
        assertTrue(loadControl.shouldContinueLoading(C.msToUs(4_000L), 1.0f));
        assertFalse(MobileLowRamLoadControl.hasHealthyRamBufferForPrefetch());

        // At 7.9s buffered on 1x speed: still below 8s runway -> continue loading!
        assertTrue(loadControl.shouldContinueLoading(C.msToUs(7_900L), 1.0f));

        // At 2x playback speed: 11s of media is only 5.5s of wall-clock playout -> continue loading!
        assertTrue(loadControl.shouldContinueLoading(C.msToUs(11_000L), 2.0f));
        assertEquals(C.msToUs(14_000L), MobileLowRamLoadControl.computeMinSafeRunwayUs(2.0f, false));
        assertEquals(C.msToUs(8_000L), MobileLowRamLoadControl.computeMinSafeRunwayUs(1.0f, false));
        assertEquals(C.msToUs(3_000L), MobileLowRamLoadControl.computeMinSafeRunwayUs(1.0f, true));

        // Once RAM reaches 12s buffered (healthy runway) AND allocator hit target -> stop loading to cap RAM!
        assertFalse(loadControl.shouldContinueLoading(C.msToUs(12_000L), 1.0f));
        assertTrue(MobileLowRamLoadControl.hasHealthyRamBufferForPrefetch());

        // At 48 MB allocated (2x target): above critical 4s runway (e.g. 5s) refuses more to cap RAM,
        // while below critical 4s runway (e.g. 0s-2s) STILL loads up to the 72 MB emergency ceiling so
        // a large back-buffer or companion track can NEVER deadlock a starving track!
        List<Allocation> extra = allocateBytes(allocator, 16 * 1024 * 1024);
        assertTrue(allocator.getTotalBytesAllocated() >= 48 * 1024 * 1024);
        assertFalse(loadControl.shouldContinueLoading(C.msToUs(5_000L), 1.0f));
        assertTrue(loadControl.shouldContinueLoading(C.msToUs(2_000L), 1.0f));
        assertTrue(loadControl.shouldContinueLoading(0L, 1.0f));

        // Never declare playback ready at 0ms forward buffer even when allocator >= targetBufferSize
        // (eliminates STATE_BUFFERING <-> STATE_READY frame-by-frame stutter).
        assertFalse(loadControl.shouldStartPlayback(0L, 1.0f, false));
        assertFalse(loadControl.shouldStartPlayback(0L, 1.0f, true));
        assertFalse(loadControl.shouldStartPlayback(C.msToUs(200L), 1.0f, true));

        // Hard 72 MB OOM emergency ceiling stops even critical loading.
        List<Allocation> emergency = allocateBytes(allocator, 24 * 1024 * 1024);
        assertTrue(allocator.getTotalBytesAllocated() >= 72 * 1024 * 1024);
        assertFalse(loadControl.shouldContinueLoading(0L, 1.0f));
        assertFalse(loadControl.shouldStartPlayback(0L, 1.0f, true));
        assertTrue(loadControl.shouldStartPlayback(C.msToUs(100L), 1.0f, true));

        allocator.release(held.toArray(new Allocation[0]));
        allocator.release(extra.toArray(new Allocation[0]));
        allocator.release(emergency.toArray(new Allocation[0]));
        loadControl.onReleased();
        assertEquals(0L, MobileLowRamLoadControl.getLastRamBufferedMs());
    }

    @Test
    public void tracksSelectionResetsTargetAndRespectsAudioOnlyCap() {
        DefaultAllocator allocator = new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE);
        MobileLowRamLoadControl loadControl =
                MobileLowRamLoadControl.createWithAllocator(allocator, false, true);
        loadControl.onPrepared();
        loadControl.onTracksSelected(new Renderer[0], TrackGroupArray.EMPTY, new TrackSelectionArray());

        // Audio-only target (~3.5 MB): 2x safety cap = ~7 MB
        List<Allocation> held = allocateBytes(allocator, 4 * 1024 * 1024);
        // Under 8s runway & under 7 MB safety cap -> keeps loading audio seamlessly
        assertTrue(loadControl.shouldContinueLoading(C.msToUs(5_000L), 1.0f));
        // Above 8s runway & above 3.5 MB target -> pauses loading cleanly
        assertFalse(loadControl.shouldContinueLoading(C.msToUs(10_000L), 1.0f));

        allocator.release(held.toArray(new Allocation[0]));
        loadControl.onStopped();
        assertEquals(0L, MobileLowRamLoadControl.getLastRamBufferedMs());
    }
}
