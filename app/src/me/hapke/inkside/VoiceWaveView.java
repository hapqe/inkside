package me.hapke.inkside;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/**
 * Live voice indicator shown while dictating: a soft wave in the message box, its height
 * following the microphone level (with a gentle idle ripple so it never looks frozen). It
 * fills only the free room between the box's buttons (see {@link #setSpan}), never running
 * under them, and fades out towards both ends. Used by the main chat composer and the instant
 * chat, so both look the same.
 */
final class VoiceWaveView extends View {
    private final Paint main = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint echo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float density;
    private float level;
    private float shown;
    private boolean running;
    private int color;
    /** Where the wave may go: the first shown of these views, across its row. */
    private View[] spanViews = new View[0];
    private final int[] selfLoc = new int[2];
    private final int[] spanLoc = new int[2];
    private float shaderLeft = Float.NaN, shaderRight = Float.NaN;

    VoiceWaveView(Context ctx) {
        super(ctx);
        density = ctx.getResources().getDisplayMetrics().density;
        main.setStyle(Paint.Style.STROKE);
        main.setStrokeCap(Paint.Cap.ROUND);
        main.setStrokeJoin(Paint.Join.ROUND);
        main.setStrokeWidth(2.5f * density);
        echo.setStyle(Paint.Style.STROKE);
        echo.setStrokeCap(Paint.Cap.ROUND);
        echo.setStrokeJoin(Paint.Join.ROUND);
        echo.setStrokeWidth(1.5f * density);
        setColor(ThemeConfig.current().primary);
        // Lies behind the box's text and buttons: touches go to them.
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setColor(int argb) {
        color = argb;
        // Translucent: the curve sits behind the draft text and must not compete with it.
        main.setColor((argb & 0x00FFFFFF) | 0x8C000000);
        echo.setColor((argb & 0x00FFFFFF) | 0x40000000);
        shaderLeft = Float.NaN;
        invalidate();
    }

    /**
     * The room the wave keeps to: horizontally the first of these views that is shown, vertically
     * the row it sits in. Give the free gap between the box's buttons (the text field, or a
     * spacer standing in for it), so the wave never lies under a button. None given or none
     * shown: the whole view.
     */
    void setSpan(View... views) {
        spanViews = views != null ? views : new View[0];
        invalidate();
    }

    /** 0..1 microphone level; smoothed while drawing. */
    void setLevel(float v) {
        level = Math.max(0f, Math.min(1f, v));
    }

    void setRunning(boolean on) {
        if (on == running && (getVisibility() == VISIBLE) == on) return;
        running = on;
        animate().cancel();
        if (!on) {
            level = 0f;
            shown = 0f;
            setVisibility(GONE);
        } else {
            setAlpha(0f);
            setVisibility(VISIBLE);
            animate().alpha(1f).setDuration(180).start();
        }
        invalidate();
    }

    /**
     * Asks for no size of its own: the bubble is as tall as its text and buttons, and the wave
     * (MATCH_PARENT in that frame) is then laid across exactly that. Without this the default
     * measuring takes all the room offered, and the bubble grew over the whole screen.
     */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(
                MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY
                        ? MeasureSpec.getSize(widthMeasureSpec) : 0,
                MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
                        ? MeasureSpec.getSize(heightMeasureSpec) : 0);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!running) return;
        // Rise fast, fall slow — reads as speech rather than flicker.
        shown += (level - shown) * (level > shown ? 0.5f : 0.15f);
        float left = 0f, right = getWidth(), top = 0f, bottom = getHeight();
        View span = shownSpan();
        if (span != null) {
            getLocationInWindow(selfLoc);
            span.getLocationInWindow(spanLoc);
            left = Math.max(left, spanLoc[0] - selfLoc[0]);
            right = Math.min(right, spanLoc[0] - selfLoc[0] + span.getWidth());
            View row = span.getParent() instanceof View ? (View) span.getParent() : span;
            int[] rowLoc = new int[2];
            row.getLocationInWindow(rowLoc);
            top = Math.max(top, rowLoc[1] - selfLoc[1] + row.getPaddingTop());
            bottom = Math.min(bottom, rowLoc[1] - selfLoc[1] + row.getHeight() - row.getPaddingBottom());
            // Always along the bottom, as high as the buttons: when a draft of several lines
            // makes the row taller, the wave stays at its foot instead of the box's middle.
            float band = bandHeight(row, span);
            if (bottom - top > band) top = bottom - band;
        }
        float w = right - left;
        float h = bottom - top;
        if (w <= 0 || h <= 0) {
            postInvalidateOnAnimation();
            return;
        }
        updateFade(left, right);
        float t = SystemClock.uptimeMillis() / 1000f;
        float mid = top + h / 2f;
        float maxAmp = Math.max(0f, h / 2f - 3f * density);
        // Quiet: a low ripple; speaking: up to the row's top and bottom.
        float amp = maxAmp * Math.max(0.1f, shown);
        drawWave(canvas, left, w, mid, amp, t, 0f, main);
        drawWave(canvas, left, w, mid, amp * 0.7f, t * 1.3f, 2.1f, echo);
        postInvalidateOnAnimation();
    }

    private View shownSpan() {
        for (View v : spanViews) {
            if (v != null && v.getVisibility() == VISIBLE && v.isAttachedToWindow()
                    && v.getWidth() > 0) {
                return v;
            }
        }
        return null;
    }

    /**
     * How high the wave's band may be: the tallest shown button in the row, but at least one
     * line of text (48dp), so a single-line row keeps the wave across all of it.
     */
    private float bandHeight(View row, View span) {
        int h = 0;
        if (row instanceof android.view.ViewGroup && row != span) {
            android.view.ViewGroup g = (android.view.ViewGroup) row;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c == span || c instanceof android.widget.EditText) continue;
                if (c.getVisibility() == VISIBLE) h = Math.max(h, c.getHeight());
            }
        }
        return Math.max(h, 48f * density);
    }

    /** Both curves fade to nothing towards the ends of their room. */
    private void updateFade(float left, float right) {
        if (left == shaderLeft && right == shaderRight) return;
        shaderLeft = left;
        shaderRight = right;
        // Alpha 0 at the ends, full in the middle; the paints' own alpha keeps it translucent.
        int rgb = color & 0x00FFFFFF;
        int solid = rgb | 0xFF000000;
        float[] stops = {0f, 0.22f, 0.78f, 1f};
        main.setShader(new LinearGradient(left, 0, right, 0,
                new int[]{rgb, solid, solid, rgb}, stops,
                Shader.TileMode.CLAMP));
        echo.setShader(new LinearGradient(left, 0, right, 0,
                new int[]{rgb, solid, solid, rgb}, stops,
                Shader.TileMode.CLAMP));
    }

    private void drawWave(Canvas canvas, float x0, float w, float mid, float amp, float t,
            float phase, Paint p) {
        path.reset();
        float step = 3f * density;
        int n = Math.max(2, (int) Math.ceil(w / step));
        for (int i = 0; i <= n; i++) {
            float u = i / (float) n;
            // Calms down towards both ends, where it also fades out.
            float env = (float) Math.pow(Math.sin(Math.PI * u), 1.2);
            float y = (float) (0.62 * Math.sin(2 * Math.PI * (1.6 * u) + t * 5.2 + phase)
                    + 0.38 * Math.sin(2 * Math.PI * (3.1 * u) - t * 7.3 + phase * 1.7));
            float x = x0 + u * w;
            float yy = mid + amp * env * y;
            if (i == 0) path.moveTo(x, yy);
            else path.lineTo(x, yy);
        }
        canvas.drawPath(path, p);
    }
}
