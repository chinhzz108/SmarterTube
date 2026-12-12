package com.liskovsoft.smartyoutubetv2.mobile.offline;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;

/**
 * Regression tests for BugHunter Round 4 Offline download race fixes.
 */
public class OfflineGenerationGuardTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void putIfExistsAndMatchesRejectsStaleWorkerAfterQualityReplacement() throws IOException {
        OfflineStore store = new OfflineStore(tmp.newFolder("offline"));

        // Worker #1 starts a 1080p download (generation createdAt=1000, maxHeight=1080).
        SavedVideo worker1 = new SavedVideo();
        worker1.videoId = "dQw4w9WgXcQ";
        worker1.title = "Video";
        worker1.maxHeight = 1080;
        worker1.createdAt = 1000L;
        worker1.state = SavedVideo.DOWNLOADING;
        store.put(worker1);

        // User switches to 720p while Worker #1 is blocked in resolver.resolve() -> replacement record.
        SavedVideo worker2 = new SavedVideo();
        worker2.videoId = "dQw4w9WgXcQ";
        worker2.title = "Video";
        worker2.maxHeight = 720;
        worker2.createdAt = 1001L;
        worker2.state = SavedVideo.DOWNLOADING;
        store.put(worker2);

        // Stale Worker #1 returns late and tries to overwrite meta.json with 1080p / QUEUED.
        worker1.state = SavedVideo.QUEUED;
        worker1.qualityLabel = "1080p";
        assertFalse("Stale worker must not overwrite replacement quality download",
                store.putIfExistsAndMatches(worker1, 1000L, 1080));

        // Disk still holds Worker #2's 720p DOWNLOADING record intact.
        SavedVideo onDisk = store.get("dQw4w9WgXcQ");
        assertNotNull(onDisk);
        assertEquals(720, onDisk.maxHeight);
        assertEquals(1001L, onDisk.createdAt);
        assertEquals(SavedVideo.DOWNLOADING, onDisk.state);

        // Active Worker #2 succeeds with its own matching generation stamp.
        worker2.state = SavedVideo.DONE;
        worker2.qualityLabel = "720p";
        assertTrue(store.putIfExistsAndMatches(worker2, 1001L, 720));
        assertEquals(SavedVideo.DONE, store.get("dQw4w9WgXcQ").state);
    }
}
