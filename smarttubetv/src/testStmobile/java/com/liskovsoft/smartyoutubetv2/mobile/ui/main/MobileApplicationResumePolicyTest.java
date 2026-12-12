package com.liskovsoft.smartyoutubetv2.mobile.ui.main;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Regression tests for long-multitasking resume recovery thresholds in {@link MobileApplication}.
 */
public class MobileApplicationResumePolicyTest {

    @Test
    public void evictsStaleIdleSocketsOnlyAfterMeaningfulBackgroundStay() {
        assertFalse(MobileApplication.shouldEvictIdleSocketsOnResume(0L));
        assertFalse(MobileApplication.shouldEvictIdleSocketsOnResume(30_000L));
        assertFalse(MobileApplication.shouldEvictIdleSocketsOnResume(
                MobileApplication.LONG_BACKGROUND_SOCKET_EVICT_MS - 1L));
        assertTrue(MobileApplication.shouldEvictIdleSocketsOnResume(
                MobileApplication.LONG_BACKGROUND_SOCKET_EVICT_MS));
        assertTrue(MobileApplication.shouldEvictIdleSocketsOnResume(15L * 60L * 1000L));
    }

    @Test
    public void invalidatesStaleFormatCacheAfterLongMultitaskIdle() {
        assertFalse(MobileApplication.shouldInvalidateFormatCacheOnResume(5L * 60L * 1000L));
        assertFalse(MobileApplication.shouldInvalidateFormatCacheOnResume(
                MobileApplication.STALE_FORMAT_CACHE_IDLE_MS - 1L));
        assertTrue(MobileApplication.shouldInvalidateFormatCacheOnResume(
                MobileApplication.STALE_FORMAT_CACHE_IDLE_MS));
        assertTrue(MobileApplication.shouldInvalidateFormatCacheOnResume(3L * 60L * 60L * 1000L));
    }
}
