package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.app.Application;

import com.google.android.exoplayer2.source.sabr.parser.ump.UMPPartId;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.NextRequestPolicy;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.PlaybackCookie;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
public class SabrVodDiskCacheTest {

    @Test
    public void extractsLatestRollingPlaybackCookieSkippingLargeMediaPayloads() throws Exception {
        PlaybackCookie cookie1 = PlaybackCookie.newBuilder().setResolution(1080).setField2(42).build();
        PlaybackCookie cookie2 = PlaybackCookie.newBuilder().setResolution(1080).setField2(99).build();

        ByteArrayOutputStream ump = new ByteArrayOutputStream();
        // First NextRequestPolicy with cookie1
        writePart(ump, UMPPartId.NEXT_REQUEST_POLICY,
                NextRequestPolicy.newBuilder().setPlaybackCookie(cookie1).build().toByteArray());
        // Large 20 KB MEDIA part (tests multi-byte UMP varint size + raf.seek() skip!)
        byte[] fakeMedia = new byte[20_000];
        fakeMedia[0] = 1;
        writePart(ump, UMPPartId.MEDIA, fakeMedia);
        // Newer NextRequestPolicy with cookie2
        writePart(ump, UMPPartId.NEXT_REQUEST_POLICY,
                NextRequestPolicy.newBuilder().setPlaybackCookie(cookie2).build().toByteArray());

        File tmp = Files.createTempFile("sabr_cookie_test", ".ump").toFile();
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(ump.toByteArray());
            }
            byte[] extracted = SabrVodDiskCache.extractPlaybackCookieFromUmp(tmp);
            assertNotNull(extracted);
            assertArrayEquals(cookie2.toByteArray(), extracted);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    @Test
    public void returnsNullForMissingOrEmptyCookie() throws Exception {
        File tmp = Files.createTempFile("sabr_no_cookie_test", ".ump").toFile();
        try {
            ByteArrayOutputStream ump = new ByteArrayOutputStream();
            writePart(ump, UMPPartId.NEXT_REQUEST_POLICY,
                    NextRequestPolicy.newBuilder().setBackoffTimeMs(250).build().toByteArray());
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(ump.toByteArray());
            }
            assertNull(SabrVodDiskCache.extractPlaybackCookieFromUmp(tmp));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void writePart(ByteArrayOutputStream out, int partId, byte[] payload) throws Exception {
        writeUmpVarInt(out, partId);
        writeUmpVarInt(out, payload.length);
        out.write(payload);
    }

    private static void writeUmpVarInt(ByteArrayOutputStream out, int value) {
        if (value < 128) {
            out.write(value);
        } else if (value < 16_384) {
            out.write((value & 0x3F) | 0x80);
            out.write((value >> 6) & 0xFF);
        } else {
            out.write((value & 0x1F) | 0xC0);
            out.write((value >> 5) & 0xFF);
            out.write((value >> 13) & 0xFF);
        }
    }
}
