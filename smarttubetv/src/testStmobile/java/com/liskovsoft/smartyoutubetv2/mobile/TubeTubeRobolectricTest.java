package com.liskovsoft.smartyoutubetv2.mobile;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;

import com.liskovsoft.smartyoutubetv2.mobile.offline.OfflineStore;
import com.liskovsoft.smartyoutubetv2.mobile.offline.SavedVideo;
import com.liskovsoft.smartyoutubetv2.mobile.ui.base.TextLinks;
import com.liskovsoft.smartyoutubetv2.mobile.ui.prefs.MobileNotificationPrefs;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.util.Arrays;
import java.util.LinkedHashSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Fast, emulator-free Android integration tests powered by Robolectric.
 *
 * Verifies the real merged {@code stmobile} AndroidManifest (Gaming Sidebar / Freeform windowing,
 * stripped TV shortcut launchers), {@link MobileNotificationPrefs} account-epoch isolation,
 * {@link OfflineStore} persistence invariants, and {@link TextLinks} host routing — all in ~2s
 * inside CI without booting a heavy local emulator.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class TubeTubeRobolectricTest {

    private static final String[] STRIPPED_TV_LAUNCHERS = new String[] {
            "com.liskovsoft.smartyoutubetv2.tv.launchers.HomeLauncherActivity",
            "com.liskovsoft.smartyoutubetv2.tv.launchers.NewsLauncherActivity",
            "com.liskovsoft.smartyoutubetv2.tv.launchers.MusicLauncherActivity",
            "com.liskovsoft.smartyoutubetv2.tv.launchers.GamesLauncherActivity",
            "com.liskovsoft.smartyoutubetv2.tv.launchers.ChannelsLauncherActivity",
            "com.liskovsoft.smartyoutubetv2.tv.launchers.SubscriptionsLauncherActivity",
            "com.liskovsoft.smartyoutubetv2.tv.launchers.HistoryLauncherActivity",
            "com.liskovsoft.smartyoutubetv2.tv.launchers.PlaylistsLauncherActivity",
            "com.liskovsoft.smartyoutubetv2.tv.launchers.SearchLauncherActivity"
    };

    @Test
    public void splashActivitySupportsGamingSidebarFreeformWithoutTaskSplit() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        PackageManager pm = app.getPackageManager();

        ActivityInfo splash = pm.getActivityInfo(
                new ComponentName(app, "com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity"), 0);
        // Must NOT be singleInstance (which forces MobileBrowseActivity into a separate fullscreen task).
        assertEquals("SplashActivity must use singleTop to keep Freeform/Gaming Sidebar task",
                ActivityInfo.LAUNCH_SINGLE_TOP, splash.launchMode);
        assertEquals("SplashActivity must leave orientation unspecified for landscape Gaming Sidebars",
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, splash.screenOrientation);
        assertTrue((splash.configChanges & ActivityInfo.CONFIG_SCREEN_SIZE) != 0);
        assertTrue((splash.configChanges & ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE) != 0);
        assertTrue((splash.configChanges & ActivityInfo.CONFIG_ORIENTATION) != 0);
        assertTrue((splash.configChanges & ActivityInfo.CONFIG_DENSITY) != 0);

        ActivityInfo browse = pm.getActivityInfo(
                new ComponentName(app, "com.liskovsoft.smartyoutubetv2.mobile.ui.browse.MobileBrowseActivity"), 0);
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, browse.launchMode);
        assertTrue((browse.configChanges & ActivityInfo.CONFIG_DENSITY) != 0);

        ActivityInfo channel = pm.getActivityInfo(
                new ComponentName(app, "com.liskovsoft.smartyoutubetv2.mobile.ui.channel.MobileChannelActivity"), 0);
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, channel.launchMode);
        assertTrue((channel.configChanges & ActivityInfo.CONFIG_DENSITY) != 0);

        ActivityInfo player = pm.getActivityInfo(
                new ComponentName(app, "com.liskovsoft.smartyoutubetv2.mobile.ui.playback.MobilePlaybackActivity"), 0);
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, player.launchMode);
        assertTrue((player.configChanges & ActivityInfo.CONFIG_DENSITY) != 0);
    }

    @Test
    public void tvShortcutLauncherActivitiesAreStrippedFromMobileManifest() {
        Application app = RuntimeEnvironment.getApplication();
        PackageManager pm = app.getPackageManager();
        for (String cls : STRIPPED_TV_LAUNCHERS) {
            try {
                pm.getActivityInfo(new ComponentName(app, cls), 0);
                fail("TV launcher activity should be removed from stmobile manifest: " + cls);
            } catch (PackageManager.NameNotFoundException expected) {
                // Expected
            }
        }
    }

    @Test
    public void notificationPrefsClearBumpsAccountEpochAndClearsSeenIds() {
        Application app = RuntimeEnvironment.getApplication();
        long epoch0 = MobileNotificationPrefs.currentAccountEpoch();
        MobileNotificationPrefs.saveSeenIds(app, Arrays.asList("vid_alpha_1", "vid_beta_2"), null);

        LinkedHashSet<String> seen = MobileNotificationPrefs.getSeenIds(app);
        assertTrue(seen.contains("vid_alpha_1"));
        assertTrue(seen.contains("vid_beta_2"));

        MobileNotificationPrefs.clearSeenIds(app);
        assertTrue("Clearing seen IDs on account switch must increment account epoch",
                MobileNotificationPrefs.currentAccountEpoch() > epoch0);
        assertTrue(MobileNotificationPrefs.getSeenIds(app).isEmpty());
    }

    @Test
    public void textLinksPinsOnlyHandledYoutubeHostsAndRoutesSubdomainsExternally() {
        Application app = RuntimeEnvironment.getApplication();

        TextLinks.openUrl(app, "https://youtu.be/dQw4w9WgXcQ");
        Intent internal1 = Shadows.shadowOf(app).getNextStartedActivity();
        assertNotNull(internal1);
        assertEquals(app.getPackageName(), internal1.getPackage());

        TextLinks.openUrl(app, "https://m.youtube.com/watch?v=dQw4w9WgXcQ");
        Intent internal2 = Shadows.shadowOf(app).getNextStartedActivity();
        assertNotNull(internal2);
        assertEquals(app.getPackageName(), internal2.getPackage());

        // Subdomains NOT in SplashActivity's <intent-filter> must open externally instead of failing.
        TextLinks.openUrl(app, "https://music.youtube.com/watch?v=dQw4w9WgXcQ");
        Intent externalMusic = Shadows.shadowOf(app).getNextStartedActivity();
        assertNotNull(externalMusic);
        assertNull(externalMusic.getPackage());
        assertTrue(externalMusic.hasCategory(Intent.CATEGORY_BROWSABLE));

        TextLinks.openUrl(app, "https://studio.youtube.com/channel/UC123");
        Intent externalStudio = Shadows.shadowOf(app).getNextStartedActivity();
        assertNotNull(externalStudio);
        assertNull(externalStudio.getPackage());
        assertTrue(externalStudio.hasCategory(Intent.CATEGORY_BROWSABLE));
    }

    @Test
    public void offlineStoreRespectsPauseAndDeleteInvariants() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        File root = new File(app.getCacheDir(), "offline_robo_test_" + System.nanoTime());
        OfflineStore store = new OfflineStore(root);
        try {
            SavedVideo v = new SavedVideo();
            v.videoId = "dQw4w9WgXcQ";
            v.title = "Test Video";
            v.author = "TubeTube";
            v.state = SavedVideo.DOWNLOADING;
            v.createdAt = 123456789L;
            store.put(v);

            SavedVideo loaded = store.get("dQw4w9WgXcQ");
            assertNotNull(loaded);
            assertEquals("Test Video", loaded.title);

            assertTrue(store.updateStateIfNotDone("dQw4w9WgXcQ", SavedVideo.PAUSED, null));
            // Worker must not clobber PAUSED state via putIfExistsAndNotPaused
            v.state = SavedVideo.DOWNLOADING;
            assertFalse(store.putIfExistsAndNotPaused(v));
            assertEquals(SavedVideo.PAUSED, store.get("dQw4w9WgXcQ").state);

            store.delete("dQw4w9WgXcQ");
            assertNull(store.get("dQw4w9WgXcQ"));
            assertFalse(store.putIfExistsAndNotPaused(v));
        } finally {
            store.deleteAll();
            //noinspection ResultOfMethodCallIgnored
            root.delete();
        }
    }
}
