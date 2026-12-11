package com.liskovsoft.smartyoutubetv2.mobile.ui.dialogs;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.liskovsoft.googlecommon.common.models.auth.AccessToken;
import com.liskovsoft.googlecommon.service.oauth.YouTubeAccount;
import com.liskovsoft.mediaserviceinterfaces.data.CommentItem;
import com.liskovsoft.mediaserviceinterfaces.oauth.Account;
import com.liskovsoft.sharedutils.okhttp.OkHttpManager;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;
import com.liskovsoft.youtubeapi.auth.V2.AuthService;
import com.liskovsoft.youtubeapi.common.helpers.PostDataHelper;
import com.liskovsoft.youtubeapi.service.YouTubeSignInService;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Native phone comment & reply composer calling YouTube InnerTube directly with the user's
 * authenticated OAuth Bearer token.
 *
 * Strategy:
 * 1. Fetches live `createCommentParams` from `/youtubei/v1/next` (ANDROID client) and caches it
 *    per videoId; falls back to our native Rust Protobuf encoder (`TubeTubeRustBridge`) when needed.
 * 2. Submits `/youtubei/v1/comment/create_comment` (or `create_comment_reply` for replies), trying
 *    ANDROID client context first and automatically falling back to TV context if the token scope
 *    requires it.
 * 3. Returns an optimistic {@link CommentItem} on HTTP 200 so the new comment renders immediately.
 */
public final class MobileCommentComposer {
    private static final String TAG = "MobileCommentComposer";
    private static final String URL_NEXT = "https://www.youtube.com/youtubei/v1/next?prettyPrint=false";
    private static final String URL_CREATE_COMMENT = "https://www.youtube.com/youtubei/v1/comment/create_comment?prettyPrint=false";
    private static final String URL_CREATE_REPLY = "https://www.youtube.com/youtubei/v1/comment/create_comment_reply?prettyPrint=false";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final long TOKEN_TTL_MS = 45L * 60L * 1000L;

    private static final ExecutorService sExecutor = Executors.newSingleThreadExecutor();
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final Map<String, String> sCreateParamsCache = new ConcurrentHashMap<>();

    private static volatile String sCachedRefreshToken;
    private static volatile String sCachedAuthHeader;
    private static volatile long sCachedAuthAtMs;

    public interface Callback {
        void onSuccess(@NonNull CommentItem posted);
        void onError(@NonNull String message, boolean needSignIn);
    }

    private MobileCommentComposer() {}

    public static boolean isSignedIn() {
        Account acc = YouTubeSignInService.instance().getSelectedAccount();
        return acc instanceof YouTubeAccount
                && !TextUtils.isEmpty(((YouTubeAccount) acc).getRefreshToken());
    }

    @Nullable
    public static Account getCurrentAccount() {
        return YouTubeSignInService.instance().getSelectedAccount();
    }

    /** Submits a top-level comment (parentCommentId == null) or a reply asynchronously. */
    public static void post(@NonNull String videoId,
                            @Nullable String parentCommentId,
                            @NonNull String rawText,
                            @NonNull Callback callback) {
        final String text = rawText.trim();
        if (TextUtils.isEmpty(text)) {
            callback.onError("Please enter a comment first.", false);
            return;
        }
        Account account = getCurrentAccount();
        if (!(account instanceof YouTubeAccount) || TextUtils.isEmpty(((YouTubeAccount) account).getRefreshToken())) {
            callback.onError("Sign in to your Google account to post comments.", true);
            return;
        }

        final YouTubeAccount ytAccount = (YouTubeAccount) account;
        sExecutor.execute(() -> {
            try {
                String authHeader = obtainAuthHeader(ytAccount, false);
                if (TextUtils.isEmpty(authHeader)) {
                    deliverError(callback, "Session expired. Please sign in again to comment.", true);
                    return;
                }
                String pageId = ytAccount.getPageIdToken();
                String cacheKey = createParamsCacheKey(ytAccount, pageId, videoId);
                boolean isReply = !TextUtils.isEmpty(parentCommentId);

                String params;
                if (isReply) {
                    params = TubeTubeRustBridge.encodeCreateReplyParams(videoId, parentCommentId);
                } else {
                    params = resolveCreateCommentParams(cacheKey, videoId, authHeader, pageId);
                }

                PostOutcome outcome = submitCommentRequest(isReply, params, text, authHeader, pageId, false);
                if (outcome.httpCode == 401) {
                    // Refresh expired OAuth token once and retry
                    String freshAuth = obtainAuthHeader(ytAccount, true);
                    if (!TextUtils.isEmpty(freshAuth)) {
                        authHeader = freshAuth;
                        outcome = submitCommentRequest(isReply, params, text, authHeader, pageId, false);
                    }
                }
                if (!outcome.ok && (outcome.httpCode == 400 || outcome.httpCode == 403)) {
                    if (!isReply && outcome.httpCode == 400) {
                        // Cached dynamic createCommentParams may have expired; evict and re-fetch fresh params before retry.
                        sCreateParamsCache.remove(cacheKey);
                        params = resolveCreateCommentParams(cacheKey, videoId, authHeader, pageId);
                    }
                    // Retry with TV client context (matches SmartTube TV OAuth token client)
                    PostOutcome tvOutcome = submitCommentRequest(isReply, params, text, authHeader, pageId, true);
                    if (tvOutcome.ok) {
                        outcome = tvOutcome;
                    }
                }

                if (outcome.ok) {
                    String commentId = !TextUtils.isEmpty(outcome.commentId)
                            ? outcome.commentId
                            : "local_" + System.currentTimeMillis();
                    CommentItem posted = new PostedCommentItem(
                            commentId,
                            text,
                            ytAccount.getName() != null ? ytAccount.getName() : "You",
                            ytAccount.getAvatarImageUrl(),
                            "Just now");
                    sMain.post(() -> callback.onSuccess(posted));
                } else {
                    String err = friendlyError(outcome.httpCode, outcome.errorMessage);
                    boolean reauth = outcome.httpCode == 401;
                    deliverError(callback, err, reauth);
                }
            } catch (Exception e) {
                Log.w(TAG, "post failed: " + e.getMessage());
                deliverError(callback, "Couldn't post comment. Check your connection and try again.", false);
            }
        });
    }

    private static void deliverError(Callback cb, String msg, boolean needSignIn) {
        sMain.post(() -> cb.onError(msg, needSignIn));
    }

    private static synchronized String obtainAuthHeader(YouTubeAccount account, boolean forceRefresh) {
        String refresh = account.getRefreshToken();
        if (TextUtils.isEmpty(refresh)) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (!forceRefresh
                && refresh.equals(sCachedRefreshToken)
                && !TextUtils.isEmpty(sCachedAuthHeader)
                && (now - sCachedAuthAtMs) < TOKEN_TTL_MS) {
            return sCachedAuthHeader;
        }
        AccessToken token;
        try {
            token = AuthService.instance().updateAccessToken(refresh);
        } catch (IllegalStateException e) {
            // RetrofitHelper throws IllegalStateException on HTTP 400/401/403 (e.g. revoked/expired
            // refresh token -> invalid_grant). Treat non-IO failures as expired auth so the UI
            // prompts the user to sign in again instead of showing a misleading network error.
            if (e.getCause() instanceof IOException) {
                throw e;
            }
            sCachedAuthHeader = null;
            sCachedRefreshToken = null;
            sCachedAuthAtMs = 0L;
            return null;
        }
        if (token == null || TextUtils.isEmpty(token.getAccessToken())) {
            sCachedAuthHeader = null;
            sCachedRefreshToken = null;
            sCachedAuthAtMs = 0L;
            return null;
        }
        String type = !TextUtils.isEmpty(token.getTokenType()) ? token.getTokenType() : "Bearer";
        sCachedRefreshToken = refresh;
        sCachedAuthHeader = type + " " + token.getAccessToken();
        sCachedAuthAtMs = now;
        return sCachedAuthHeader;
    }

    /** Clears cached createCommentParams under memory pressure / background trim. */
    public static void trimMemory() {
        sCreateParamsCache.clear();
    }

    private static String createParamsCacheKey(YouTubeAccount account, @Nullable String pageId, String videoId) {
        String refresh = account.getRefreshToken();
        int refreshHash = refresh != null ? refresh.hashCode() : 0;
        return refreshHash + "|" + (pageId != null ? pageId : "") + "|" + videoId;
    }

    private static String resolveCreateCommentParams(String cacheKey, String videoId, String authHeader, @Nullable String pageId) {
        String cached = sCreateParamsCache.get(cacheKey);
        if (!TextUtils.isEmpty(cached)) {
            return cached;
        }
        try {
            String bodyJson = PostDataHelper.createQueryAndroid("\"videoId\":\"" + escapeJson(videoId) + "\"");
            Request.Builder rb = new Request.Builder()
                    .url(URL_NEXT)
                    .header("Content-Type", "application/json")
                    .header("Authorization", authHeader)
                    .post(RequestBody.create(JSON, bodyJson));
            if (!TextUtils.isEmpty(pageId)) {
                rb.header("X-Goog-Pageid", pageId);
            }
            OkHttpClient client = OkHttpManager.instance().getClient();
            try (Response resp = client.newCall(rb.build()).execute()) {
                ResponseBody body = resp.body();
                if (resp.isSuccessful() && body != null) {
                    byte[] rawBytes = body.bytes();
                    String extracted = TubeTubeRustBridge.isNativeLoaded()
                            ? TubeTubeRustBridge.extractJsonStringField(rawBytes, "createCommentParams")
                            : extractJsonStringField(new String(rawBytes, java.nio.charset.Charset.forName("UTF-8")), "createCommentParams");
                    if (!TextUtils.isEmpty(extracted)) {
                        if (sCreateParamsCache.size() >= 128) {
                            sCreateParamsCache.clear();
                        }
                        sCreateParamsCache.put(cacheKey, extracted);
                        return extracted;
                    }
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "Dynamic createCommentParams lookup skipped: " + e.getMessage());
        }
        return TubeTubeRustBridge.encodeCreateCommentParams(videoId);
    }

    private static PostOutcome submitCommentRequest(boolean isReply,
                                                    String params,
                                                    String text,
                                                    String authHeader,
                                                    @Nullable String pageId,
                                                    boolean useTvContext) throws IOException {
        String paramKey = isReply ? "createReplyParams" : "createCommentParams";
        String fields = "\"" + paramKey + "\":\"" + escapeJson(params)
                + "\",\"commentText\":\"" + escapeJson(text) + "\"";
        String bodyJson = useTvContext
                ? PostDataHelper.createQueryTV(fields)
                : PostDataHelper.createQueryAndroid(fields);

        Request.Builder rb = new Request.Builder()
                .url(isReply ? URL_CREATE_REPLY : URL_CREATE_COMMENT)
                .header("Content-Type", "application/json")
                .header("Authorization", authHeader)
                .post(RequestBody.create(JSON, bodyJson));
        if (!TextUtils.isEmpty(pageId)) {
            rb.header("X-Goog-Pageid", pageId);
        }

        OkHttpClient client = OkHttpManager.instance().getClient();
        try (Response resp = client.newCall(rb.build()).execute()) {
            ResponseBody rbBody = resp.body();
            byte[] rawBytes = rbBody != null ? rbBody.bytes() : new byte[0];
            if (!resp.isSuccessful()) {
                return new PostOutcome(false, resp.code(), null, parseServerErrorBytes(rawBytes));
            }
            if (TubeTubeRustBridge.isNativeLoaded()) {
                String errMsg = TubeTubeRustBridge.extractJsonErrorMessage(rawBytes);
                if (!TextUtils.isEmpty(errMsg) && containsAscii(rawBytes, "\"error\"") && containsAscii(rawBytes, "\"code\"")) {
                    return new PostOutcome(false, resp.code(), null, errMsg);
                }
                String createdId = TubeTubeRustBridge.extractJsonStringField(rawBytes, "commentId");
                return new PostOutcome(true, resp.code(), createdId, null);
            }
            String raw = new String(rawBytes, java.nio.charset.Charset.forName("UTF-8"));
            if (raw.contains("\"error\"") && raw.contains("\"code\"")) {
                return new PostOutcome(false, resp.code(), null, parseServerError(raw));
            }
            String createdId = extractJsonStringField(raw, "commentId");
            return new PostOutcome(true, resp.code(), createdId, null);
        }
    }

    /** Fast zero-regex JSON string-field extractor (handles unicode escapes and skips non-string values). */
    static String extractJsonStringField(@Nullable String json, @NonNull String key) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        String needle = "\"" + key + "\"";
        int searchFrom = 0;
        int len = json.length();
        while (searchFrom < len) {
            int idx = json.indexOf(needle, searchFrom);
            if (idx < 0) {
                return null;
            }
            int pos = idx + needle.length();
            while (pos < len && Character.isWhitespace(json.charAt(pos))) {
                pos++;
            }
            if (pos >= len || json.charAt(pos) != ':') {
                searchFrom = idx + needle.length();
                continue;
            }
            pos++;
            while (pos < len && Character.isWhitespace(json.charAt(pos))) {
                pos++;
            }
            // Value must start with '"' (skip null / objects like {"runs":[...]} / numbers / arrays).
            if (pos >= len || json.charAt(pos) != '"') {
                searchFrom = pos;
                continue;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = pos + 1; i < len; i++) {
                char c = json.charAt(i);
                if (c == '\\' && i + 1 < len) {
                    char esc = json.charAt(++i);
                    switch (esc) {
                        case '"':
                        case '\\':
                        case '/':
                            sb.append(esc);
                            break;
                        case 'n':
                            sb.append('\n');
                            break;
                        case 'r':
                            sb.append('\r');
                            break;
                        case 't':
                            sb.append('\t');
                            break;
                        case 'b':
                            sb.append('\b');
                            break;
                        case 'f':
                            sb.append('\f');
                            break;
                        case 'u':
                            if (i + 4 < len) {
                                try {
                                    int code = Integer.parseInt(json.substring(i + 1, i + 5), 16);
                                    sb.append((char) code);
                                    i += 4;
                                } catch (NumberFormatException ignored) {
                                    sb.append('u');
                                }
                            } else {
                                sb.append('u');
                            }
                            break;
                        default:
                            sb.append(esc);
                            break;
                    }
                } else if (c == '"') {
                    return sb.toString();
                } else {
                    sb.append(c);
                }
            }
            return null;
        }
        return null;
    }

    static String escapeJson(String input) {
        if (input == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() + 16);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }

    private static String parseServerErrorBytes(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return null;
        }
        if (TubeTubeRustBridge.isNativeLoaded()) {
            return TubeTubeRustBridge.extractJsonErrorMessage(rawBytes);
        }
        return parseServerError(new String(rawBytes, java.nio.charset.Charset.forName("UTF-8")));
    }

    private static boolean containsAscii(byte[] hay, String needle) {
        int nLen = needle.length();
        if (hay == null || hay.length < nLen) return false;
        char first = needle.charAt(0);
        for (int i = 0; i <= hay.length - nLen; i++) {
            if ((hay[i] & 0xFF) == first) {
                boolean match = true;
                for (int j = 1; j < nLen; j++) {
                    if ((hay[i + j] & 0xFF) != needle.charAt(j)) {
                        match = false;
                        break;
                    }
                }
                if (match) return true;
            }
        }
        return false;
    }

    private static String parseServerError(String raw) {
        if (TextUtils.isEmpty(raw)) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(raw);
            JSONObject err = obj.optJSONObject("error");
            if (err != null) {
                String msg = err.optString("message", "");
                if (!TextUtils.isEmpty(msg)) {
                    return msg;
                }
            }
        } catch (Exception ignored) {
        }
        return extractJsonStringField(raw, "message");
    }

    static String friendlyError(int httpCode, @Nullable String serverMessage) {
        if (httpCode == 401) {
            return "Session expired. Please sign in again to comment.";
        }
        if (httpCode == 403) {
            if (serverMessage != null && serverMessage.toLowerCase().contains("channel")) {
                return "Create a YouTube channel on this Google account before commenting.";
            }
            return "YouTube blocked comment posting on this account or video (403).";
        }
        if (serverMessage != null && !serverMessage.trim().isEmpty()) {
            return serverMessage.trim();
        }
        return "Couldn't post comment (HTTP " + httpCode + ").";
    }

    private static final class PostOutcome {
        final boolean ok;
        final int httpCode;
        final String commentId;
        final String errorMessage;

        PostOutcome(boolean ok, int httpCode, String commentId, String errorMessage) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.commentId = commentId;
            this.errorMessage = errorMessage;
        }
    }

    /** Optimistic local CommentItem inserted right after a successful post. */
    static final class PostedCommentItem implements CommentItem {
        private final String mId;
        private final String mMessage;
        private final String mAuthorName;
        private final String mAuthorPhoto;
        private final String mPublishedDate;

        PostedCommentItem(String id, String message, String authorName, String authorPhoto, String publishedDate) {
            mId = id;
            mMessage = message;
            mAuthorName = authorName;
            mAuthorPhoto = authorPhoto;
            mPublishedDate = publishedDate;
        }

        @Override public String getId() { return mId; }
        @Override public String getMessage() { return mMessage; }
        @Override public String getAuthorName() { return mAuthorName; }
        @Override public String getAuthorPhoto() { return mAuthorPhoto; }
        @Override public String getPublishedDate() { return mPublishedDate; }
        @Override public String getNestedCommentsKey() { return null; }
        @Override public boolean isLiked() { return false; }
        @Override public String getLikeCount() { return ""; }
        @Override public String getReplyCount() { return ""; }
        @Override public boolean isEmpty() { return true; }
    }
}
