package com.termux.app.home;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.provider.Settings;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.termux.R;

/**
 * Timeline step dot (mockup {@code li::before}): an 11dp circle with a
 * 1.5dp border. The dot center sits 9.5dp from the view's left content
 * edge and 11.5dp from the top (the view is laid out 37dp wide inside a
 * 30dp rail with a −7dp left margin so the breathing halo is not
 * clipped). States mirror the mockup classes: done (filled leaf),
 * bad (filled bad), part (left half clay), now (filled leaf plus a
 * 3.2s breathing halo unless reduced motion is on), stopped (hollow
 * clay border), and the base hollow mute dot.
 */
public final class StepDotView extends View {

    public enum State { DONE, FAILED, PART, NOW, STOPPED, BASE }

    private static final float DOT_RADIUS_DP = 5.5f;
    private static final float CENTER_X_DP = 16.5f;
    private static final float CENTER_Y_DP = 12.5f;
    private static final float HALO_MAX_DP = 7f;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path circlePath = new Path();
    private final RectF bounds = new RectF();

    private int leafColor;
    private int clayColor;
    private int badColor;
    private int muteColor;
    private int bgColor;
    private State state = State.BASE;
    private float haloFraction;
    private ValueAnimator animator;

    public StepDotView(Context context) {
        super(context);
        leafColor = ContextCompat.getColor(context, R.color.samura_leaf);
        clayColor = ContextCompat.getColor(context, R.color.samura_clay);
        badColor = ContextCompat.getColor(context, R.color.samura_bad);
        muteColor = ContextCompat.getColor(context, R.color.samura_mute);
        bgColor = ContextCompat.getColor(context, R.color.samura_bg);
        haloPaint.setStyle(Paint.Style.FILL);
        haloPaint.setColor(leafColor);
        strokePaint.setStyle(Paint.Style.STROKE);
        setBackground(null);
    }

    public void setState(State newState) {
        State next = newState == null ? State.BASE : newState;
        if (next == state) {
            updateAnimator();
            return;
        }
        state = next;
        haloFraction = 0f;
        updateAnimator();
        invalidate();
    }

    private void updateAnimator() {
        boolean shouldAnimate = state == State.NOW && !isReducedMotion(getContext());
        if (shouldAnimate && animator == null) {
            animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(1600);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setRepeatMode(ValueAnimator.REVERSE);
            animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator animation) {
                    haloFraction = (Float) animation.getAnimatedValue();
                    invalidate();
                }
            });
        }
        if (shouldAnimate && isAttachedToWindow() && !animator.isRunning()) {
            animator.start();
        } else if (!shouldAnimate && animator != null && animator.isRunning()) {
            animator.cancel();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateAnimator();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null && animator.isRunning()) animator.cancel();
        super.onDetachedFromWindow();
    }

    public static boolean isReducedMotion(Context context) {
        try {
            String value = Settings.Global.getString(context.getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE);
            return value != null && Float.parseFloat(value) == 0f;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float density = getResources().getDisplayMetrics().density;
        float cx = CENTER_X_DP * density;
        float cy = CENTER_Y_DP * density;
        float radius = DOT_RADIUS_DP * density;
        float strokeWidth = 1.5f * density;
        bounds.set(cx - radius, cy - radius, cx + radius, cy + radius);
        circlePath.reset();
        circlePath.addOval(bounds, Path.Direction.CW);

        if (state == State.NOW && haloFraction > 0f) {
            double wave = Math.sin(haloFraction * Math.PI);
            haloPaint.setAlpha((int) (255 * 0.22 * wave));
            canvas.drawCircle(cx, cy, radius + (float) (HALO_MAX_DP * density * wave), haloPaint);
        }

        strokePaint.setStrokeWidth(strokeWidth);
        switch (state) {
            case DONE:
            case NOW:
                fillPaint.setColor(leafColor);
                canvas.drawPath(circlePath, fillPaint);
                strokePaint.setColor(leafColor);
                canvas.drawPath(circlePath, strokePaint);
                break;
            case FAILED:
                fillPaint.setColor(badColor);
                canvas.drawPath(circlePath, fillPaint);
                strokePaint.setColor(badColor);
                canvas.drawPath(circlePath, strokePaint);
                break;
            case PART:
                fillPaint.setColor(bgColor);
                canvas.drawPath(circlePath, fillPaint);
                canvas.save();
                canvas.clipPath(circlePath);
                fillPaint.setColor(clayColor);
                canvas.drawRect(bounds.left, bounds.top, cx, bounds.bottom, fillPaint);
                canvas.restore();
                strokePaint.setColor(clayColor);
                canvas.drawPath(circlePath, strokePaint);
                break;
            case STOPPED:
                fillPaint.setColor(bgColor);
                canvas.drawPath(circlePath, fillPaint);
                strokePaint.setColor(clayColor);
                canvas.drawPath(circlePath, strokePaint);
                break;
            case BASE:
            default:
                fillPaint.setColor(bgColor);
                canvas.drawPath(circlePath, fillPaint);
                strokePaint.setColor(muteColor);
                canvas.drawPath(circlePath, strokePaint);
                break;
        }
    }
}
