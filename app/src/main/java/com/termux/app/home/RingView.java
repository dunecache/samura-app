package com.termux.app.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.termux.R;

/**
 * Header context ring: a full track arc in {@code samura_line} plus a
 * proportion arc in {@code samura_clay} starting at the top (-90 degrees).
 * With no known size only the track is drawn; the center label is owned
 * by the surrounding layout, not painted here.
 *
 * <p>{@link #percentFor(long, long)} is the single pure source for the
 * integer percent: the arc sweep, the ring's center text, and the
 * context sheet's title/bar all derive from it, so they cannot drift
 * apart. It is static and Android-free apart from the host class, which
 * keeps the arithmetic unit-testable under Robolectric.
 */
public final class RingView extends View {

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint progressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private long used;
    private long size;

    public RingView(Context context) {
        super(context);
        init(context);
    }

    public RingView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public RingView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        float strokeWidthPx = 3f * getResources().getDisplayMetrics().density;
        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(strokeWidthPx);
        trackPaint.setColor(ContextCompat.getColor(context, R.color.samura_line));
        progressPaint.setStyle(Paint.Style.STROKE);
        progressPaint.setStrokeWidth(strokeWidthPx);
        progressPaint.setStrokeCap(Paint.Cap.ROUND);
        progressPaint.setColor(ContextCompat.getColor(context, R.color.samura_clay));
        setBackground(null);
    }

    public void setUsage(long used, long size) {
        this.used = used;
        this.size = size;
        invalidate();
    }

    /** Integer context percent for a usage snapshot: {@code used/size}
     *  as a percent, rounded half-up and clamped to 0-100 (a snapshot
     *  reporting {@code used > size} renders as a full ring, a
     *  negative {@code used} as empty). Returns {@code -1} when no
     *  honest percentage exists ({@code size <= 0}: never reported, or
     *  reported non-positive) -- callers must render the unknown state
     *  (track only, em-dash center), never an invented percent. */
    public static int percentFor(long used, long size) {
        if (size <= 0) return -1;
        long percent = Math.round(100.0 * Math.max(0, used) / size);
        if (percent < 0) return 0;
        if (percent > 100) return 100;
        return (int) percent;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float strokeWidth = trackPaint.getStrokeWidth();
        float inset = strokeWidth / 2f;
        oval.set(inset, inset, getWidth() - inset, getHeight() - inset);
        canvas.drawArc(oval, -90f, 360f, false, trackPaint);
        int percent = percentFor(used, size);
        if (percent > 0) {
            canvas.drawArc(oval, -90f, 360f * percent / 100f, false, progressPaint);
        }
    }
}
