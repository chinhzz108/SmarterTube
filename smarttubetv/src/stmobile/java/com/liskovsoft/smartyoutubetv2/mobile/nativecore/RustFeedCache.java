package com.liskovsoft.smartyoutubetv2.mobile.nativecore;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Stale-While-Revalidate disk cache backed by TubeTube's native Rust `TTFC` binary codec
 * (LZ compression + IEEE CRC32 integrity verification).
 *
 * Powers:
 * 1. Instant cold-start Home / Explore feed rendering (< 5ms from disk) while live YouTube API
 *    refreshes in the background — eliminating blank spinner stalls on startup.
 * 2. Fast Notifications history storage (replacing heavy JSONArray + Video.fromString parsing).
 */
public final class RustFeedCache {
    private static final String TAG = "RustFeedCache";
    private static final String DIR_NAME = "ttfc_cache";
    private static final int MAX_SHELVES = 10;
    private static final int MAX_VIDEOS_PER_SHELF = 16;
    private static final int MAX_FLAT_VIDEOS = 100;
    private static final long MAX_HOME_AGE_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_CACHE_FILE_BYTES = 8 * 1024 * 1024;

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

    public static void saveShelvesAsync(@NonNull Context context,
                                        @NonNull String key,
                                        @NonNull List<VideoGroup> groups) {
        final Context app = context.getApplicationContext();
        // Copy minimal snapshot on caller thread so UI mutations don't race with background IO.
        final byte[] payload = encodeShelvesPayload(groups);
        if (payload.length == 0) {
            return;
        }
        sIo.execute(() -> {
            try {
                long now = System.currentTimeMillis();
                byte[] blob = TubeTubeRustBridge.packFeedBlob(now, payload);
                writeFileAtomic(cacheFile(app, key), blob);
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
                byte[] blob = readFileBytes(cacheFile(app, key));
                if (blob != null && blob.length > 0) {
                    long[] savedAt = new long[1];
                    byte[] raw = TubeTubeRustBridge.unpackFeedBlob(blob, savedAt);
                    if (raw != null && raw.length > 0) {
                        ageMs = Math.max(0L, System.currentTimeMillis() - savedAt[0]);
                        if (ageMs <= MAX_HOME_AGE_MS) {
                            shelves = decodeShelvesPayload(raw);
                        }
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
        final byte[] payload = encodeFlatVideosPayload(videos, null);
        if (payload.length == 0) {
            return;
        }
        sIo.execute(() -> {
            try {
                byte[] blob = TubeTubeRustBridge.packFeedBlob(System.currentTimeMillis(), payload);
                writeFileAtomic(cacheFile(app, key), blob);
            } catch (Exception e) {
                Log.w(TAG, "saveGrid failed (" + key + "): " + e.getMessage());
            }
        });
    }

    /** Async binary read+CRC32+unpack for grid sections (< 3ms off main thread). */
    public static void loadGridAsync(@NonNull Context context,
                                     @NonNull String key,
                                     @NonNull GridCallback cb) {
        final Context app = context.getApplicationContext();
        sIo.execute(() -> {
            long startNs = System.nanoTime();
            List<Video> videos = null;
            long ageMs = -1L;
            try {
                byte[] blob = readFileBytes(cacheFile(app, key));
                if (blob != null && blob.length > 0) {
                    long[] savedAt = new long[1];
                    byte[] raw = TubeTubeRustBridge.unpackFeedBlob(blob, savedAt);
                    if (raw != null && raw.length > 0) {
                        ageMs = Math.max(0L, System.currentTimeMillis() - savedAt[0]);
                        if (ageMs <= MAX_HOME_AGE_MS) {
                            List<TimestampedVideo> decoded = new ArrayList<>();
                            decodeFlatVideosPayload(raw, decoded);
                            videos = new ArrayList<>(decoded.size());
                            for (TimestampedVideo tv : decoded) {
                                videos.add(tv.video);
                            }
                        }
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
            byte[] blob = TubeTubeRustBridge.packFeedBlob(System.currentTimeMillis(), payload);
            writeFileAtomic(cacheFile(context.getApplicationContext(), key), blob);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "saveFlatVideos failed (" + key + "): " + e.getMessage());
            return false;
        }
    }

    /** Synchronous binary read+CRC32+unpack for flat video lists (takes < 0.5ms in Rust). */
    @NonNull
    public static List<TimestampedVideo> loadFlatVideos(@NonNull Context context, @NonNull String key) {
        List<TimestampedVideo> out = new ArrayList<>();
        try {
            byte[] blob = readFileBytes(cacheFile(context.getApplicationContext(), key));
            if (blob == null || blob.length == 0) {
                return out;
            }
            long[] savedAt = new long[1];
            byte[] raw = TubeTubeRustBridge.unpackFeedBlob(blob, savedAt);
            if (raw != null && raw.length > 0) {
                decodeFlatVideosPayload(raw, out);
            }
        } catch (Exception e) {
            Log.w(TAG, "loadFlatVideos failed (" + key + "): " + e.getMessage());
        }
        return out;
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

    // ---- Compact zero-JSON wire encoding (unit tested) ----

    static byte[] encodeShelvesPayload(List<VideoGroup> groups) {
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
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    static List<VideoGroup> decodeShelvesPayload(byte[] raw) {
        String text = new String(raw, StandardCharsets.UTF_8);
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

    static byte[] encodeFlatVideosPayload(List<Video> videos, @Nullable long[] timestampsMs) {
        StringBuilder sb = new StringBuilder(4096);
        long now = System.currentTimeMillis();
        int count = Math.min(videos.size(), MAX_FLAT_VIDEOS);
        for (int i = 0; i < count; i++) {
            Video v = videos.get(i);
            if (v == null || v.videoId == null || v.videoId.isEmpty()) {
                continue;
            }
            long ts = (timestampsMs != null && i < timestampsMs.length) ? timestampsMs[i] : now;
            sb.append(ts).append('\t')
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
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    static void decodeFlatVideosPayload(byte[] raw, List<TimestampedVideo> out) {
        String text = new String(raw, StandardCharsets.UTF_8);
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

    private static File cacheFile(Context app, String key) {
        File dir = new File(app.getCacheDir(), DIR_NAME);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        String safeKey = key.replaceAll("[^a-zA-Z0-9_-]", "_");
        return new File(dir, safeKey + ".ttfc");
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
                    fos.flush();
                    try {
                        fos.getFD().sync();
                    } catch (Exception ignored) {
                    }
                }
                if (!tmp.renameTo(dest)) {
                    // Fallback direct overwrite if rename across FS fails
                    try (FileOutputStream fos = new FileOutputStream(dest)) {
                        fos.write(data);
                        fos.flush();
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
            try (FileInputStream fis = new FileInputStream(f)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
                byte[] chunk = new byte[8192];
                int total = 0;
                int r;
                while ((r = fis.read(chunk)) >= 0) {
                    if (r == 0) continue;
                    total += r;
                    if (total > MAX_CACHE_FILE_BYTES) {
                        return null;
                    }
                    bos.write(chunk, 0, r);
                }
                return total > 0 ? bos.toByteArray() : null;
            }
        }
    }
}
