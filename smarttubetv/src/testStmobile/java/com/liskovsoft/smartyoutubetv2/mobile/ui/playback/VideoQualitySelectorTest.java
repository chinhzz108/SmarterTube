package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import com.google.android.exoplayer2.Format;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.TrackSelectorManager;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.track.MediaTrack;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.track.VideoTrack;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VideoQualitySelectorTest {

    private static FormatItem stubFormat(String id, String title, int w, int h, float fps, boolean selected) {
        return new FormatItem() {
            @Override public int getId() { return id.hashCode(); }
            @Override public String getFormatId() { return id; }
            @Override public CharSequence getTitle() { return title; }
            @Override public boolean isDefault() { return false; }
            @Override public boolean isSelected() { return selected; }
            @Override public boolean isPreset() { return false; }
            @Override public float getFrameRate() { return fps; }
            @Override public String getLanguage() { return null; }
            @Override public int getWidth() { return w; }
            @Override public int getHeight() { return h; }
            @Override public int getType() { return FormatItem.TYPE_VIDEO; }
            @Override public MediaTrack getTrack() { return null; }
        };
    }

    @Test
    public void deduplicatesCodecsSortsDescendingAndPrefersVp9OrActive() {
        FormatItem f360 = stubFormat("18", "360p avc", 640, 360, 30f, false);
        FormatItem f1080Av1 = stubFormat("399", "1080p60 av01", 1920, 1080, 60f, false);
        FormatItem f1080Vp9 = stubFormat("303", "1080p60 vp9", 1920, 1080, 60f, false);
        FormatItem f1080Avc = stubFormat("299", "1080p60 avc", 1920, 1080, 60f, false);
        FormatItem f4k = stubFormat("315", "2160p60 vp9", 3840, 2160, 60f, false);
        FormatItem f720 = stubFormat("247", "720p vp9", 1280, 720, 30f, true);

        List<VideoQualitySelector.Choice> choices = VideoQualitySelector.buildChoices(
                Arrays.asList(f360, f1080Av1, f1080Vp9, f1080Avc, f4k, f720), f720);

        assertEquals(4, choices.size());
        assertEquals("2160p60 4K", choices.get(0).label);
        assertEquals("1080p60", choices.get(1).label);
        assertEquals("303", choices.get(1).format.getFormatId()); // VP9 beat AV1 & AVC
        assertEquals("720p", choices.get(2).label);
        assertEquals("360p", choices.get(3).label);
        assertTrue(VideoQualitySelector.matchesActive(choices.get(2), f720));
        assertFalse(VideoQualitySelector.matchesActive(choices.get(1), f720));
    }

    @Test
    public void handlesCinemaUltrawideAndVerticalResolutions() {
        assertEquals(1080, VideoQualitySelector.resolutionBucket(1920, 800));
        assertEquals(1080, VideoQualitySelector.resolutionBucket(1080, 1920));
        assertEquals(2160, VideoQualitySelector.resolutionBucket(3840, 1600));
        assertEquals(720, VideoQualitySelector.resolutionBucket(1280, 720));
        assertEquals(144, VideoQualitySelector.resolutionBucket(256, 144));
    }

    private static FormatItem stubTrackFormat(String id, String codecs, int w, int h, boolean isDefault) {
        VideoTrack track = new VideoTrack(TrackSelectorManager.RENDERER_INDEX_VIDEO);
        if (!isDefault) {
            track.format = Format.createVideoSampleFormat(id, null, codecs, -1, -1, w, h, 30f, null, null);
        }
        return new FormatItem() {
            @Override public int getId() { return id != null ? id.hashCode() : 0; }
            @Override public String getFormatId() { return id; }
            @Override public CharSequence getTitle() { return null; }
            @Override public boolean isDefault() { return isDefault; }
            @Override public boolean isSelected() { return false; }
            @Override public boolean isPreset() { return false; }
            @Override public float getFrameRate() { return 30f; }
            @Override public String getLanguage() { return null; }
            @Override public int getWidth() { return isDefault ? 0 : w; }
            @Override public int getHeight() { return isDefault ? 0 : h; }
            @Override public int getType() { return FormatItem.TYPE_VIDEO; }
            @Override public MediaTrack getTrack() { return track; }
        };
    }

    @Test
    public void rejectsDisabledAndCorruptibleAutoFormats() {
        // null & NO_VIDEO (isDefault=true, null Format)
        assertTrue(VideoQualitySelector.isVideoDisabledOrCorrupted(null));
        assertTrue(VideoQualitySelector.isVideoDisabledOrCorrupted(stubTrackFormat(null, null, 0, 0, true)));
        // FormatItem.VIDEO_AUTO shape: both id and codecs are null -> deserializes to NO_VIDEO on reload!
        assertTrue(VideoQualitySelector.isVideoDisabledOrCorrupted(
                stubTrackFormat(null, null, Integer.MAX_VALUE, Integer.MAX_VALUE, false)));
        assertFalse(VideoQualitySelector.isSafeToPersist(
                stubTrackFormat(null, null, Integer.MAX_VALUE, Integer.MAX_VALUE, false)));
        // Zero dimensions
        assertTrue(VideoQualitySelector.isVideoDisabledOrCorrupted(stubTrackFormat("137", "avc1", 0, 0, false)));

        // Safe Auto ceiling preset (id=null, codecs="vp9") & concrete YouTube tracks MUST pass!
        FormatItem safeAuto = stubTrackFormat(null, "vp9", 1920, 1080, false);
        FormatItem concrete = stubTrackFormat("247", "vp9", 1280, 720, false);
        FormatItem idOnly = stubTrackFormat("18", null, 640, 360, false);
        assertFalse(VideoQualitySelector.isVideoDisabledOrCorrupted(safeAuto));
        assertTrue(VideoQualitySelector.isSafeToPersist(safeAuto));
        assertTrue(VideoQualitySelector.isSafeToPersist(concrete));
        assertTrue(VideoQualitySelector.isSafeToPersist(idOnly));
    }
}
