package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class SleepTimerControllerTest {

    @Test
    public void computeRemainingMs_clampsAtZeroAndRoundsUpMinutes() {
        assertEquals(0L, SleepTimerController.computeRemainingMs(0L, 1000L));
        assertEquals(0L, SleepTimerController.computeRemainingMs(1000L, 2000L));
        assertEquals(90_000L, SleepTimerController.computeRemainingMs(100_000L, 10_000L));

        assertEquals(0, SleepTimerController.formatRemainingMinutes(0L));
        assertEquals(1, SleepTimerController.formatRemainingMinutes(1_000L));
        assertEquals(1, SleepTimerController.formatRemainingMinutes(60_000L));
        assertEquals(2, SleepTimerController.formatRemainingMinutes(60_001L));
        assertEquals(15, SleepTimerController.formatRemainingMinutes(15 * 60_000L));
    }
}
