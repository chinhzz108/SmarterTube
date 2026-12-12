package com.liskovsoft.smartyoutubetv2.mobile.offline;

import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * File-backed library: {@code <root>/<videoId>/{meta.json, video.mp4, audio.m4a, thumb.jpg}} plus {@code .part} files.
 * A save is video+audio, audio only, or (360p fallback) one muxed video.
 * No database; listing is a scan of the folders. Plain java.io so it is unit tested on the JVM.
 */
public final class OfflineStore {
    static final String META = "meta.json";
    static final String VIDEO = "video.mp4";
    static final String PART = "video.mp4.part";
    static final String THUMB = "thumb.jpg";
    static final String AUDIO = "audio.m4a";
    static final String AUDIO_PART = "audio.m4a.part";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Object IO_LOCK = new Object();

    private final File mRoot;

    public OfflineStore(File root) {
        mRoot = root;
    }

    public File root() { return mRoot; }
    public File dir(String videoId) { return new File(mRoot, sanitize(videoId)); }
    public File videoFile(String videoId) { return new File(dir(videoId), VIDEO); }
    public File partFile(String videoId) { return new File(dir(videoId), PART); }
    public File audioFile(String videoId) { return new File(dir(videoId), AUDIO); }
    public File audioPartFile(String videoId) { return new File(dir(videoId), AUDIO_PART); }
    public File thumbFile(String videoId) { return new File(dir(videoId), THUMB); }

    /** Snapshot returned by a single native Rust filesystem pass over the offline root. */
    public static final class LibrarySnapshot {
        public final List<SavedVideo> items;
        public final long[] bytesOnDisk;
        public final boolean[] hasThumb;
        public final long totalUsedBytes;

        public LibrarySnapshot(List<SavedVideo> items, long[] bytesOnDisk, boolean[] hasThumb, long totalUsedBytes) {
            this.items = items;
            this.bytesOnDisk = bytesOnDisk;
            this.hasThumb = hasThumb;
            this.totalUsedBytes = totalUsedBytes;
        }
    }

    /** True when {@code videoId} matches the safe folder-name pattern (zero-regex ASCII loop). */
    public static boolean isValidVideoId(String videoId) {
        if (videoId == null) {
            return false;
        }
        int len = videoId.length();
        if (len == 0 || len > 40) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = videoId.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** Video ids are 11 chars of [A-Za-z0-9_-]; reject anything that could escape the folder. */
    static String sanitize(String videoId) {
        if (!isValidVideoId(videoId)) {
            throw new IllegalArgumentException("bad video id");
        }
        return videoId;
    }

    public SavedVideo get(String videoId) {
        synchronized (IO_LOCK) {
            File meta = new File(dir(videoId), META);
            if (TubeTubeRustBridge.isNativeLoaded()) {
                byte[] flat = TubeTubeRustBridge.readSavedVideoFile(meta.getAbsolutePath());
                if (flat != null) {
                    SavedVideo decoded = decodeSingleRecord(flat);
                    if (decoded != null) {
                        return decoded;
                    }
                }
                return null;
            }
            if (!meta.exists()) return null;
            try {
                return SavedVideo.fromJson(new String(readAll(meta), UTF8));
            } catch (Exception e) {
                return null;
            }
        }
    }

    /** Atomic: write a unique temp file then rename, synchronized across all store instances. */
    public void put(SavedVideo v) throws IOException {
        synchronized (IO_LOCK) {
            writeMetaLocked(v);
        }
    }

    /**
     * Atomically updates {@code meta.json} ONLY if the entry still exists on disk and has not been
     * paused by the user. Prevents background download workers from resurrecting deleted downloads
     * or clobbering a concurrent pause.
     */
    public boolean putIfExistsAndNotPaused(SavedVideo v) throws IOException {
        synchronized (IO_LOCK) {
            SavedVideo current = get(v.videoId);
            if (current == null || SavedVideo.PAUSED.equals(current.state)) {
                return false;
            }
            writeMetaLocked(v);
            return true;
        }
    }

    /**
     * Atomically updates {@code meta.json} ONLY if the entry still exists, is not paused, and
     * still belongs to the same download generation ({@code expectedCreatedAt} & {@code expectedMaxHeight}).
     * Prevents a cancelled older worker returning late from network I/O from clobbering a
     * replacement worker started for a different quality or fresh retry.
     */
    public boolean putIfExistsAndMatches(SavedVideo v, long expectedCreatedAt, int expectedMaxHeight) throws IOException {
        synchronized (IO_LOCK) {
            SavedVideo current = get(v.videoId);
            if (current == null
                    || SavedVideo.PAUSED.equals(current.state)
                    || current.createdAt != expectedCreatedAt
                    || current.maxHeight != expectedMaxHeight) {
                return false;
            }
            writeMetaLocked(v);
            return true;
        }
    }

    /**
     * Atomically updates only state & reason while preserving any resolved stream metadata
     * written concurrently by {@link OfflineDownloadWorker}, and never overwriting {@code DONE}.
     */
    public boolean updateStateIfNotDone(String videoId, String newState, String reason) throws IOException {
        synchronized (IO_LOCK) {
            SavedVideo current = get(videoId);
            if (current == null || current.isDone()) {
                return false;
            }
            current.state = newState;
            current.reason = reason;
            writeMetaLocked(current);
            return true;
        }
    }

    private void writeMetaLocked(SavedVideo v) throws IOException {
        File dir = dir(v.videoId);
        File meta = new File(dir, META);
        if (TubeTubeRustBridge.isNativeLoaded()) {
            byte[] flat = encodeSingleRecord(v);
            if (TubeTubeRustBridge.writeSavedVideoAtomic(meta.getAbsolutePath(), flat)) {
                return;
            }
        }
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("mkdirs " + dir);
        File tmp = File.createTempFile("meta.", ".tmp", dir);
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(v.toJson().getBytes(UTF8));
                out.flush();
                try {
                    out.getFD().sync();
                } catch (Exception ignored) {
                }
            } finally {
                out.close();
            }
            if (!tmp.renameTo(meta)) {
                //noinspection ResultOfMethodCallIgnored
                meta.delete();
                if (!tmp.renameTo(meta)) throw new IOException("rename meta");
            }
        } finally {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    /**
     * Single-pass native Rust scan of the offline library: reads & zero-DOM parses every
     * {@code meta.json}, stats all media/thumb files, sums total disk usage, and sorts newest first
     * in ONE JNI call (eliminating per-second polling GC & double directory walks).
     */
    public LibrarySnapshot scanLibrary() {
        synchronized (IO_LOCK) {
            if (TubeTubeRustBridge.isNativeLoaded()) {
                byte[] flat = TubeTubeRustBridge.scanOfflineLibrary(mRoot.getAbsolutePath());
                LibrarySnapshot decoded = decodeLibrarySnapshot(flat);
                if (decoded != null) {
                    return decoded;
                }
            }
            List<SavedVideo> list = list();
            long[] onDisk = new long[list.size()];
            boolean[] thumbs = new boolean[list.size()];
            for (int i = 0; i < list.size(); i++) {
                String id = list.get(i).videoId;
                onDisk[i] = bytesOnDisk(id);
                File tf = thumbFile(id);
                thumbs[i] = tf.exists() && tf.length() > 0;
            }
            return new LibrarySnapshot(list, onDisk, thumbs, totalUsedBytes());
        }
    }

    /** Newest first. */
    public List<SavedVideo> list() {
        List<SavedVideo> result = new ArrayList<>();
        synchronized (IO_LOCK) {
            File[] dirs = mRoot.listFiles();
            if (dirs != null) {
                for (File d : dirs) {
                    if (!d.isDirectory()) continue;
                    File meta = new File(d, META);
                    if (!meta.exists()) continue;
                    try {
                        SavedVideo v = SavedVideo.fromJson(new String(readAll(meta), UTF8));
                        if (v != null && isValidVideoId(v.videoId) && d.getName().equals(v.videoId)) {
                            result.add(v);
                        }
                    } catch (Exception ignored) {
                        // damaged or mismatched entry: skipped; "Delete all" still removes its folder
                    }
                }
            }
        }
        Collections.sort(result, new Comparator<SavedVideo>() {
            @Override
            public int compare(SavedVideo a, SavedVideo b) {
                return a.createdAt == b.createdAt ? 0 : (a.createdAt < b.createdAt ? 1 : -1);
            }
        });
        return result;
    }

    /** Bytes written so far (finished file, or the in-flight part). */
    public long bytesOnDisk(String videoId) {
        // length() is 0 for a missing file
        return videoFile(videoId).length() + partFile(videoId).length()
                + audioFile(videoId).length() + audioPartFile(videoId).length();
    }

    public long totalUsedBytes() {
        long sum = 0;
        File[] dirs = mRoot.listFiles();
        if (dirs == null) return 0;
        for (File d : dirs) sum += size(d);
        return sum;
    }

    public void delete(String videoId) {
        synchronized (IO_LOCK) {
            deleteRecursive(dir(videoId));
        }
    }

    public void deleteAll() {
        synchronized (IO_LOCK) {
            File[] dirs = mRoot.listFiles();
            if (dirs == null) return;
            for (File d : dirs) deleteRecursive(d);
        }
    }

    private static long size(File f) {
        if (f.isFile()) return f.length();
        long sum = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) sum += size(k);
        return sum;
    }

    private static void deleteRecursive(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        f.delete();
    }

    private static byte[] readAll(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    // ---- Compact TTSV / TTOL binary codecs shared with rust/tubetube_core/src/offline_store.rs ----

    private static byte[] encodeSingleRecord(SavedVideo v) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(192);
        bos.write('T'); bos.write('T'); bos.write('S'); bos.write('V');
        bos.write(1);
        writeOptStr16(bos, v.videoId);
        writeOptStr16(bos, v.title);
        writeOptStr16(bos, v.author);
        writeLongLE(bos, v.durationSec);
        writeOptStr16(bos, v.state != null ? v.state : SavedVideo.QUEUED);
        writeOptStr16(bos, v.reason);
        writeLongLE(bos, v.totalBytes);
        writeIntLE(bos, v.itag);
        writeIntLE(bos, v.maxHeight);
        writeLongLE(bos, v.videoBytes);
        writeIntLE(bos, v.audioItag);
        writeLongLE(bos, v.audioBytes);
        writeOptStr16(bos, v.qualityLabel);
        writeLongLE(bos, v.createdAt);
        writeLongLE(bos, v.positionMs);
        return bos.toByteArray();
    }

    private static SavedVideo decodeSingleRecord(byte[] b) {
        if (b == null || b.length < 5
                || b[0] != 'T' || b[1] != 'T' || b[2] != 'S' || b[3] != 'V' || b[4] != 1) {
            return null;
        }
        int[] pos = new int[]{5};
        return readRecFlat(b, pos);
    }

    private static LibrarySnapshot decodeLibrarySnapshot(byte[] b) {
        if (b == null || b.length < 17
                || b[0] != 'T' || b[1] != 'T' || b[2] != 'O' || b[3] != 'L' || b[4] != 1) {
            return null;
        }
        int[] pos = new int[]{5};
        long totalUsed = readLongLE(b, pos);
        int count = readIntLE(b, pos);
        if (count < 0 || count > 10_000) {
            return null;
        }
        List<SavedVideo> items = new ArrayList<>(count);
        long[] bytesOnDisk = new long[count];
        boolean[] hasThumb = new boolean[count];
        for (int i = 0; i < count; i++) {
            SavedVideo rec = readRecFlat(b, pos);
            if (rec == null || pos[0] + 9 > b.length) {
                return null;
            }
            bytesOnDisk[i] = readLongLE(b, pos);
            hasThumb[i] = b[pos[0]++] != 0;
            items.add(rec);
        }
        return new LibrarySnapshot(items, bytesOnDisk, hasThumb, totalUsed);
    }

    private static SavedVideo readRecFlat(byte[] b, int[] pos) {
        String videoId = readOptStr16(b, pos);
        if (pos[0] < 0 || videoId == null || videoId.isEmpty()) return null;
        SavedVideo v = new SavedVideo();
        v.videoId = videoId;
        v.title = readOptStr16(b, pos);
        if (pos[0] < 0) return null;
        v.author = readOptStr16(b, pos);
        if (pos[0] < 0 || 8 > b.length - pos[0]) return null;
        v.durationSec = readLongLE(b, pos);
        String st = readOptStr16(b, pos);
        if (pos[0] < 0) return null;
        v.state = st != null ? st : SavedVideo.QUEUED;
        v.reason = readOptStr16(b, pos);
        // Reads 3 longs (24 bytes) + 3 ints (12 bytes) = 36 bytes total.
        if (pos[0] < 0 || 36 > b.length - pos[0]) return null;
        v.totalBytes = readLongLE(b, pos);
        v.itag = readIntLE(b, pos);
        v.maxHeight = readIntLE(b, pos);
        v.videoBytes = readLongLE(b, pos);
        v.audioItag = readIntLE(b, pos);
        v.audioBytes = readLongLE(b, pos);
        v.qualityLabel = readOptStr16(b, pos);
        if (pos[0] < 0 || 16 > b.length - pos[0]) return null;
        v.createdAt = readLongLE(b, pos);
        v.positionMs = readLongLE(b, pos);
        return v;
    }

    private static void writeOptStr16(ByteArrayOutputStream out, String s) {
        if (s == null) {
            out.write(0);
            return;
        }
        out.write(1);
        byte[] bytes = s.getBytes(UTF8);
        int len = Math.min(bytes.length, 0xFFFF);
        out.write(len & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(bytes, 0, len);
    }

    private static String readOptStr16(byte[] b, int[] pos) {
        if (pos[0] < 0 || pos[0] >= b.length) {
            pos[0] = -1;
            return null;
        }
        if (b[pos[0]++] == 0) return null;
        if (2 > b.length - pos[0]) {
            pos[0] = -1;
            return null;
        }
        int len = (b[pos[0]] & 0xFF) | ((b[pos[0] + 1] & 0xFF) << 8);
        pos[0] += 2;
        if (len > b.length - pos[0]) {
            pos[0] = -1;
            return null;
        }
        String s = new String(b, pos[0], len, UTF8);
        pos[0] += len;
        return s;
    }

    private static void writeIntLE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeLongLE(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) {
            out.write((int) ((v >>> (i * 8)) & 0xFF));
        }
    }

    private static int readIntLE(byte[] b, int[] pos) {
        int p = pos[0];
        pos[0] = p + 4;
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8)
                | ((b[p + 2] & 0xFF) << 16) | ((b[p + 3] & 0xFF) << 24);
    }

    private static long readLongLE(byte[] b, int[] pos) {
        int p = pos[0];
        pos[0] = p + 8;
        long v = 0L;
        for (int i = 0; i < 8; i++) {
            v |= ((long) (b[p + i] & 0xFF)) << (i * 8);
        }
        return v;
    }
}
