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
    private static final int TRACK_COLOR = 0x59E8EEF5;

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
                mMarks.add(new Mark(segment.startProgress, Math.min(segment.endProgress, 1f), segment.color));
            }
        }
        invalidate();
    }

    public boolean hasSegments() {
        return !mMarks.isEmpty();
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
        float progressX = left + trackWidth * Math.min(Math.max(getProgress(), 0), max) / max;
        float radius = trackHeight / 2f;

        mPaint.setColor(TRACK_COLOR);
        mRect.set(left, top, right, bottom);
        canvas.drawRoundRect(mRect, radius, radius, mPaint);

        mPaint.setColor(mProgressColor);
        mRect.set(left, top, progressX, bottom);
        canvas.drawRoundRect(mRect, radius, radius, mPaint);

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
