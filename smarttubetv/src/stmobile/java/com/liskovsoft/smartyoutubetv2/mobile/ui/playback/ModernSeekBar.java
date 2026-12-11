package com.liskovsoft.smartyoutubetv2.mobile.ui.playback;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.widget.SeekBar;

import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.SeekBarSegment;

import java.util.ArrayList;
import java.util.List;

/**
 * Kakashi Modern player seek bar: crisp Chidori cyan fill, SponsorBlock & chapter marks,
 * and dynamic track thickening while actively scrubbing for confident one-handed precision.
 */
public class ModernSeekBar extends SeekBar {
    private static final float MIN_MARK_DP = 4f;
    private static final int TRACK_COLOR = 0x3DE8EEF5;
    private static final int BUFFERED_COLOR = 0x8CE8EEF5;

    private final List<Mark> mMarks = new ArrayList<>();
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final float mMinMarkPx;
    private final float mNormalTrackPx;
    private final float mActiveTrackPx;
    private final int mProgressColor;
    private boolean mScrubbing;

    private static final class Mark {
        final float start;
        final float end;
        final int color;

        Mark(float start, float end, int color) {
            this.start = start;
            this.end = end;
            this.color = color;
        }
    }

    public ModernSeekBar(Context context) {
        this(context, null);
    }

    public ModernSeekBar(Context context, AttributeSet attrs) {
        this(context, attrs, android.R.attr.seekBarStyle);
    }

    public ModernSeekBar(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        float density = context.getResources().getDisplayMetrics().density;
        mMinMarkPx = MIN_MARK_DP * density;
        mNormalTrackPx = 3.5f * density;
        mActiveTrackPx = 6f * density;
        mProgressColor = context.getResources().getColor(com.liskovsoft.smartyoutubetv2.tv.R.color.brand_accent);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) {
            if (mScrubbing) {
                mScrubbing = false;
                invalidate();
            }
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mScrubbing = true;
                invalidate();
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mScrubbing = false;
                invalidate();
                break;
            default:
                break;
        }
        return super.onTouchEvent(event);
    }

    public void addSegments(List<SeekBarSegment> segments) {
        if (segments == null) {
            mMarks.clear();
        } else {
            for (SeekBarSegment segment : segments) {
                if (segment == null
                        || !(segment.startProgress >= 0f && segment.startProgress < 1f && segment.endProgress >= 0f)) {
                    continue;
                }
                float s = segment.startProgress;
                float e = Math.min(segment.endProgress, 1f);
                if (!containsMark(s, e, segment.color)) {
                    mMarks.add(new Mark(s, e, segment.color));
                }
            }
        }
        invalidate();
    }

    /** Removes only SponsorBlock range marks (end > start), keeping chapter boundary ticks intact. */
    public void clearRangeSegments() {
        boolean removed = false;
        for (int i = mMarks.size() - 1; i >= 0; i--) {
            Mark m = mMarks.get(i);
            if (m.end - m.start > 0.0005f) {
                mMarks.remove(i);
                removed = true;
            }
        }
        if (removed) {
            invalidate();
        }
    }

    private boolean containsMark(float start, float end, int color) {
        for (int i = 0, n = mMarks.size(); i < n; i++) {
            Mark m = mMarks.get(i);
            if (m.color == color && Math.abs(m.start - start) < 0.0005f && Math.abs(m.end - end) < 0.0005f) {
                return true;
            }
        }
        return false;
    }

    public boolean hasSegments() {
        return !mMarks.isEmpty();
    }

    /**
     * Computes the overflow-safe SeekBar secondary progress representing how far ahead ExoPlayer
     * has preloaded/buffered the current video. Always clamped to [playedProgress..max] when valid.
     */
    public static int computeBufferedProgress(long positionMs, long bufferedPositionMs, long durationMs, int max) {
        if (durationMs <= 0L || max <= 0) {
            return 0;
        }
        long clampedPos = Math.max(0L, Math.min(positionMs, durationMs));
        long clampedBuf = bufferedPositionMs > 0L
                ? Math.max(clampedPos, Math.min(bufferedPositionMs, durationMs))
                : clampedPos;
        if (clampedBuf <= 0L) {
            return 0;
        }
        long scaled = (clampedBuf * (long) max) / durationMs;
        return (int) Math.max(0L, Math.min((long) max, scaled));
    }

    @Override
    protected synchronized void onDraw(Canvas canvas) {
        float trackWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        if (trackWidth <= 0f) {
            return;
        }
        float trackHeight = mScrubbing ? mActiveTrackPx : mNormalTrackPx;
        float left = getPaddingLeft();
        float right = left + trackWidth;
        float top = getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom() - trackHeight) / 2f;
        float bottom = top + trackHeight;
        int max = Math.max(getMax(), 1);
        int clampedProgress = Math.min(Math.max(getProgress(), 0), max);
        int clampedBuffered = Math.min(Math.max(getSecondaryProgress(), clampedProgress), max);
        float progressX = left + trackWidth * clampedProgress / max;
        float bufferedX = left + trackWidth * clampedBuffered / max;
        float radius = trackHeight / 2f;

        // 1. Base unbuffered track
        mPaint.setColor(TRACK_COLOR);
        mRect.set(left, top, right, bottom);
        canvas.drawRoundRect(mRect, radius, radius, mPaint);

        // 2. YouTube-style preloaded/buffered region ahead of playback head
        if (bufferedX > left) {
            mPaint.setColor(BUFFERED_COLOR);
            mRect.set(left, top, bufferedX, bottom);
            canvas.drawRoundRect(mRect, radius, radius, mPaint);
        }

        // 3. Played Chidori cyan progress fill
        if (progressX > left) {
            mPaint.setColor(mProgressColor);
            mRect.set(left, top, progressX, bottom);
            canvas.drawRoundRect(mRect, radius, radius, mPaint);
        }

        for (int i = 0, n = mMarks.size(); i < n; i++) {
            Mark mark = mMarks.get(i);
            float startX = Math.min(left + mark.start * trackWidth, Math.max(left, right - mMinMarkPx));
            float endX = Math.min(right, Math.max(left + mark.end * trackWidth, startX + mMinMarkPx));
            mPaint.setColor(mark.color);
            canvas.drawRect(startX, top, endX, bottom, mPaint);
        }

        drawThumb(canvas);
    }

    private void drawThumb(Canvas canvas) {
        Drawable thumb = getThumb();
        if (thumb != null) {
            int saveCount = canvas.save();
            canvas.translate(getPaddingLeft() - getThumbOffset(), getPaddingTop());
            thumb.draw(canvas);
            canvas.restoreToCount(saveCount);
        }
    }
}
