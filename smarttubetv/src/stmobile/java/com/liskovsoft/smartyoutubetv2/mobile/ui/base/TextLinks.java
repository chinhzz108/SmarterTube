package com.liskovsoft.smartyoutubetv2.mobile.ui.base;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.ClickableSpan;
import android.view.MotionEvent;
import android.view.View;
import android.widget.TextView;

import com.liskovsoft.smartyoutubetv2.common.app.presenters.SearchPresenter;
import com.liskovsoft.smartyoutubetv2.mobile.nativecore.TubeTubeRustBridge;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Makes URLs, #hashtags and m:ss timestamps in a description / comment tappable, without
 * LinkMovementMethod (which would swallow every tap on the text view). Callers resolve the tapped
 * span themselves via {@link #spanAt}, so a tap elsewhere in the same view keeps its old behaviour
 * (collapse the description, open the reply thread).
 */
public final class TextLinks {
    public interface TimestampHandler {
        void onTimestamp(long positionMs);
    }

    private static final int LINK_COLOR = 0xFF3EA6FF;

    private TextLinks() {
    }

    /** Result of a single-pass Rust NEON description scan (spans + hashtags + YouTube video links). */
    public static final class DescriptionEntities {
        public final SpannableString linkified;
        public final String hashtags;
        public final java.util.List<String[]> youtubeLinks;

        DescriptionEntities(SpannableString linkified, String hashtags, java.util.List<String[]> youtubeLinks) {
            this.linkified = linkified;
            this.hashtags = hashtags;
            this.youtubeLinks = youtubeLinks;
        }
    }

    /**
     * Single-pass Rust NEON scanner producing clickable spans, up to {@code maxTags} distinct
     * hashtags, and up to {@code maxYtLinks} distinct YouTube video links from ONE scan (replaces
     * 3 separate description scans and eliminates static regex {@code YT_VIDEO}).
     */
    public static DescriptionEntities extractAll(Context context, CharSequence text,
                                                 TimestampHandler timestamps,
                                                 int maxTags, int maxYtLinks) {
        String s = text != null ? text.toString() : "";
        java.util.List<String[]> ytLinks = new java.util.ArrayList<>();
        if (s.isEmpty()) {
            return new DescriptionEntities(new SpannableString(""), null, ytLinks);
        }
        int[] matches = TubeTubeRustBridge.scanRichLinks(s, timestamps != null);
        if (matches.length == 0) {
            return new DescriptionEntities(new SpannableString(s), null, ytLinks);
        }
        CharSequence built = applyMatches(context, s, matches, 0, matches.length, 4, timestamps);
        SpannableString spanned = built instanceof SpannableString ? (SpannableString) built : new SpannableString(built);

        StringBuilder tagSb = new StringBuilder();
        Set<String> seenTags = new HashSet<>();
        int tagCount = 0;
        int len = s.length();
        for (int i = 0; i + 3 < matches.length; i += 4) {
            int type = matches[i];
            int start = matches[i + 1];
            int end = matches[i + 2];
            int extra = matches[i + 3];
            if (start < 0 || end <= start || end > len) {
                continue;
            }
            if (type == TubeTubeRustBridge.LINK_TYPE_HASHTAG && tagCount < maxTags) {
                String tag = s.substring(start, end);
                if (seenTags.add(tag)) {
                    if (tagSb.length() > 0) tagSb.append(' ');
                    tagSb.append(tag);
                    tagCount++;
                }
            } else if (type == TubeTubeRustBridge.LINK_TYPE_URL && extra > 0
                    && extra + 11 <= len && ytLinks.size() < maxYtLinks) {
                String id = s.substring(extra, extra + 11);
                boolean dup = false;
                for (String[] r : ytLinks) {
                    if (r[1].equals(id)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    ytLinks.add(new String[]{s.substring(start, end), id});
                }
            }
        }
        return new DescriptionEntities(spanned, tagSb.length() > 0 ? tagSb.toString() : null, ytLinks);
    }

    /** Distinct YouTube video links in the text as {url, videoId}, at most {@code max} (zero-regex Rust NEON). */
    public static java.util.List<String[]> youtubeVideoLinks(CharSequence text, int max) {
        java.util.List<String[]> result = new java.util.ArrayList<>();
        if (text == null || max <= 0) {
            return result;
        }
        String s = text.toString();
        if (s.indexOf("youtu") < 0) {
            return result;
        }
        int[] matches = TubeTubeRustBridge.scanRichLinks(s, false);
        int len = s.length();
        for (int i = 0; i + 3 < matches.length && result.size() < max; i += 4) {
            if (matches[i] != TubeTubeRustBridge.LINK_TYPE_URL) {
                continue;
            }
            int start = matches[i + 1];
            int end = matches[i + 2];
            int vidOff = matches[i + 3];
            if (vidOff <= 0 || vidOff + 11 > len || start < 0 || end <= start || end > len) {
                continue;
            }
            String id = s.substring(vidOff, vidOff + 11);
            boolean dup = false;
            for (String[] r : result) {
                if (r[1].equals(id)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                result.add(new String[]{s.substring(start, end), id});
            }
        }
        return result;
    }

    /** Up to {@code max} distinct hashtags from the text, space separated; null if none. */
    public static String hashtags(CharSequence text, int max) {
        if (text == null || max <= 0) {
            return null;
        }
        String s = text.toString();
        if (s.indexOf('#') < 0) {
            return null;
        }
        int[] matches = TubeTubeRustBridge.scanRichLinks(s, false);
        if (matches.length == 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new HashSet<>();
        int count = 0;
        int len = s.length();
        for (int i = 0; i + 3 < matches.length && count < max; i += 4) {
            if (matches[i] != TubeTubeRustBridge.LINK_TYPE_HASHTAG) {
                continue;
            }
            int start = matches[i + 1];
            int end = matches[i + 2];
            if (start < 0 || end <= start || end > len) {
                continue;
            }
            String tag = s.substring(start, end);
            if (!seen.add(tag)) {
                continue;
            }
            if (sb.length() > 0) sb.append(' ');
            sb.append(tag);
            count++;
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /**
     * @param timestamps null to leave timestamps as plain text (comments on a non-playing video)
     */
    public static SpannableString linkify(Context context, CharSequence text, TimestampHandler timestamps) {
        String s = text != null ? text.toString() : "";
        if (s.isEmpty()) {
            return new SpannableString("");
        }
        int[] matches = TubeTubeRustBridge.scanRichLinks(s, timestamps != null);
        if (matches.length == 0) {
            return new SpannableString(s);
        }
        CharSequence built = applyMatches(context, s, matches, 0, matches.length, 4, timestamps);
        return built instanceof SpannableString ? (SpannableString) built : new SpannableString(built);
    }

    /** Linkifies a single string from pre-scanned 4-int matches (eliminates duplicate Rust scan). */
    public static CharSequence linkifyMatches(Context context, String text, int[] matches,
                                              TimestampHandler timestamps) {
        if (text == null || text.isEmpty() || matches == null || matches.length == 0) {
            return text != null ? text : "";
        }
        return applyMatches(context, text, matches, 0, matches.length, 4, timestamps);
    }

    /**
     * Builds linkified CharSequence from pre-scanned batch matches (5-int stride:
     * {@code [itemIdx, type, start, end, extraSecs]}). Returns the raw {@link String} with ZERO
     * {@link SpannableString} allocation when the item has no rich entities (~75% of comments).
     */
    public static CharSequence linkifyBatchItem(Context context, String text,
                                                int[] batchMatches, int fromIndex, int toIndex,
                                                TimestampHandler timestamps) {
        if (text == null || text.isEmpty() || batchMatches == null || fromIndex >= toIndex) {
            return text != null ? text : "";
        }
        return applyMatches(context, text, batchMatches, fromIndex, toIndex, 5, timestamps);
    }

    private static CharSequence applyMatches(Context context, String s, int[] matches,
                                             int fromIndex, int toIndex, int stride,
                                             TimestampHandler timestamps) {
        final Context appContext = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        SpannableString result = null;
        int len = s.length();
        int fieldOffset = stride == 5 ? 1 : 0;
        for (int i = fromIndex; i + stride - 1 < toIndex; i += stride) {
            int type = matches[i + fieldOffset];
            int start = matches[i + fieldOffset + 1];
            int end = matches[i + fieldOffset + 2];
            int extraSecs = matches[i + fieldOffset + 3];
            if (start < 0 || end <= start || end > len) {
                continue;
            }
            LinkSpan span = null;
            if (type == TubeTubeRustBridge.LINK_TYPE_URL) {
                final String url = s.substring(start, end);
                span = new LinkSpan(() -> openUrl(appContext, url));
            } else if (type == TubeTubeRustBridge.LINK_TYPE_HASHTAG) {
                final String tag = s.substring(start, end);
                span = new LinkSpan(() -> {
                    if (appContext != null) {
                        SearchPresenter.instance(appContext).startSearch(tag);
                    }
                });
            } else if (type == TubeTubeRustBridge.LINK_TYPE_TIMESTAMP && timestamps != null) {
                final long ms = extraSecs * 1000L;
                span = new LinkSpan(() -> timestamps.onTimestamp(ms));
            }
            if (span != null) {
                if (result == null) {
                    result = new SpannableString(s);
                }
                result.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return result != null ? result : s;
    }

    /** The link under the touch point, or null. */
    public static ClickableSpan spanAt(TextView view, MotionEvent event) {
        CharSequence text = view.getText();
        Layout layout = view.getLayout();
        if (!(text instanceof Spanned) || layout == null) {
            return null;
        }
        float x = event.getX() - view.getTotalPaddingLeft() + view.getScrollX();
        float y = event.getY() - view.getTotalPaddingTop() + view.getScrollY();
        if (y < 0 || y > layout.getHeight()) {
            return null;
        }
        int line = layout.getLineForVertical((int) y);
        if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) {
            return null;
        }
        int offset = layout.getOffsetForHorizontal(line, x);
        ClickableSpan[] spans = ((Spanned) text).getSpans(offset, offset, ClickableSpan.class);
        return spans.length > 0 ? spans[0] : null;
    }

    public static void openUrl(Context context, String url) {
        if (context == null || url == null || url.trim().isEmpty()) {
            return;
        }
        try {
            Uri uri = Uri.parse(url.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null
                    || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || host == null || host.isEmpty()) {
                return;
            }
            String lowerHost = host.toLowerCase(Locale.ROOT);
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            // Pin only the exact YouTube hosts handled by SplashActivity's <intent-filter> so
            // music.youtube.com / studio.youtube.com / support.youtube.com still open externally.
            boolean internalYoutubeHost = lowerHost.equals("youtu.be")
                    || lowerHost.equals("youtube.com")
                    || lowerHost.equals("www.youtube.com")
                    || lowerHost.equals("m.youtube.com");
            if (internalYoutubeHost) {
                intent.setPackage(context.getPackageName());
            } else {
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                context.startActivity(intent);
            } catch (ActivityNotFoundException e) {
                if (internalYoutubeHost) {
                    intent.setPackage(null);
                    intent.addCategory(Intent.CATEGORY_BROWSABLE);
                    context.startActivity(intent);
                }
            }
        } catch (Exception e) {
            // No handler for the link — nothing sensible to do.
        }
    }

    private static final class LinkSpan extends ClickableSpan {
        private final Runnable mAction;

        LinkSpan(Runnable action) {
            mAction = action;
        }

        @Override
        public void onClick(View widget) {
            mAction.run();
        }

        @Override
        public void updateDrawState(TextPaint ds) {
            ds.setColor(LINK_COLOR);
            ds.setUnderlineText(false);
        }
    }
}
