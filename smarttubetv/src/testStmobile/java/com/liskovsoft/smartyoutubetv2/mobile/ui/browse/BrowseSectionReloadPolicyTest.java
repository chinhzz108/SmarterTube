package com.liskovsoft.smartyoutubetv2.mobile.ui.browse;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BrowseSectionReloadPolicyTest {

    @Test
    public void sameSectionAlreadyLoaded_skipsReload() {
        assertTrue(BrowseSectionReloadPolicy.shouldSkipReload(0, 0, true, false, false));
    }

    @Test
    public void sameSectionCurrentlyLoading_skipsDuplicateColdStartLoad() {
        assertTrue(BrowseSectionReloadPolicy.shouldSkipReload(0, 0, true, true, true));
    }

    @Test
    public void sameSectionEmptyAndNotLoading_allowsRetryLoad() {
        assertFalse(BrowseSectionReloadPolicy.shouldSkipReload(0, 0, true, true, false));
    }

    @Test
    public void initialSelectionBeforeAnySelected_loadsFresh() {
        assertFalse(BrowseSectionReloadPolicy.shouldSkipReload(0, 0, false, false, false));
    }

    @Test
    public void differentSectionSelected_loadsNewSection() {
        assertFalse(BrowseSectionReloadPolicy.shouldSkipReload(0, 2, true, false, false));
        assertFalse(BrowseSectionReloadPolicy.shouldSkipReload(0, 2, true, true, true));
    }
}
