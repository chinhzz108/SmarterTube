package com.liskovsoft.smartyoutubetv2.mobile.ui.prefs;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * stmobile-only prefs for channel avatars on feed cards:
 * - On/off toggle stays in lightweight {@link SharedPreferences}.
 * - On Android with {@code libtubetube_rust.so} v0.5.0, the 600-entry channel-id -> avatar-url
 *   cache lives completely OFF the Java ART Heap inside Rust's 64-bit FNV-1a hashed
 *   {@code AvatarStore}, persisted via debounced atomic binary {@code TTAV} (LZ + CRC32) writes
 *   instead of rewriting a 60 KB XML SharedPreferences file on every new channel.
 */
public final class MobileCardAvatarPrefs {
    private static final String PREFS_NAME = "mobile_card_avatar_prefs";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_MIGRATED_TTAV = "migrated_to_ttav_v1";
    private static final String URL_PREFIX = "u_";
    private static final String VAULT_FILE = "ttav_avatars.ttav";
    private static final int MAX_CACHED_ENTRIES = 600;
    private static final int PRUNE_TARGET_REMOVALS = 150;
    private static final long FLUSH_DEBOUNCE_MS = 2_500L;

    private static volatile Boolean sEnabled;
    private static int sApproximateCount = -1;
    private static final AtomicBoolean sVaultInitialized = new AtomicBoolean(false);
    private static final ExecutorService sIo = Executors.newSingleThreadExecutor();
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static volatile String sVaultPath;
    private static final Runnable sFlushRunnable = () -> {
        final String path = sVaultPath;
        if (path != null && TubeTubeRustBridge.isNativeLoaded()) {
            sIo.execute(() -> TubeTubeRustBridge.avatarFlushFile(path));
        }
    };

    private MobileCardAvatarPrefs() {}

    public static boolean isEnabled(Context context) {
        Boolean cached = sEnabled;
        if (cached != null) {
            return cached;
        }
        boolean val = prefs(context).getBoolean(KEY_ENABLED, true);
        sEnabled = val;
        return val;
    }

    public static void setEnabled(Context context, boolean enabled) {
        sEnabled = enabled;
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static String getUrl(Context context, String channelId) {
        if (context == null || channelId == null || channelId.isEmpty()) {
            return null;
        }
        if (TubeTubeRustBridge.isNativeLoaded()) {
            ensureVaultLoaded(context);
            return TubeTubeRustBridge.avatarGet(channelId);
        }
        return prefs(context).getString(URL_PREFIX + channelId, null);
    }

    /**
     * Single-JNI lookup against Rust off-heap AvatarStore + negative-cache ring:
     * returns URL on hit, {@code ""} if previously failed, or {@code null} on miss.
     */
    public static String lookupUrl(Context context, String channelId) {
        if (context == null || channelId == null || channelId.isEmpty()) {
            return null;
        }
        if (TubeTubeRustBridge.isNativeLoaded()) {
            ensureVaultLoaded(context);
            return TubeTubeRustBridge.avatarLookup(channelId);
        }
        return prefs(context).getString(URL_PREFIX + channelId, null);
    }

    /** Marks a channel key as failed in Rust's bounded 512-entry native FNV-1a negative cache. */
    public static void markFailed(Context context, String channelId) {
        if (context == null || channelId == null || channelId.isEmpty()) {
            return;
        }
        if (TubeTubeRustBridge.isNativeLoaded()) {
            ensureVaultLoaded(context);
            TubeTubeRustBridge.avatarMarkFailed(channelId);
        }
    }

    public static void putUrl(Context context, String channelId, String url) {
        if (context == null || channelId == null || channelId.isEmpty() || url == null || url.isEmpty()) {
            return;
        }
        if (TubeTubeRustBridge.isNativeLoaded()) {
            ensureVaultLoaded(context);
            if (TubeTubeRustBridge.avatarPut(channelId, url)) {
                scheduleVaultFlush();
            }
            return;
        }
        // Pure-Java fallback (host JVM unit tests)
        SharedPreferences p = prefs(context);
        SharedPreferences.Editor editor = p.edit();
        if (sApproximateCount < 0 || sApproximateCount >= MAX_CACHED_ENTRIES) {
            Map<String, ?> all = p.getAll();
            int size = all != null ? all.size() : 0;
            if (size >= MAX_CACHED_ENTRIES) {
                int removed = 0;
                for (String key : all.keySet()) {
                    if (key != null && key.startsWith(URL_PREFIX)) {
                        editor.remove(key);
                        if (++removed >= PRUNE_TARGET_REMOVALS) {
                            break;
                        }
                    }
                }
                size = Math.max(0, size - removed);
            }
            sApproximateCount = size;
        }
        sApproximateCount++;
        editor.putString(URL_PREFIX + channelId, url).apply();
    }

    /** Flushes any pending avatar updates and trims Rust off-heap vault under memory pressure. */
    public static void trimMemory(Context context, int maxEntries) {
        if (!TubeTubeRustBridge.isNativeLoaded()) {
            return;
        }
        final String path = sVaultPath != null ? sVaultPath
                : (context != null ? vaultFile(context).getAbsolutePath() : null);
        sMain.removeCallbacks(sFlushRunnable);
        sIo.execute(() -> {
            if (path != null) {
                TubeTubeRustBridge.avatarFlushFile(path);
            }
            TubeTubeRustBridge.avatarTrim(maxEntries);
        });
    }

    private static void ensureVaultLoaded(Context context) {
        if (sVaultInitialized.compareAndSet(false, true)) {
            final Context app = context.getApplicationContext();
            final String path = vaultFile(app).getAbsolutePath();
            sVaultPath = path;
            // Fast binary load (~0.1ms) directly into Rust off-heap memory
            TubeTubeRustBridge.avatarLoadFile(path);
            // One-time migration off legacy XML SharedPreferences so Android frees the 600-entry XML map
            sIo.execute(() -> migrateLegacyXmlOnce(app, path));
        }
    }

    private static void migrateLegacyXmlOnce(Context app, String path) {
        try {
            SharedPreferences p = prefs(app);
            if (p.getBoolean(KEY_MIGRATED_TTAV, false)) {
                return;
            }
            Map<String, ?> all = p.getAll();
            SharedPreferences.Editor editor = p.edit().putBoolean(KEY_MIGRATED_TTAV, true);
            boolean any = false;
            if (all != null) {
                for (Map.Entry<String, ?> entry : all.entrySet()) {
                    String k = entry.getKey();
                    Object v = entry.getValue();
                    if (k != null && k.startsWith(URL_PREFIX) && v instanceof String) {
                        String rawKey = k.substring(URL_PREFIX.length());
                        TubeTubeRustBridge.avatarPut(rawKey, (String) v);
                        editor.remove(k);
                        any = true;
                    }
                }
            }
            editor.apply();
            if (any) {
                TubeTubeRustBridge.avatarFlushFile(path);
            }
        } catch (Throwable ignored) {
            // Best-effort migration.
        }
    }

    private static void scheduleVaultFlush() {
        sMain.removeCallbacks(sFlushRunnable);
        sMain.postDelayed(sFlushRunnable, FLUSH_DEBOUNCE_MS);
    }

    private static File vaultFile(Context context) {
        return new File(context.getApplicationContext().getCacheDir(), VAULT_FILE);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
