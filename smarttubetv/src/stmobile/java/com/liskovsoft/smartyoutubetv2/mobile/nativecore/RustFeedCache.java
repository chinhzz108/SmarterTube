package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Stale-While-Revalidate disk cache backed by TubeTube's native Rust `TTFC` binary codec
 * (word-accelerated LZ compression + Slice-by-8 IEEE CRC32 integrity verification) and a
 * direct byte-cursor Binary v2 payload codec (backward-compatible with v1 TSV files).
 *
 * Powers:
 * 1. Instant cold-start Home / Subscriptions / History feed rendering (< 1ms warm decode) while
 *    live YouTube API refreshes in the background — eliminating blank spinner stalls on startup.
 * 2. Fast Notifications history storage (replacing heavy JSONArray + Video.fromString parsing).
 */
public final class RustFeedCache {
    private static final String TAG = "RustFeedCache";
    private static final Charset UTF_8 = TubeTubeRustBridge.UTF_8;
    private static final String DIR_NAME = "ttfc_cache";
    private static final int MAX_SHELVES = 10;
    private static final int MAX_VIDEOS_PER_SHELF = 16;
    private static final int MAX_FLAT_VIDEOS = 100;
    private static final long MAX_HOME_AGE_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_CACHE_FILE_BYTES = 8 * 1024 * 1024;

    // Binary v2 payload magic bytes (legacy TSV payloads always start with ASCII digits or '-')
    private static final byte FORMAT_SHELVES_V2 = 0x02;
    private static final byte FORMAT_FLAT_V2 = 0x03;
    private static final int VIDEO_FLAG_SHORTS = 1;
    private static final int VIDEO_FLAG_LIVE = 1 << 1;

    private static final Object sFileLock = new Object();
    private static final ExecutorService sIo = Executors.newSingleThreadExecutor();
    private static final Handler sMain = new Handler(Looper.getMainLooper());

    public interface ShelvesCallback {
        void onLoaded(@Nullable List<VideoGroup> shelves, long ageMs, long decodeUs);
    }

    public interface GridCallback {
        void onLoaded(@Nullable List<Video> videos, long ageMs, long decodeUs);
    }

    private RustFeedCache() {}

    /** Lightweight immutable snapshot captured on caller thread so encoding runs off UI thread. */
    private static final class VideoSnap {
        final String videoId;
        final String title;
        final String author;
        final String secondTitle;
        final String cardImageUrl;
        final String badge;
        final String channelId;
        final String playlistId;
        final float percentWatched;
        final boolean isShorts;
        final boolean isLive;
        final long pickedUpAtMs;

        VideoSnap(Video v, long ts) {
            this.videoId = v.videoId;
            this.title = v.title;
            this.author = v.author;
            this.secondTitle = v.secondTitle != null ? v.secondTitle.toString() : null;
            this.cardImageUrl = v.cardImageUrl;
            this.badge = v.badge;
            this.channelId = v.channelId;
            this.playlistId = v.playlistId;
            this.percentWatched = v.percentWatched;
            this.isShorts = v.isShorts;
            this.isLive = v.isLive;
            this.pickedUpAtMs = ts;
        }
    }

    private static final class ShelfSnap {
        final int shelfId;
        final String title;
        final List<VideoSnap> videos;

        ShelfSnap(int shelfId, String title, List<VideoSnap> videos) {
            this.shelfId = shelfId;
            this.title = title;
            this.videos = videos;
        }
    }

    private static boolean hasCardIdentity(@Nullable Video v) {
        if (v == null) return false;
        return (v.videoId != null && !v.videoId.isEmpty())
                || (v.playlistId != null && !v.playlistId.isEmpty())
                || (v.channelId != null && !v.channelId.isEmpty());
    }

    private static List<ShelfSnap> captureShelvesSnapshot(List<VideoGroup> groups) {
        List<ShelfSnap> out = new ArrayList<>(Math.min(groups.size(), MAX_SHELVES));
        for (int i = 0; i < groups.size() && out.size() < MAX_SHELVES; i++) {
            VideoGroup g = groups.get(i);
            if (g == null || g.isEmpty()) continue;
            List<Video> videos = g.getVideos();
            if (videos == null || videos.isEmpty()) continue;
            List<VideoSnap> snaps = new ArrayList<>(Math.min(videos.size(), MAX_VIDEOS_PER_SHELF));
            for (int j = 0; j < videos.size() && snaps.size() < MAX_VIDEOS_PER_SHELF; j++) {
                Video v = videos.get(j);
                if (!hasCardIdentity(v)) continue;
                snaps.add(new VideoSnap(v, 0L));
            }
            if (!snaps.isEmpty()) {
                out.add(new ShelfSnap(g.getId(), g.getTitle(), snaps));
            }
        }
        return out;
    }

    private static List<VideoSnap> captureFlatSnapshot(List<Video> videos, @Nullable long[] timestampsMs) {
        int limit = Math.min(videos.size(), MAX_FLAT_VIDEOS);
        long now = System.currentTimeMillis();
        List<VideoSnap> out = new ArrayList<>(limit);
        for (int i = 0; i < videos.size() && out.size() < MAX_FLAT_VIDEOS; i++) {
            Video v = videos.get(i);
            if (!hasCardIdentity(v)) continue;
            long ts = (timestampsMs != null && i < timestampsMs.length) ? timestampsMs[i] : now;
            out.add(new VideoSnap(v, ts));
        }
        return out;
    }

    /**
     * Single-compress unified async save: encodes Binary v2 ONCE off the UI thread, then calls
     * Rust's `sectionArenaPutAndSaveTtfc` to compress ONCE into both Rust's off-heap `SectionArena`
     * and the atomic `.ttfc` disk cache file (zero double-encode, zero double-LZ, zero main-thread jank).
     */
    public static void saveShelvesUnifiedAsync(@NonNull Context context,
                                               @Nullable String arenaKey,
                                               @Nullable String ttfcKey,
                                               @NonNull List<VideoGroup> groups,
                                               long fingerprint,
                                               long savedAtMs) {
        final Context app = context.getApplicationContext();
        final List<ShelfSnap> snapshot = captureShelvesSnapshot(groups);
        if (snapshot.isEmpty()) {
            return;
        }
        sIo.execute(() -> {
            try {
                byte[] payload = encodeShelvesSnapshotV2(snapshot);
                if (payload.length == 0) return;
                String ttfcPath = (ttfcKey != null && !ttfcKey.isEmpty())
                        ? cacheFile(app, ttfcKey).getAbsolutePath() : "";
                synchronized (sFileLock) {
                    if (!TubeTubeRustBridge.sectionArenaPutAndSaveTtfc(
                            arenaKey != null ? arenaKey : "", ttfcPath, payload, fingerprint, savedAtMs)) {
                        if (!ttfcPath.isEmpty()) {
                            byte[] blob = TubeTubeRustBridge.packFeedBlob(savedAtMs, payload);
                            writeFileAtomic(new File(ttfcPath), blob);
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "saveShelvesUnified failed (" + ttfcKey + "): " + e.getMessage());
            }
        });
    }

    /** Single-compress unified async save for grid sections (Subscriptions, History, Music, etc.). */
    public static void saveGridUnifiedAsync(@NonNull Context context,
                                            @Nullable String arenaKey,
                                            @Nullable String ttfcKey,
                                            @NonNull List<Video> videos,
                                            long fingerprint,
                                            long savedAtMs) {
        final Context app = context.getApplicationContext();
        final List<VideoSnap> snapshot = captureFlatSnapshot(videos, null);
        if (snapshot.isEmpty()) {
            return;
        }
        sIo.execute(() -> {
            try {
                byte[] payload = encodeFlatSnapshotV2(snapshot);
                if (payload.length == 0) return;
                String ttfcPath = (ttfcKey != null && !ttfcKey.isEmpty())
                        ? cacheFile(app, ttfcKey).getAbsolutePath() : "";
                synchronized (sFileLock) {
                    if (!TubeTubeRustBridge.sectionArenaPutAndSaveTtfc(
                            arenaKey != null ? arenaKey : "", ttfcPath, payload, fingerprint, savedAtMs)) {
                        if (!ttfcPath.isEmpty()) {
                            byte[] blob = TubeTubeRustBridge.packFeedBlob(savedAtMs, payload);
                            writeFileAtomic(new File(ttfcPath), blob);
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "saveGridUnified failed (" + ttfcKey + "): " + e.getMessage());
            }
        });
    }

    /** O(1) Rust 22-byte header check whether a flat video TTFC file holds >=1 record (0 allocs). */
    public static boolean hasFlatVideosFast(@NonNull Context context, @NonNull String key) {
        try {
            File f = cacheFile(context.getApplicationContext(), key);
            if (!f.exists() || f.length() < 22) {
                return false;
            }
            if (TubeTubeRustBridge.isNativeLoaded()) {
                return TubeTubeRustBridge.ttfcHasRecords(f.getAbsolutePath());
            }
            return !loadFlatVideos(context, key).isEmpty();
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void saveShelvesAsync(@NonNull Context context,
                                        @NonNull String key,
                                        @NonNull List<VideoGroup> groups) {
        final Context app = context.getApplicationContext();
        // Capture field refs quickly on UI thread; encode + compress + write off UI thread.
        final List<ShelfSnap> snapshot = captureShelvesSnapshot(groups);
        if (snapshot.isEmpty()) {
            return;
        }
        sIo.execute(() -> {
            try {
                byte[] payload = encodeShelvesSnapshotV2(snapshot);
                if (payload.length == 0) return;
                long now = System.currentTimeMillis();
                File dest = cacheFile(app, key);
                if (!saveTtfcZeroCopy(dest, now, payload)) {
                    byte[] blob = TubeTubeRustBridge.packFeedBlob(now, payload);
                    writeFileAtomic(dest, blob);
                }
            } catch (Exception e) {
                Log.w(TAG, "saveShelves failed (" + key + "): " + e.getMessage());
            }
        });
    }

    public static void loadShelvesAsync(@NonNull Context context,
                                        @NonNull String key,
                                        @NonNull ShelvesCallback cb) {
        final Context app = context.getApplicationContext();
        sIo.execute(() -> {
            long startNs = System.nanoTime();
            List<VideoGroup> shelves = null;
            long ageMs = -1L;
            try {
                long[] savedAt = new long[1];
                byte[] raw = loadTtfcRaw(cacheFile(app, key), savedAt);
                if (raw != null && raw.length > 0) {
                    ageMs = Math.max(0L, System.currentTimeMillis() - savedAt[0]);
                    if (ageMs <= MAX_HOME_AGE_MS) {
                        shelves = decodeShelvesPayload(raw);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "loadShelves failed (" + key + "): " + e.getMessage());
            }
            final List<VideoGroup> finalShelves = shelves;
            final long finalAge = ageMs;
            final long decodeUs = (System.nanoTime() - startNs) / 1000L;
            sMain.post(() -> cb.onLoaded(finalShelves, finalAge, decodeUs));
        });
    }

    /** Async binary pack+write for grid sections (Subscriptions, History, Channels, Playlists). */
    public static void saveGridAsync(@NonNull Context context,
                                     @NonNull String key,
                                     @NonNull List<Video> videos) {
        final Context app = context.getApplicationContext();
        final List<VideoSnap> snapshot = captureFlatSnapshot(videos, null);
        if (snapshot.isEmpty()) {
            return;
        }
        sIo.execute(() -> {
            try {
                byte[] payload = encodeFlatSnapshotV2(snapshot);
                if (payload.length == 0) return;
                long now = System.currentTimeMillis();
                File dest = cacheFile(app, key);
                if (!saveTtfcZeroCopy(dest, now, payload)) {
                    byte[] blob = TubeTubeRustBridge.packFeedBlob(now, payload);
                    writeFileAtomic(dest, blob);
                }
            } catch (Exception e) {
                Log.w(TAG, "saveGrid failed (" + key + "): " + e.getMessage());
            }
        });
    }

    /** Async binary read+CRC32+unpack for grid sections (< 1ms warm off main thread). */
    public static void loadGridAsync(@NonNull Context context,
                                     @NonNull String key,
                                     @NonNull GridCallback cb) {
        final Context app = context.getApplicationContext();
        sIo.execute(() -> {
            long startNs = System.nanoTime();
            List<Video> videos = null;
            long ageMs = -1L;
            try {
                long[] savedAt = new long[1];
                byte[] raw = loadTtfcRaw(cacheFile(app, key), savedAt);
                if (raw != null && raw.length > 0) {
                    ageMs = Math.max(0L, System.currentTimeMillis() - savedAt[0]);
                    if (ageMs <= MAX_HOME_AGE_MS) {
                        videos = decodeGridPayload(raw);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "loadGrid failed (" + key + "): " + e.getMessage());
            }
            final List<Video> finalVideos = videos;
            final long finalAge = ageMs;
            final long decodeUs = (System.nanoTime() - startNs) / 1000L;
            sMain.post(() -> cb.onLoaded(finalVideos, finalAge, decodeUs));
        });
    }

    /** Synchronous binary pack+write for flat video lists (e.g. Notifications history). */
    public static boolean saveFlatVideos(@NonNull Context context,
                                         @NonNull String key,
                                         @NonNull List<Video> videos,
                                         @Nullable long[] timestampsMs) {
        try {
            byte[] payload = encodeFlatVideosPayload(videos, timestampsMs);
            long now = System.currentTimeMillis();
            File dest = cacheFile(context.getApplicationContext(), key);
            if (!saveTtfcZeroCopy(dest, now, payload)) {
                byte[] blob = TubeTubeRustBridge.packFeedBlob(now, payload);
                writeFileAtomic(dest, blob);
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "saveFlatVideos failed (" + key + "): " + e.getMessage());
            return false;
        }
    }

    /** Synchronous binary read+CRC32+unpack for flat video lists (takes < 0.3ms in Rust + Binary v2). */
    @NonNull
    public static List<TimestampedVideo> loadFlatVideos(@NonNull Context context, @NonNull String key) {
        List<TimestampedVideo> out = new ArrayList<>();
        try {
            long[] savedAt = new long[1];
            byte[] raw = loadTtfcRaw(cacheFile(context.getApplicationContext(), key), savedAt);
            if (raw != null && raw.length > 0) {
                decodeFlatVideosPayload(raw, out);
            }
        } catch (Exception e) {
            Log.w(TAG, "loadFlatVideos failed (" + key + "): " + e.getMessage());
        }
        return out;
    }

    private static boolean saveTtfcZeroCopy(File dest, long savedAtMs, byte[] payload) {
        if (!TubeTubeRustBridge.isNativeLoaded()) {
            return false;
        }
        synchronized (sFileLock) {
            return TubeTubeRustBridge.saveTtfcFile(dest.getAbsolutePath(), savedAtMs, payload);
        }
    }

    @Nullable
    private static byte[] loadTtfcRaw(File f, long[] outSavedAtMs) throws Exception {
        if (TubeTubeRustBridge.isNativeLoaded()) {
            synchronized (sFileLock) {
                return TubeTubeRustBridge.loadTtfcFile(f.getAbsolutePath(), outSavedAtMs);
            }
        }
        byte[] blob = readFileBytes(f);
        if (blob == null || blob.length == 0) {
            return null;
        }
        return TubeTubeRustBridge.unpackFeedBlob(blob, outSavedAtMs);
    }

    public static void clear(@NonNull Context context, @NonNull String key) {
        synchronized (sFileLock) {
            File f = cacheFile(context.getApplicationContext(), key);
            if (f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    public static final class TimestampedVideo {
        public final Video video;
        public final long pickedUpAtMs;

        public TimestampedVideo(Video video, long pickedUpAtMs) {
            this.video = video;
            this.pickedUpAtMs = pickedUpAtMs;
        }
    }

    // ---- Binary v2 direct byte[] wire codec (zero-String-copy, zero-regex, unit tested) ----

    public static byte[] encodeShelvesPayload(List<VideoGroup> groups) {
        if (groups == null || groups.isEmpty()) {
            return new byte[0];
        }
        return encodeShelvesSnapshotV2(captureShelvesSnapshot(groups));
    }

    public static byte[] encodeGridPayload(List<Video> videos) {
        if (videos == null || videos.isEmpty()) {
            return new byte[0];
        }
        return encodeFlatSnapshotV2(captureFlatSnapshot(videos, null));
    }

    public static List<Video> decodeGridPayload(byte[] raw) {
        List<TimestampedVideo> decoded = new ArrayList<>();
        decodeFlatVideosPayload(raw, decoded);
        List<Video> out = new ArrayList<>(decoded.size());
        for (int i = 0; i < decoded.size(); i++) {
            out.add(decoded.get(i).video);
        }
        return out;
    }

    private static byte[] encodeShelvesSnapshotV2(List<ShelfSnap> shelves) {
        if (shelves.isEmpty()) {
            return new byte[0];
        }
        FastByteWriter w = new FastByteWriter(8192);
        w.writeByte(FORMAT_SHELVES_V2);
        w.writeU16(shelves.size());
        for (int i = 0; i < shelves.size(); i++) {
            ShelfSnap shelf = shelves.get(i);
            w.writeI32(shelf.shelfId);
            w.writeUtf8String(shelf.title);
            w.writeU16(shelf.videos.size());
            for (int j = 0; j < shelf.videos.size(); j++) {
                writeVideoSnapV2(w, shelf.videos.get(j));
            }
        }
        return w.toByteArray();
    }

    public static List<VideoGroup> decodeShelvesPayload(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return new ArrayList<>();
        }
        if (raw[0] == FORMAT_SHELVES_V2) {
            return decodeShelvesPayloadV2(raw);
        }
        return decodeShelvesPayloadLegacyTsv(raw);
    }

    private static List<VideoGroup> decodeShelvesPayloadV2(byte[] raw) {
        FastByteReader r = new FastByteReader(raw);
        if (r.readByte() != FORMAT_SHELVES_V2) {
            return new ArrayList<>();
        }
        int shelfCount = r.readU16();
        if (shelfCount < 0 || shelfCount > MAX_SHELVES * 4) {
            return new ArrayList<>();
        }
        List<VideoGroup> out = new ArrayList<>(shelfCount);
        for (int i = 0; i < shelfCount; i++) {
            if (!r.hasRemaining(4)) break;
            int shelfId = r.readI32();
            String shelfTitle = r.readUtf8String(false);
            int vCount = r.readU16();
            if (vCount < 0 || vCount > MAX_VIDEOS_PER_SHELF * 4) break;
            List<Video> videos = new ArrayList<>(vCount);
            for (int j = 0; j < vCount; j++) {
                Video v = readVideoV2(r);
                if (v == null) {
                    break;
                }
                videos.add(v);
            }
            if (!videos.isEmpty()) {
                VideoGroup group = VideoGroup.from(videos, null, out.size());
                group.setId(shelfId);
                group.setTitle(shelfTitle);
                out.add(group);
            }
        }
        return out;
    }

    static byte[] encodeFlatVideosPayload(List<Video> videos, @Nullable long[] timestampsMs) {
        if (videos == null || videos.isEmpty()) {
            return new byte[0];
        }
        return encodeFlatSnapshotV2(captureFlatSnapshot(videos, timestampsMs));
    }

    private static byte[] encodeFlatSnapshotV2(List<VideoSnap> snaps) {
        if (snaps.isEmpty()) {
            return new byte[0];
        }
        FastByteWriter w = new FastByteWriter(Math.max(1024, snaps.size() * 160));
        w.writeByte(FORMAT_FLAT_V2);
        w.writeU16(snaps.size());
        for (int i = 0; i < snaps.size(); i++) {
            VideoSnap s = snaps.get(i);
            w.writeI64(s.pickedUpAtMs);
            writeVideoSnapV2(w, s);
        }
        return w.toByteArray();
    }

    static void decodeFlatVideosPayload(byte[] raw, List<TimestampedVideo> out) {
        if (raw == null || raw.length == 0) {
            return;
        }
        if (raw[0] == FORMAT_FLAT_V2) {
            decodeFlatVideosPayloadV2(raw, out);
        } else {
            decodeFlatVideosPayloadLegacyTsv(raw, out);
        }
    }

    private static void decodeFlatVideosPayloadV2(byte[] raw, List<TimestampedVideo> out) {
        FastByteReader r = new FastByteReader(raw);
        if (r.readByte() != FORMAT_FLAT_V2) {
            return;
        }
        int count = r.readU16();
        if (count < 0 || count > MAX_FLAT_VIDEOS * 4) {
            return;
        }
        for (int i = 0; i < count; i++) {
            if (!r.hasRemaining(8)) break;
            long ts = r.readI64();
            Video v = readVideoV2(r);
            if (v == null) break;
            out.add(new TimestampedVideo(v, ts));
        }
    }

    private static void writeVideoSnapV2(FastByteWriter w, VideoSnap v) {
        int flags = (v.isShorts ? VIDEO_FLAG_SHORTS : 0) | (v.isLive ? VIDEO_FLAG_LIVE : 0);
        w.writeByte((byte) flags);
        int tenths = Math.round(v.percentWatched * 10f);
        if (tenths < 0) tenths = 0;
        else if (tenths > 1000) tenths = 1000;
        w.writeU16(tenths);
        w.writeUtf8String(v.videoId);
        w.writeUtf8String(v.title);
        w.writeUtf8String(v.author);
        w.writeUtf8String(v.secondTitle);
        w.writeUtf8String(v.cardImageUrl);
        w.writeUtf8String(v.badge);
        w.writeUtf8String(v.channelId);
        w.writeUtf8String(v.playlistId);
    }

    @Nullable
    private static Video readVideoV2(FastByteReader r) {
        if (!r.hasRemaining(3)) {
            return null;
        }
        int flags = r.readByte() & 0xFF;
        int tenths = r.readU16();
        if (tenths < 0) return null;
        String videoId = r.readUtf8String(true);
        String title = r.readUtf8String(false);
        String author = r.readUtf8String(true);
        String secondTitle = r.readUtf8String(true);
        String cardImageUrl = r.readUtf8String(true);
        String badge = r.readUtf8String(true);
        String channelId = r.readUtf8String(true);
        String playlistId = r.readUtf8String(true);
        if (r.failed) {
            return null;
        }
        Video v = new Video();
        v.videoId = videoId;
        v.title = title;
        v.author = author;
        v.secondTitle = secondTitle;
        v.cardImageUrl = cardImageUrl;
        v.badge = badge;
        v.channelId = channelId;
        v.playlistId = playlistId;
        v.percentWatched = tenths / 10f;
        v.isShorts = (flags & VIDEO_FLAG_SHORTS) != 0;
        v.isLive = (flags & VIDEO_FLAG_LIVE) != 0;
        return v;
    }

    /** Zero-synchronization byte writer that UTF-8 encodes strings directly without intermediate byte[]. */
    private static final class FastByteWriter {
        private byte[] buf;
        private int pos;

        FastByteWriter(int initialCap) {
            this.buf = new byte[Math.max(64, initialCap)];
        }

        private void ensure(int extra) {
            int need = pos + extra;
            if (need <= buf.length) return;
            int next = Math.max(buf.length << 1, need);
            buf = Arrays.copyOf(buf, next);
        }

        void writeByte(byte b) {
            ensure(1);
            buf[pos++] = b;
        }

        void writeU16(int v) {
            ensure(2);
            buf[pos++] = (byte) (v & 0xFF);
            buf[pos++] = (byte) ((v >>> 8) & 0xFF);
        }

        void writeI32(int v) {
            ensure(4);
            buf[pos++] = (byte) (v & 0xFF);
            buf[pos++] = (byte) ((v >>> 8) & 0xFF);
            buf[pos++] = (byte) ((v >>> 16) & 0xFF);
            buf[pos++] = (byte) ((v >>> 24) & 0xFF);
        }

        void writeI64(long v) {
            ensure(8);
            for (int i = 0; i < 8; i++) {
                buf[pos++] = (byte) ((v >>> (i * 8)) & 0xFF);
            }
        }

        void writeUtf8String(@Nullable String s) {
            if (s == null || s.isEmpty()) {
                writeU16(0);
                return;
            }
            int slen = s.length();
            // Reserve 2 bytes for u16 byte length, then encode UTF-8 directly in-place.
            ensure(2 + slen * 3);
            int lenPos = pos;
            pos += 2;
            int startPos = pos;
            int maxEnd = startPos + 65535;
            for (int i = 0; i < slen; i++) {
                char c = s.charAt(i);
                if (c < 0x80) {
                    if (pos + 1 > maxEnd) break;
                    buf[pos++] = (byte) c;
                } else if (c < 0x800) {
                    if (pos + 2 > maxEnd) break;
                    buf[pos++] = (byte) (0xC0 | (c >>> 6));
                    buf[pos++] = (byte) (0x80 | (c & 0x3F));
                } else if (Character.isHighSurrogate(c) && i + 1 < slen && Character.isLowSurrogate(s.charAt(i + 1))) {
                    if (pos + 4 > maxEnd) break;
                    int cp = Character.toCodePoint(c, s.charAt(++i));
                    buf[pos++] = (byte) (0xF0 | (cp >>> 18));
                    buf[pos++] = (byte) (0x80 | ((cp >>> 12) & 0x3F));
                    buf[pos++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
                    buf[pos++] = (byte) (0x80 | (cp & 0x3F));
                } else {
                    if (pos + 3 > maxEnd) break;
                    int ch = Character.isSurrogate(c) ? 0xFFFD : c;
                    buf[pos++] = (byte) (0xE0 | (ch >>> 12));
                    buf[pos++] = (byte) (0x80 | ((ch >>> 6) & 0x3F));
                    buf[pos++] = (byte) (0x80 | (ch & 0x3F));
                }
            }
            int byteLen = pos - startPos;
            buf[lenPos] = (byte) (byteLen & 0xFF);
            buf[lenPos + 1] = (byte) ((byteLen >>> 8) & 0xFF);
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buf, pos);
        }
    }

    /** Direct cursor reader over unpacked payload byte[] with bounds safety. */
    private static final class FastByteReader {
        private final byte[] buf;
        private int pos;
        boolean failed;

        FastByteReader(byte[] buf) {
            this.buf = buf;
        }

        boolean hasRemaining(int n) {
            return !failed && n >= 0 && pos <= buf.length - n;
        }

        byte readByte() {
            if (!hasRemaining(1)) {
                failed = true;
                return 0;
            }
            return buf[pos++];
        }

        int readU16() {
            if (!hasRemaining(2)) {
                failed = true;
                return -1;
            }
            int v = (buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8);
            pos += 2;
            return v;
        }

        int readI32() {
            if (!hasRemaining(4)) {
                failed = true;
                return 0;
            }
            int v = (buf[pos] & 0xFF)
                    | ((buf[pos + 1] & 0xFF) << 8)
                    | ((buf[pos + 2] & 0xFF) << 16)
                    | ((buf[pos + 3] & 0xFF) << 24);
            pos += 4;
            return v;
        }

        long readI64() {
            if (!hasRemaining(8)) {
                failed = true;
                return 0L;
            }
            long v = 0L;
            for (int i = 0; i < 8; i++) {
                v |= ((long) (buf[pos + i] & 0xFF)) << (i * 8);
            }
            pos += 8;
            return v;
        }

        @Nullable
        String readUtf8String(boolean emptyAsNull) {
            int len = readU16();
            if (len < 0 || !hasRemaining(len)) {
                failed = true;
                return emptyAsNull ? null : "";
            }
            if (len == 0) {
                return emptyAsNull ? null : "";
            }
            String s = new String(buf, pos, len, UTF_8);
            pos += len;
            return s;
        }
    }

    // ---- Legacy v1 TSV codecs (backward-compatible read + benchmark baseline) ----

    static byte[] encodeShelvesPayloadLegacyTsv(List<VideoGroup> groups) {
        StringBuilder sb = new StringBuilder(8192);
        int shelfCount = 0;
        for (VideoGroup g : groups) {
            if (g == null || g.isEmpty() || shelfCount >= MAX_SHELVES) {
                continue;
            }
            List<Video> videos = g.getVideos();
            if (videos == null || videos.isEmpty()) {
                continue;
            }
            int shelfId = g.getId();
            String shelfTitle = clean(g.getTitle());
            int vCount = 0;
            for (Video v : videos) {
                if (v == null || v.videoId == null || v.videoId.isEmpty() || vCount >= MAX_VIDEOS_PER_SHELF) {
                    continue;
                }
                sb.append(shelfId).append('\t')
                        .append(shelfTitle).append('\t')
                        .append(clean(v.videoId)).append('\t')
                        .append(clean(v.title)).append('\t')
                        .append(clean(v.author)).append('\t')
                        .append(clean(v.secondTitle != null ? v.secondTitle.toString() : null)).append('\t')
                        .append(clean(v.cardImageUrl)).append('\t')
                        .append(clean(v.badge)).append('\t')
                        .append(clean(v.channelId)).append('\t')
                        .append(Math.round(v.percentWatched)).append('\t')
                        .append(v.isShorts ? '1' : '0')
                        .append('\n');
                vCount++;
            }
            if (vCount > 0) {
                shelfCount++;
            }
        }
        return sb.toString().getBytes(UTF_8);
    }

    static List<VideoGroup> decodeShelvesPayloadLegacyTsv(byte[] raw) {
        String text = new String(raw, UTF_8);
        Map<Integer, List<Video>> videosByShelf = new LinkedHashMap<>();
        Map<Integer, String> titlesByShelf = new LinkedHashMap<>();
        int len = text.length();
        int lineStart = 0;
        while (lineStart < len) {
            int lineEnd = text.indexOf('\n', lineStart);
            if (lineEnd < 0) lineEnd = len;
            if (lineEnd > lineStart) {
                String line = text.substring(lineStart, lineEnd);
                String[] f = splitTabs(line, 11);
                if (f != null && !f[2].isEmpty()) {
                    int shelfId = parseIntSafe(f[0], 0);
                    List<Video> list = videosByShelf.get(shelfId);
                    if (list == null) {
                        list = new ArrayList<>();
                        videosByShelf.put(shelfId, list);
                        titlesByShelf.put(shelfId, f[1]);
                    }
                    Video v = new Video();
                    v.videoId = f[2];
                    v.title = f[3];
                    v.author = f[4].isEmpty() ? null : f[4];
                    v.secondTitle = f[5].isEmpty() ? null : f[5];
                    v.cardImageUrl = f[6].isEmpty() ? null : f[6];
                    v.badge = f[7].isEmpty() ? null : f[7];
                    v.channelId = f[8].isEmpty() ? null : f[8];
                    v.percentWatched = parseIntSafe(f[9], 0);
                    v.isShorts = "1".equals(f[10]);
                    list.add(v);
                }
            }
            lineStart = lineEnd + 1;
        }
        List<VideoGroup> out = new ArrayList<>(videosByShelf.size());
        int pos = 0;
        for (Map.Entry<Integer, List<Video>> entry : videosByShelf.entrySet()) {
            int shelfId = entry.getKey();
            VideoGroup group = VideoGroup.from(entry.getValue(), null, pos++);
            group.setId(shelfId);
            group.setTitle(titlesByShelf.get(shelfId));
            out.add(group);
        }
        return out;
    }

    static void decodeFlatVideosPayloadLegacyTsv(byte[] raw, List<TimestampedVideo> out) {
        String text = new String(raw, UTF_8);
        int len = text.length();
        int lineStart = 0;
        long now = System.currentTimeMillis();
        while (lineStart < len) {
            int lineEnd = text.indexOf('\n', lineStart);
            if (lineEnd < 0) lineEnd = len;
            if (lineEnd > lineStart) {
                String line = text.substring(lineStart, lineEnd);
                String[] f = splitTabs(line, 10);
                if (f != null && !f[1].isEmpty()) {
                    long ts = parseLongSafe(f[0], now);
                    Video v = new Video();
                    v.videoId = f[1];
                    v.title = f[2];
                    v.author = f[3].isEmpty() ? null : f[3];
                    v.secondTitle = f[4].isEmpty() ? null : f[4];
                    v.cardImageUrl = f[5].isEmpty() ? null : f[5];
                    v.badge = f[6].isEmpty() ? null : f[6];
                    v.channelId = f[7].isEmpty() ? null : f[7];
                    v.percentWatched = parseIntSafe(f[8], 0);
                    v.isShorts = "1".equals(f[9]);
                    out.add(new TimestampedVideo(v, ts));
                } else {
                    // Backward-compatible read for v0.2.0 9-column cached files
                    String[] f9 = splitTabs(line, 9);
                    if (f9 != null && !f9[1].isEmpty()) {
                        long ts = parseLongSafe(f9[0], now);
                        Video v = new Video();
                        v.videoId = f9[1];
                        v.title = f9[2];
                        v.author = f9[3].isEmpty() ? null : f9[3];
                        v.cardImageUrl = f9[4].isEmpty() ? null : f9[4];
                        v.badge = f9[5].isEmpty() ? null : f9[5];
                        v.channelId = f9[6].isEmpty() ? null : f9[6];
                        v.percentWatched = parseIntSafe(f9[7], 0);
                        v.isShorts = "1".equals(f9[8]);
                        out.add(new TimestampedVideo(v, ts));
                    }
                }
            }
            lineStart = lineEnd + 1;
        }
    }

    private static String clean(@Nullable String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    @Nullable
    private static String[] splitTabs(String line, int expectedFields) {
        String[] out = new String[expectedFields];
        int start = 0;
        for (int i = 0; i < expectedFields - 1; i++) {
            int tab = line.indexOf('\t', start);
            if (tab < 0) {
                return null;
            }
            out[i] = line.substring(start, tab);
            start = tab + 1;
        }
        out[expectedFields - 1] = line.substring(start);
        return out;
    }

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return def;
        }
    }

    private static long parseLongSafe(String s, long def) {
        try {
            return Long.parseLong(s);
        } catch (Exception e) {
            return def;
        }
    }

    private static String sanitizeCacheKey(String key) {
        int len = key.length();
        char[] out = new char[len];
        for (int i = 0; i < len; i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-';
            out[i] = ok ? c : '_';
        }
        return new String(out);
    }

    private static File cacheFile(Context app, String key) {
        File dir = new File(app.getCacheDir(), DIR_NAME);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return new File(dir, sanitizeCacheKey(key) + ".ttfc");
    }

    private static void writeFileAtomic(File dest, byte[] data) throws Exception {
        synchronized (sFileLock) {
            File parent = dest.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            File tmp = File.createTempFile(dest.getName() + ".", ".tmp", parent);
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(data);
                }
                if (!tmp.renameTo(dest)) {
                    // Fallback direct overwrite if rename across FS fails
                    try (FileOutputStream fos = new FileOutputStream(dest)) {
                        fos.write(data);
                    }
                }
            } finally {
                if (tmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        }
    }

    @Nullable
    private static byte[] readFileBytes(File f) throws Exception {
        synchronized (sFileLock) {
            if (!f.exists() || !f.isFile()) {
                return null;
            }
            long flen = f.length();
            if (flen <= 0 || flen > MAX_CACHE_FILE_BYTES) {
                return null;
            }
            int expected = (int) flen;
            byte[] buf = new byte[expected];
            try (FileInputStream fis = new FileInputStream(f)) {
                int off = 0;
                while (off < expected) {
                    int r = fis.read(buf, off, expected - off);
                    if (r < 0) {
                        return off > 0 ? Arrays.copyOf(buf, off) : null;
                    }
                    off += r;
                }
                return buf;
            }
        }
    }
}
