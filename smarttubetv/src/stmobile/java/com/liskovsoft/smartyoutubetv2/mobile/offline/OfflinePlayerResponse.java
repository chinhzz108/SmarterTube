package com.liskovsoft.smartyoutubetv2.mobile.offline;

import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.Charset;

/**
 * Pure parser for the innertube /player JSON used to decide whether a video can be saved as a plain
 * file, and which stream to save. Only a muxed progressive MP4 (video + audio, direct URL) is
 * accepted; SABR-only, live, unplayable and cipher-protected results are reported as not saveable.
 *
 * Uses TubeTube's Rust v0.5.0 zero-DOM streaming JSON extractor on Android (zero org.json HashMap
 * tree allocations on 150-400 KB /player payloads), falling back seamlessly to org.json on JVM tests.
 */
public final class OfflinePlayerResponse {
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final byte FLAT_MAGIC = (byte) 'P';
    private static final int FLAG_LIVE = 1;

    public enum Saveability {
        SAVEABLE, LIVE, UNPLAYABLE, NO_DIRECT_STREAM
    }

    public String status;
    public String reason;
    public String videoId;
    public String title;
    public String author;
    public long durationSec;
    public boolean live;
    public String thumbnailUrl;

    // Chosen progressive stream (null when none)
    public String url;
    public int itag;
    public String mimeType;
    public String qualityLabel;
    public int height;
    /** Content length in bytes, or -1 when the response did not include it. */
    public long contentLength = -1;

    /** Zero-copy UTF-8 bytes entry point: avoids 400-800 KB UTF-16 String decoding before Rust. */
    public static OfflinePlayerResponse parseBytes(byte[] utf8Json) throws JSONException {
        if (utf8Json != null && utf8Json.length > 0 && TubeTubeRustBridge.isNativeLoaded()) {
            byte[] flat = TubeTubeRustBridge.parseOfflinePlayerJson(utf8Json);
            if (flat != null) {
                OfflinePlayerResponse decoded = decodeFlat(flat);
                if (decoded != null) {
                    return decoded;
                }
            }
        }
        return parseJava(utf8Json != null ? new String(utf8Json, UTF_8) : "");
    }

    public static OfflinePlayerResponse parse(String json) throws JSONException {
        if (json != null && !json.isEmpty() && TubeTubeRustBridge.isNativeLoaded()) {
            byte[] flat = TubeTubeRustBridge.parseOfflinePlayerJson(json.getBytes(UTF_8));
            if (flat != null) {
                OfflinePlayerResponse decoded = decodeFlat(flat);
                if (decoded != null) {
                    return decoded;
                }
            }
        }
        return parseJava(json);
    }

    /** Pure-Java org.json baseline (host JVM fallback + benchmark reference). */
    public static OfflinePlayerResponse parseJava(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        OfflinePlayerResponse r = new OfflinePlayerResponse();

        JSONObject ps = root.optJSONObject("playabilityStatus");
        r.status = ps != null ? ps.optString("status", "") : "";
        r.reason = ps != null ? ps.optString("reason", "") : "";

        JSONObject vd = root.optJSONObject("videoDetails");
        if (vd != null) {
            r.videoId = vd.optString("videoId", null);
            r.title = vd.optString("title", null);
            r.author = vd.optString("author", null);
            r.durationSec = parseLong(vd.optString("lengthSeconds", "0"), 0);
            r.live = vd.optBoolean("isLive", false) || vd.optBoolean("isUpcoming", false)
                    || (vd.optBoolean("isLiveContent", false) && r.durationSec == 0);
            JSONObject thumb = vd.optJSONObject("thumbnail");
            JSONArray thumbs = thumb != null ? thumb.optJSONArray("thumbnails") : null;
            if (thumbs != null && thumbs.length() > 0) {
                JSONObject lastThumb = thumbs.optJSONObject(thumbs.length() - 1);
                if (lastThumb != null) {
                    r.thumbnailUrl = lastThumb.optString("url", null);
                }
            }
        }

        JSONObject sd = root.optJSONObject("streamingData");
        JSONArray formats = sd != null ? sd.optJSONArray("formats") : null;
        if (formats != null) {
            for (int i = 0; i < formats.length(); i++) {
                JSONObject f = formats.optJSONObject(i);
                if (f == null) continue;
                String url = f.optString("url", "");
                String mime = f.optString("mimeType", "");
                // Direct URL only (no signatureCipher), video container with an audio codec.
                if (url.isEmpty() || !mime.startsWith("video/mp4") || !mime.contains("mp4a")) continue;
                int height = f.optInt("height", 0);
                if (r.url == null || height > r.height) {
                    r.url = url;
                    r.itag = f.optInt("itag", 0);
                    r.mimeType = mime;
                    r.height = height;
                    r.qualityLabel = f.optString("qualityLabel", height > 0 ? height + "p" : "");
                    r.contentLength = parseLong(f.optString("contentLength", ""), -1);
                }
            }
        }
        return r;
    }

    /** Decodes the compact ~250-byte flat binary record emitted by Rust `parse_offline_player_json`. */
    public static OfflinePlayerResponse decodeFlat(byte[] buf) {
        if (buf == null || buf.length < 26 || buf[0] != FLAT_MAGIC) {
            return null;
        }
        int[] pos = {1};
        int flags = buf[pos[0]++] & 0xFF;
        OfflinePlayerResponse r = new OfflinePlayerResponse();
        r.live = (flags & FLAG_LIVE) != 0;
        r.durationSec = readI64(buf, pos);
        r.itag = readI32(buf, pos);
        r.height = readI32(buf, pos);
        r.contentLength = readI64(buf, pos);

        r.status = readStr(buf, pos, false);
        r.reason = readStr(buf, pos, false);
        r.videoId = readStr(buf, pos, true);
        r.title = readStr(buf, pos, true);
        r.author = readStr(buf, pos, true);
        r.thumbnailUrl = readStr(buf, pos, true);
        r.url = readStr(buf, pos, true);
        r.mimeType = readStr(buf, pos, true);
        r.qualityLabel = readStr(buf, pos, true);
        if (pos[0] < 0) {
            return null;
        }
        return r;
    }

    private static int readI32(byte[] b, int[] pos) {
        int p = pos[0];
        if (p < 0 || p > b.length - 4) {
            pos[0] = -1;
            return 0;
        }
        int v = (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8)
                | ((b[p + 2] & 0xFF) << 16) | ((b[p + 3] & 0xFF) << 24);
        pos[0] = p + 4;
        return v;
    }

    private static long readI64(byte[] b, int[] pos) {
        int p = pos[0];
        if (p < 0 || p > b.length - 8) {
            pos[0] = -1;
            return 0L;
        }
        long v = 0L;
        for (int i = 0; i < 8; i++) {
            v |= ((long) (b[p + i] & 0xFF)) << (i * 8);
        }
        pos[0] = p + 8;
        return v;
    }

    private static String readStr(byte[] b, int[] pos, boolean emptyAsNull) {
        int p = pos[0];
        if (p < 0 || p > b.length - 2) {
            pos[0] = -1;
            return emptyAsNull ? null : "";
        }
        int len = (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8);
        p += 2;
        if (len < 0 || len > b.length - p) {
            pos[0] = -1;
            return emptyAsNull ? null : "";
        }
        pos[0] = p + len;
        if (len == 0) {
            return emptyAsNull ? null : "";
        }
        return new String(b, p, len, UTF_8);
    }

    public Saveability saveability() {
        if (live) return Saveability.LIVE;
        if (!"OK".equals(status)) return Saveability.UNPLAYABLE;
        if (url == null) return Saveability.NO_DIRECT_STREAM;
        return Saveability.SAVEABLE;
    }

    private static long parseLong(String s, long fallback) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
