package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AutoSkipPolicyTest {

    @Test
    public void coreCategories_coverOpeningIntroAndInVideoSponsors() {
        List<String> cats = Arrays.asList(AutoSkipPolicy.CORE_SKIP_CATEGORIES);
        assertTrue(cats.contains("intro"));
        assertTrue(cats.contains("sponsor"));
        assertTrue(cats.contains("outro"));
        assertTrue(cats.contains("selfpromo"));
        assertTrue(cats.contains("preview"));
        assertTrue(cats.contains("music_offtopic"));
    }

    @Test
    public void isEffectivelyEnabled_requiresGlobalOnChannelIncludedAndActiveActions() {
        assertTrue(AutoSkipPolicy.isEffectivelyEnabled(true, false, true));
        assertFalse(AutoSkipPolicy.isEffectivelyEnabled(false, false, true));
        assertFalse(AutoSkipPolicy.isEffectivelyEnabled(true, true, true));
        assertFalse(AutoSkipPolicy.isEffectivelyEnabled(true, false, false));
    }

    @Test
    public void nextStateOnTap_andRestoreDefaultsBehaveConsistently() {
        assertTrue(AutoSkipPolicy.nextStateOnTap(false));
        assertFalse(AutoSkipPolicy.nextStateOnTap(true));
        assertTrue(AutoSkipPolicy.shouldRestoreDefaultActions(true, false));
        assertFalse(AutoSkipPolicy.shouldRestoreDefaultActions(true, true));
        assertFalse(AutoSkipPolicy.shouldRestoreDefaultActions(false, false));
        assertTrue(AutoSkipPolicy.shouldRestoreDefaultColorMarkers(true, false));
        assertFalse(AutoSkipPolicy.shouldRestoreDefaultColorMarkers(true, true));
    }
}
