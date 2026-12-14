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

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float strokeWidth = trackPaint.getStrokeWidth();
        float inset = strokeWidth / 2f;
        oval.set(inset, inset, getWidth() - inset, getHeight() - inset);
        canvas.drawArc(oval, -90f, 360f, false, trackPaint);
        if (size > 0 && used > 0) {
            float sweep = 360f * used / size;
            if (sweep > 360f) sweep = 360f;
            if (sweep < 0f) sweep = 0f;
            canvas.drawArc(oval, -90f, sweep, false, progressPaint);
        }
    }
}
