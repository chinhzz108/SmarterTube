package com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer;

import android.app.Activity;

import com.liskovsoft.smartyoutubetv2.mobile.ui.browse.MobileBrowseActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.channel.MobileChannelActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.playback.MobilePlaybackActivity;
import com.liskovsoft.smartyoutubetv2.mobile.ui.search.MobileSearchActivity;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class MiniPlayerTasksRecentsPolicyTest {

    @Test
    public void singleTaskMode_neverExcludesTheAppTaskFromRecents() {
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(true, true, true, true));
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(false, true, true, true));
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(true, false, true, true));
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(false, false, true, true));
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(true, true, false, true));
    }

    @Test
    public void singleTaskReusableTargets_coversPlayerHomeAndSearchOnly() {
        assertTrue(MiniPlayerTasks.isSingleTaskReusableTarget(MobilePlaybackActivity.class.getName()));
        assertTrue(MiniPlayerTasks.isSingleTaskReusableTarget(MobileBrowseActivity.class.getName()));
        assertTrue(MiniPlayerTasks.isSingleTaskReusableTarget(MobileSearchActivity.class.getName()));
        assertFalse(MiniPlayerTasks.isSingleTaskReusableTarget(MobileChannelActivity.class.getName()));
        assertFalse(MiniPlayerTasks.isSingleTaskReusableTarget(null));
    }

    @Test
    public void resolveReturnTarget_returnsMostRecentLiveBrowseActivity() {
        List<Class<? extends Activity>> stack = Arrays.asList(
                MobileBrowseActivity.class, MobileChannelActivity.class);
        assertEquals(MobileChannelActivity.class, MiniPlayerTasks.resolveReturnTarget(stack));
        assertEquals(MobileBrowseActivity.class,
                MiniPlayerTasks.resolveReturnTarget(Collections.singletonList(MobileBrowseActivity.class)));
        assertNull(MiniPlayerTasks.resolveReturnTarget(Collections.emptyList()));
    }

    @Test
    public void resolvePreviousBrowseTarget_skipsFinishingActivityToRevealUnderlyingBrowse() {
        List<Class<? extends Activity>> stack = Arrays.asList(
                MobileBrowseActivity.class, MobileSearchActivity.class, MobileChannelActivity.class);
        assertEquals(MobileSearchActivity.class,
                MiniPlayerTasks.resolvePreviousBrowseTarget(stack, MobileChannelActivity.class));
        assertEquals(MobileBrowseActivity.class,
                MiniPlayerTasks.resolvePreviousBrowseTarget(
                        Arrays.asList(MobileBrowseActivity.class, MobileChannelActivity.class),
                        MobileChannelActivity.class));
        assertNull(MiniPlayerTasks.resolvePreviousBrowseTarget(
                Collections.singletonList(MobileBrowseActivity.class),
                MobileBrowseActivity.class));
    }
}
