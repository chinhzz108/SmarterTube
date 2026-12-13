package com.google.android.exoplayer2.source.sabr.parser;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.source.sabr.manifest.SabrManifest;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.BrokenPartError;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.BrokenResponseError;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.PoTokenError;
import com.google.android.exoplayer2.source.sabr.parser.exceptions.UnknownPartError;
import com.google.android.exoplayer2.source.sabr.parser.misc.SabrExtractorInput;
import com.google.android.exoplayer2.source.sabr.parser.models.AudioSelector;
import com.google.android.exoplayer2.source.sabr.parser.ump.UMPPart;
import com.google.android.exoplayer2.source.sabr.parser.ump.UMPPartId;
import com.google.android.exoplayer2.source.sabr.protos.misc.FormatId;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.FormatInitializationMetadata;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.MediaHeader;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.NextRequestPolicy;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.PlaybackCookie;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.ReloadPlayerResponse;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.SabrRedirect;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.StreamProtectionStatus;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.StreamProtectionStatus.Status;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.StreamerContext;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.StreamerContext.ClientInfo;
import com.google.android.exoplayer2.testutil.FakeExtractorInput;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.annotation.Config;

/**
 * A response whose bytes don't read as UMP parts: the errors say where in the response it went wrong (see BrokenResponseError), and a
 * payload that isn't the protobuf its id says is one of them, not a failure of the connection
 */
@RunWith(AndroidJUnit4.class)
@Config(sdk = 28)
public class SabrStreamBrokenResponseTest {
    private static final int ITAG = 140;
    private static final int UNKNOWN_PART_ID = 120;

    /**
     * The parts read before it, with their sizes, and the bytes the parts were read to: a read that went out of step in the middle
     */
    @Test
    public void anUnknownPartTellsThePartsBeforeIt() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        part(out, UMPPartId.FORMAT_INITIALIZATION_METADATA, formatMetadata());
        part(out, UNKNOWN_PART_ID, new byte[] {1, 2, 3});

        BrokenResponseError error = readFailure(out.toByteArray());

        assertTrue(error instanceof UnknownPartError);
        assertTrue(error.getMessage(), error.getMessage().contains("Unknown part encountered: id=" + UNKNOWN_PART_ID + ", size=3"));
        assertTrue(error.getMessage(), error.getMessage().contains(", after parts " + UMPPartId.FORMAT_INITIALIZATION_METADATA + ":"
                + formatMetadata().length + " " + UNKNOWN_PART_ID + ":3"));
    }

    /**
     * A response that isn't UMP from its first byte (a page, bytes the connection should have decoded) has no part before it
     */
    @Test
    public void aFirstPartThatIsUnknownHasOnlyItselfInTheTrail() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        part(out, UNKNOWN_PART_ID, new byte[] {60, 33, 68});

        BrokenResponseError error = readFailure(out.toByteArray());

        assertTrue(error.getMessage(), error.getMessage().contains(", after parts " + UNKNOWN_PART_ID + ":3"));
    }

    /**
     * The next response's parts start the trail again: the first part of this one isn't told after the last one's
     */
    @Test
    public void theTrailStartsAgainWithAResponse() throws Exception {
        SabrStream sabrStream = newStream();
        ByteArrayOutputStream first = new ByteArrayOutputStream();
        part(first, UMPPartId.FORMAT_INITIALIZATION_METADATA, formatMetadata());
        read(sabrStream, first.toByteArray());

        ByteArrayOutputStream second = new ByteArrayOutputStream();
        part(second, UNKNOWN_PART_ID, new byte[] {9});

        try {
            read(sabrStream, second.toByteArray());
            fail("An unknown part is a broken response");
        } catch (BrokenResponseError error) {
            assertTrue(error.getMessage(), error.getMessage().contains(", after parts " + UNKNOWN_PART_ID + ":1"));
        }
    }

    /**
     * Its id is a known part's and its size is right: the bytes of its payload aren't the message (DMQEWB9B #1: "Protocol message tag
     * had invalid wire type" in a NextRequestPolicy)
     */
    @Test
    public void aPayloadThatIsNotItsMessageIsABrokenPart() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // Field 15, wire type 7: no such wire type
        part(out, UMPPartId.NEXT_REQUEST_POLICY, new byte[] {0x7F});

        BrokenResponseError error = readFailure(out.toByteArray());

        assertTrue(error instanceof BrokenPartError);
        assertTrue(error.getMessage(), error.getMessage().contains("InvalidProtocolBufferException"));
        assertTrue(error.getMessage(), error.getMessage().contains(", after parts " + UMPPartId.NEXT_REQUEST_POLICY + ":1"));
    }

    /**
     * A size read out of step is past what an int holds (FVNAAYZD #15: -1721324469): it can't be skipped, which isn't a read that failed
     */
    @Test
    public void aNegativeSizeIsABrokenPart() {
        UMPPart part = new UMPPart(87, -1_721_324_469, new FakeExtractorInput.Builder().setData(new byte[16]).build());

        try {
            part.skip();
            fail("A negative size can't be skipped");
        } catch (BrokenPartError error) {
            assertEquals("Cannot skip part with the id: 87, and size: -1721324469", error.getMessage());
        }
    }

    /**
     * What the chunk source adds: what the response was
     */
    @Test
    public void theResponseIsToldAfterThePartsAndLeavesOutWhatIsNotKnown() {
        BrokenResponseError error = new UnknownPartError("Unknown part encountered: id=120, size=3, position=5");
        error.setPartTrail("120:3");
        error.setResponse("application/vnd.yt-ump", "gzip", 4_096, 1_024);

        assertEquals("Unknown part encountered: id=120, size=3, position=5, after parts 120:3, content type: application/vnd.yt-ump"
                + ", content encoding: gzip, content length: 4096, loaded: 1024", error.getMessage());

        error.setResponse(null, null, -1, -1);

        assertEquals("Unknown part encountered: id=120, size=3, position=5, after parts 120:3", error.getMessage());
    }

    /**
     * Regression test for cached SABR UMP replay: skipping session control parts (NEXT_REQUEST_POLICY,
     * SABR_REDIRECT, STREAM_PROTECTION_STATUS, RELOAD_PLAYER_RESPONSE) MUST consume their payloads via
     * part.skip() so subsequent MEDIA_HEADER / MEDIA / MEDIA_END / END_OF_TRACK parts stay perfectly
     * aligned without throwing UnknownPartError or leaking stale ATTESTATION_PENDING / backoff state.
     */
    @Test
    public void replayingCachedUmpSkipsControlPayloadsCleanlyAndExtractsMediaAndEot() throws Exception {
        byte[] mediaBytes = "HELLO_CACHED_MUSIC_SEGMENT".getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        part(out, UMPPartId.STREAM_PROTECTION_STATUS,
                StreamProtectionStatus.newBuilder().setStatus(Status.ATTESTATION_PENDING).build().toByteArray());
        part(out, UMPPartId.SABR_REDIRECT,
                SabrRedirect.newBuilder().setRedirectUrl("https://rr9.googlevideo.com/videoplayback").build().toByteArray());
        part(out, UMPPartId.NEXT_REQUEST_POLICY,
                NextRequestPolicy.newBuilder().setBackoffTimeMs(60_000).build().toByteArray());
        part(out, UMPPartId.RELOAD_PLAYER_RESPONSE,
                ReloadPlayerResponse.getDefaultInstance().toByteArray());
        part(out, UMPPartId.FORMAT_INITIALIZATION_METADATA, formatMetadata());
        part(out, UMPPartId.MEDIA_HEADER, MediaHeader.newBuilder()
                .setHeaderId(1)
                .setVideoId("test")
                .setItag(ITAG)
                .setFormatId(FormatId.newBuilder().setItag(ITAG).build())
                .setSequenceNumber(1)
                .setStartMs(0)
                .setDurationMs(5_000)
                .build().toByteArray());
        ByteArrayOutputStream mediaPart = new ByteArrayOutputStream();
        mediaPart.write(1); // headerId varint = 1
        mediaPart.write(mediaBytes);
        part(out, UMPPartId.MEDIA, mediaPart.toByteArray());
        part(out, UMPPartId.MEDIA_END, new byte[] {1});
        part(out, UMPPartId.END_OF_TRACK, new byte[0]);

        SabrStream sabrStream = newStream();
        String originalUrl = sabrStream.getUrl();
        sabrStream.setReplayingCache(true);

        SabrExtractorInput input = new SabrExtractorInput(sabrStream);
        input.init(new FakeExtractorInput.Builder().setData(out.toByteArray()).build());
        ByteArrayOutputStream extracted = new ByteArrayOutputStream();
        byte[] buffer = new byte[16];
        int n;
        while ((n = input.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
            extracted.write(buffer, 0, n);
        }

        assertArrayEquals(mediaBytes, extracted.toByteArray());
        assertNull(sabrStream.getUnthrownError());
        assertEquals(0, sabrStream.getBackoffTimeMs());
        assertEquals(originalUrl, sabrStream.getUrl());
        assertTrue(sabrStream.isEndOfTrackReached());
        assertEquals(5_000L, sabrStream.getSegmentStartTimeMs(ITAG));
    }

    /**
     * Verifies {@link SabrStream#isProtectionOk()} gates background prefetch until the server
     * confirms Status.OK, and {@link SabrStream#createStreamerContext(byte[])} overrides only the
     * prefetch request's playbackCookie without mutating the live stream's cookie.
     */
    @Test
    public void protectionOkGateAndRollingPlaybackCookieOverride() throws Exception {
        SabrStream sabrStream = newStream();
        assertFalse(sabrStream.isProtectionOk());

        // ATTESTATION_PENDING keeps prefetch gate closed and records unthrown PoTokenError
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        part(pending, UMPPartId.STREAM_PROTECTION_STATUS,
                StreamProtectionStatus.newBuilder().setStatus(Status.ATTESTATION_PENDING).build().toByteArray());
        read(sabrStream, pending.toByteArray());
        assertFalse(sabrStream.isProtectionOk());
        assertNotNull(sabrStream.getUnthrownError());
        assertTrue(sabrStream.getUnthrownError() instanceof PoTokenError);

        // Status.OK + NextRequestPolicy opens prefetch gate and sets live playbackCookie
        PlaybackCookie liveCookie = PlaybackCookie.newBuilder().setResolution(1080).setField2(111).build();
        PlaybackCookie prefetchCookie = PlaybackCookie.newBuilder().setResolution(1080).setField2(222).build();
        ByteArrayOutputStream okResp = new ByteArrayOutputStream();
        part(okResp, UMPPartId.STREAM_PROTECTION_STATUS,
                StreamProtectionStatus.newBuilder().setStatus(Status.OK).build().toByteArray());
        part(okResp, UMPPartId.NEXT_REQUEST_POLICY,
                NextRequestPolicy.newBuilder().setPlaybackCookie(liveCookie).build().toByteArray());
        read(sabrStream, okResp.toByteArray());

        assertTrue(sabrStream.isProtectionOk());
        assertNull(sabrStream.getUnthrownError());

        StreamerContext liveCtx = sabrStream.createStreamerContext();
        assertArrayEquals(liveCookie.toByteArray(), liveCtx.getPlaybackCookie().toByteArray());

        StreamerContext prefetchCtx = sabrStream.createStreamerContext(prefetchCookie.toByteArray());
        assertArrayEquals(prefetchCookie.toByteArray(), prefetchCtx.getPlaybackCookie().toByteArray());

        // Live stream cookie remains untouched after prefetch override
        assertArrayEquals(liveCookie.toByteArray(), sabrStream.createStreamerContext().getPlaybackCookie().toByteArray());
    }

    @Test
    public void extractsLatestRollingPlaybackCookieFromUmpSkippingLargeMedia() throws Exception {
        PlaybackCookie cookie1 = PlaybackCookie.newBuilder().setResolution(1080).setField2(42).build();
        PlaybackCookie cookie2 = PlaybackCookie.newBuilder().setResolution(1080).setField2(99).build();

        ByteArrayOutputStream ump = new ByteArrayOutputStream();
        writeVarPart(ump, UMPPartId.NEXT_REQUEST_POLICY,
                NextRequestPolicy.newBuilder().setPlaybackCookie(cookie1).build().toByteArray());
        byte[] fakeMedia = new byte[20_000];
        fakeMedia[0] = 1;
        writeVarPart(ump, UMPPartId.MEDIA, fakeMedia);
        writeVarPart(ump, UMPPartId.NEXT_REQUEST_POLICY,
                NextRequestPolicy.newBuilder().setPlaybackCookie(cookie2).build().toByteArray());

        File tmp = Files.createTempFile("sabr_cookie_test", ".ump").toFile();
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(ump.toByteArray());
            }
            byte[] extracted = SabrManifest.extractPlaybackCookieFromUmp(tmp);
            assertNotNull(extracted);
            assertArrayEquals(cookie2.toByteArray(), extracted);

            ByteArrayOutputStream noCookie = new ByteArrayOutputStream();
            writeVarPart(noCookie, UMPPartId.NEXT_REQUEST_POLICY,
                    NextRequestPolicy.newBuilder().setBackoffTimeMs(250).build().toByteArray());
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(noCookie.toByteArray());
            }
            assertNull(SabrManifest.extractPlaybackCookieFromUmp(tmp));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void writeVarPart(ByteArrayOutputStream out, int partId, byte[] payload) throws Exception {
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

    private static BrokenResponseError readFailure(byte[] response) throws Exception {
        try {
            read(newStream(), response);
        } catch (BrokenResponseError error) {
            return error;
        }

        fail("A response that doesn't read as parts is a broken response");

        return null;
    }

    private static byte[] formatMetadata() {
        return FormatInitializationMetadata.newBuilder()
                .setFormatId(FormatId.newBuilder().setItag(ITAG).build())
                .setMimeType("audio/mp4; codecs=\"mp4a.40.2\"")
                .build().toByteArray();
    }

    private static SabrStream newStream() {
        SabrStream sabrStream = new SabrStream(
                "https://rr1---sn-primary.googlevideo.com/videoplayback", "", ClientInfo.getDefaultInstance(),
                1, -1, -1, null, false, "test", C.TIME_UNSET);
        sabrStream.setFormatSelector(new AudioSelector("audio", false, FormatId.newBuilder().setItag(ITAG).build()));

        return sabrStream;
    }

    /**
     * Ids and sizes below 128: a one-byte varint each
     */
    private static void part(ByteArrayOutputStream out, int partId, byte[] payload) throws Exception {
        out.write(partId);
        out.write(payload.length);
        out.write(payload);
    }

    private static void read(SabrStream sabrStream, byte[] response) throws Exception {
        SabrExtractorInput input = new SabrExtractorInput(sabrStream);
        input.init(new FakeExtractorInput.Builder().setData(response).build());
        byte[] buffer = new byte[16];

        while (input.read(buffer, 0, buffer.length) != C.RESULT_END_OF_INPUT) {
            // Read to its end
        }
    }
}
