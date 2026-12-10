package com.liskovsoft.smartyoutubetv2.mobile.ui.miniplayer;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MiniPlayerTasksRecentsPolicyTest {

    @Test
    public void bothTasksPresent_playerInForeground_showsOnlyPlayerTask() {
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(true, true, true, true));
        assertTrue(MiniPlayerTasks.shouldExcludeTaskFromRecents(false, true, true, true));
    }

    @Test
    public void bothTasksPresent_browseInForegroundOrMinimised_showsOnlyBrowseTask() {
        assertTrue(MiniPlayerTasks.shouldExcludeTaskFromRecents(true, false, true, true));
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(false, false, true, true));
    }

    @Test
    public void playerOnlyFromExternalLink_neverExcluded() {
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(true, true, false, true));
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(true, false, false, true));
    }

    @Test
    public void browseOnly_neverExcluded() {
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(false, false, true, false));
        assertFalse(MiniPlayerTasks.shouldExcludeTaskFromRecents(false, true, true, false));
    }
}
