package com.liskovsoft.smartyoutubetv2.mobile.ui.prefs;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.text.format.DateUtils;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.RustFeedCache;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Flavor-local persistence for the phone "Upload notifications" feature (Part 2 — push).
 *
 * Upload history is stored in TubeTube's native Rust `TTFC` LZ-compressed + CRC32 binary cache
 * (`notifications_history.ttfc`) and seen video IDs are stored in Rust's compact `TTNS` binary
 * vault (`notifications_seen.ttns`), eliminating XML SharedPreferences memory pinning and regex
 * split churn while automatically migrating legacy SharedPreferences data on first read.
 */
public final class MobileNotificationPrefs {
    private static final String PREFS_NAME = "mobile_notification_prefs";
    private static final String CACHE_KEY_HISTORY = "notifications_history";
    private static final String SEEN_VAULT_FILE = "notifications_seen.ttns";
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_BELL_ONLY = "bell_only";
    private static final String KEY_PROMPTED = "prompted";
    private static final String KEY_SEEN = "seen_ids";
    private static final String KEY_HISTORY = "history";
    private static final String KEY_UNREAD = "has_unread";
    private static final String HISTORY_TIME = "t";
    private static final String HISTORY_VIDEO = "v";
    private static final String DELIM = "\n";
    private static final int MAX_SEEN = 300;
    private static final int MAX_HISTORY = 100;
    private static final Object HISTORY_LOCK = new Object();
    private static final AtomicLong sAccountEpoch = new AtomicLong(1L);

    private MobileNotificationPrefs() {}

    /** Monotonic epoch incremented on every account switch / clear to discard stale in-flight polls. */
    public static long currentAccountEpoch() {
        return sAccountEpoch.get();
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static boolean isBellOnly(Context context) {
        return prefs(context).getBoolean(KEY_BELL_ONLY, false);
    }

    public static void setBellOnly(Context context, boolean bellOnly) {
        prefs(context).edit().putBoolean(KEY_BELL_ONLY, bellOnly).apply();
    }

    public static boolean wasPrompted(Context context) {
        return prefs(context).getBoolean(KEY_PROMPTED, false);
    }

    public static void setPrompted(Context context) {
        prefs(context).edit().putBoolean(KEY_PROMPTED, true).apply();
    }

    public static boolean hasUnread(Context context) {
        return prefs(context).getBoolean(KEY_UNREAD, false);
    }

    public static void markAllRead(Context context) {
        if (hasUnread(context)) {
            prefs(context).edit().putBoolean(KEY_UNREAD, false).apply();
        }
    }

    public static LinkedHashSet<String> getSeenIds(Context context) {
        synchronized (HISTORY_LOCK) {
            LinkedHashSet<String> result = new LinkedHashSet<>();
            if (TubeTubeRustBridge.isNativeLoaded()) {
                String path = seenVaultPath(context);
                byte[] raw = TubeTubeRustBridge.notifSeenLoad(path);
                if (raw != null && raw.length > 0) {
                    parseNewlineIdsInto(new String(raw, UTF_8), result);
                    return result;
                }
                // One-time migration off legacy XML SharedPreferences -> compact Rust TTNS vault
                String legacy = prefs(context).getString(KEY_SEEN, null);
                if (!TextUtils.isEmpty(legacy)) {
                    parseNewlineIdsInto(legacy, result);
                    byte[] legacyBytes = legacy.getBytes(UTF_8);
                    if (TubeTubeRustBridge.notifSeenSave(path, legacyBytes, null, MAX_SEEN)) {
                        prefs(context).edit().remove(KEY_SEEN).apply();
                    }
                }
                return result;
            }
            String raw = prefs(context).getString(KEY_SEEN, null);
            if (!TextUtils.isEmpty(raw)) {
                parseNewlineIdsInto(raw, result);
            }
            return result;
        }
    }

    public static void saveSeenIds(Context context, Collection<String> freshest, Collection<String> older) {
        synchronized (HISTORY_LOCK) {
            if (TubeTubeRustBridge.isNativeLoaded()) {
                byte[] fBytes = joinIdsUtf8(freshest);
                byte[] oBytes = joinIdsUtf8(older);
                if (TubeTubeRustBridge.notifSeenSave(seenVaultPath(context), fBytes, oBytes, MAX_SEEN)) {
                    if (prefs(context).contains(KEY_SEEN)) {
                        prefs(context).edit().remove(KEY_SEEN).apply();
                    }
                    return;
                }
            }
            LinkedHashSet<String> merged = new LinkedHashSet<>();
            if (freshest != null) {
                merged.addAll(freshest);
            }
            if (older != null) {
                merged.addAll(older);
            }

            List<String> capped = new ArrayList<>(merged);
            if (capped.size() > MAX_SEEN) {
                capped = capped.subList(0, MAX_SEEN);
            }

            prefs(context).edit().putString(KEY_SEEN, TextUtils.join(DELIM, capped)).apply();
        }
    }

    public static void clearSeenIds(Context context) {
        synchronized (HISTORY_LOCK) {
            sAccountEpoch.incrementAndGet();
            prefs(context).edit().remove(KEY_SEEN).remove(KEY_HISTORY).putBoolean(KEY_UNREAD, false).apply();
            TubeTubeRustBridge.notifSeenClear(seenVaultPath(context));
            RustFeedCache.clear(context, CACHE_KEY_HISTORY);
        }
    }

    /**
     * Prepend newly picked-up uploads (newest first) into the Rust binary cache, de-duplicating
     * by videoId and capping at {@link #MAX_HISTORY}. Preserves original pickup timestamps for
     * already-recorded videos so refreshing never resets old notifications to "0 minutes ago".
     */
    public static boolean addToHistory(Context context, List<Video> videos) {
        return addToHistory(context, videos, true);
    }

    public static boolean addToHistory(Context context, List<Video> videos, boolean markUnread) {
        if (videos == null || videos.isEmpty()) {
            return false;
        }
        synchronized (HISTORY_LOCK) {
            long now = System.currentTimeMillis();
            List<RustFeedCache.TimestampedVideo> existing = loadRawHistoryWithMigration(context);
            java.util.HashMap<String, Long> existingTimestamps = new java.util.HashMap<>(existing.size() * 2 + 1);
            for (RustFeedCache.TimestampedVideo tv : existing) {
                if (tv.video != null && tv.video.videoId != null) {
                    existingTimestamps.put(tv.video.videoId, tv.pickedUpAtMs);
                }
            }

            List<Video> mergedVideos = new ArrayList<>();
            List<Long> mergedTimes = new ArrayList<>();
            LinkedHashSet<String> ids = new LinkedHashSet<>();
            boolean addedBrandNew = false;

            for (Video video : videos) {
                if (video != null && video.videoId != null && ids.add(video.videoId)) {
                    Long prevTs = existingTimestamps.get(video.videoId);
                    if (prevTs == null) {
                        addedBrandNew = true;
                        mergedTimes.add(now);
                    } else {
                        mergedTimes.add(prevTs > 0 ? prevTs : now);
                    }
                    mergedVideos.add(video);
                    if (mergedVideos.size() >= MAX_HISTORY) {
                        break;
                    }
                }
            }

            for (RustFeedCache.TimestampedVideo tv : existing) {
                if (mergedVideos.size() >= MAX_HISTORY) {
                    break;
                }
                if (tv.video != null && tv.video.videoId != null && ids.add(tv.video.videoId)) {
                    mergedVideos.add(tv.video);
                    mergedTimes.add(tv.pickedUpAtMs);
                }
            }

            if (!addedBrandNew && !existing.isEmpty()) {
                return false;
            }

            long[] tsArr = new long[mergedTimes.size()];
            for (int i = 0; i < mergedTimes.size(); i++) {
                tsArr[i] = mergedTimes.get(i);
            }
            RustFeedCache.saveFlatVideos(context, CACHE_KEY_HISTORY, mergedVideos, tsArr);
            if (markUnread && addedBrandNew && !existing.isEmpty()) {
                prefs(context).edit().putBoolean(KEY_UNREAD, true).apply();
            }
            return addedBrandNew || existing.isEmpty();
        }
    }

    public static boolean hasHistory(Context context) {
        synchronized (HISTORY_LOCK) {
            // O(1) Rust 22-byte header probe (0 Video object allocations / 0 decompression).
            if (RustFeedCache.hasFlatVideosFast(context, CACHE_KEY_HISTORY)) {
                return true;
            }
            return !TextUtils.isEmpty(prefs(context).getString(KEY_HISTORY, null));
        }
    }

    /**
     * Upload history, newest first. Decodes from Rust TTFC binary cache in < 0.5ms.
     */
    public static List<Video> getHistory(Context context) {
        List<RustFeedCache.TimestampedVideo> entries;
        synchronized (HISTORY_LOCK) {
            entries = loadRawHistoryWithMigration(context);
        }
        List<Video> result = new ArrayList<>(entries.size());
        long now = System.currentTimeMillis();

        for (RustFeedCache.TimestampedVideo entry : entries) {
            Video video = entry.video;
            if (video == null || video.videoId == null) {
                continue;
            }
            CharSequence time = DateUtils.getRelativeTimeSpanString(
                    entry.pickedUpAtMs > 0 ? entry.pickedUpAtMs : now, now, DateUtils.MINUTE_IN_MILLIS);
            String author = video.getAuthor();
            video.secondTitle = TextUtils.isEmpty(author) ? time : author + " • " + time;
            result.add(video);
        }

        return result;
    }

    private static List<RustFeedCache.TimestampedVideo> loadRawHistoryWithMigration(Context context) {
        List<RustFeedCache.TimestampedVideo> cached = RustFeedCache.loadFlatVideos(context, CACHE_KEY_HISTORY);
        if (!cached.isEmpty()) {
            return cached;
        }
        // One-time migration from legacy SharedPreferences JSONArray -> Rust TTFC binary cache.
        String legacyRaw = prefs(context).getString(KEY_HISTORY, null);
        if (TextUtils.isEmpty(legacyRaw)) {
            return cached;
        }
        List<Video> migratedVideos = new ArrayList<>();
        List<Long> migratedTimes = new ArrayList<>();
        long now = System.currentTimeMillis();
        try {
            JSONArray arr = new JSONArray(legacyRaw);
            for (int i = 0; i < arr.length() && migratedVideos.size() < MAX_HISTORY; i++) {
                JSONObject obj = arr.optJSONObject(i);
                Video v = obj != null ? Video.fromString(obj.optString(HISTORY_VIDEO, null)) : null;
                if (v != null && v.videoId != null) {
                    migratedVideos.add(v);
                    migratedTimes.add(obj.optLong(HISTORY_TIME, now));
                }
            }
        } catch (JSONException ignored) {
        }
        if (!migratedVideos.isEmpty()) {
            long[] ts = new long[migratedTimes.size()];
            List<RustFeedCache.TimestampedVideo> out = new ArrayList<>(migratedVideos.size());
            for (int i = 0; i < migratedVideos.size(); i++) {
                ts[i] = migratedTimes.get(i);
                out.add(new RustFeedCache.TimestampedVideo(migratedVideos.get(i), ts[i]));
            }
            RustFeedCache.saveFlatVideos(context, CACHE_KEY_HISTORY, migratedVideos, ts);
            prefs(context).edit().remove(KEY_HISTORY).apply();
            return out;
        }
        return cached;
    }

    private static String seenVaultPath(Context context) {
        return new File(context.getApplicationContext().getCacheDir(), SEEN_VAULT_FILE).getAbsolutePath();
    }

    private static void parseNewlineIdsInto(String raw, LinkedHashSet<String> out) {
        int len = raw.length();
        int start = 0;
        while (start < len) {
            int nl = raw.indexOf('\n', start);
            int end = nl >= 0 ? nl : len;
            if (end > start) {
                out.add(raw.substring(start, end));
            }
            start = end + 1;
        }
    }

    private static byte[] joinIdsUtf8(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return new byte[0];
        }
        StringBuilder sb = new StringBuilder(ids.size() * 12);
        for (String id : ids) {
            if (id != null && !id.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(id);
            }
        }
        return sb.toString().getBytes(UTF_8);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
