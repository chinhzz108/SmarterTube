package com.liskovsoft.smartyoutubetv2.mobile.offline;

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

    /** True when {@code videoId} matches the safe folder-name pattern. */
    public static boolean isValidVideoId(String videoId) {
        return videoId != null && videoId.matches("[A-Za-z0-9_-]{1,40}");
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
            File meta = new File(dir, META);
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
}
