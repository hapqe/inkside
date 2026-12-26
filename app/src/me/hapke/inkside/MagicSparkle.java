package me.hapke.inkside;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.SweepGradient;

/**
 * What the magic button looks like at work: a ring of colour running around the selection
 * and small stars twinkling along it. When the answer is there the stars fly off and the
 * ring opens out; when there is none it just fades. Drawn by the canvas in screen space.
 */
final class MagicSparkle {
    private static final int[] COLORS = {0xFF8B5CF6, 0xFF38BDF8, 0xFFF472B6, 0xFFFBBF24};
    private static final int[] RING = {0xFF8B5CF6, 0xFF38BDF8, 0xFFF472B6, 0xFFFBBF24, 0xFF8B5CF6};
    private static final int STARS = 16;
    private static final long IN_MS = 220L, OUT_MS = 560L;

    private final float dp;
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint star = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Matrix spin = new Matrix();
    private final RectF box = new RectF();
    private SweepGradient gradient;
    private float gradientX = Float.NaN, gradientY = Float.NaN;

    private boolean on;
    private boolean found;
    private long startMs, endMs;

    MagicSparkle(float density) {
        this.dp = density;
        ring.setStyle(Paint.Style.STROKE);
        star.setStyle(Paint.Style.FILL);
    }

    boolean isOn() {
        return on;
    }

    void start(long nowMs) {
        on = true;
        startMs = nowMs;
        endMs = 0L;
    }

    /** The work is over; {@code found}: there is an answer, so it ends with a flourish. */
    void finish(boolean found, long nowMs) {
        if (!on || endMs != 0L) return;
        this.found = found;
        endMs = nowMs;
    }

    /** Draws around {@code around} (screen px); false once it has finished and gone. */
    boolean draw(Canvas canvas, RectF around, long nowMs) {
        if (!on) return false;
        float out = endMs == 0L ? 0f : (nowMs - endMs) / (float) OUT_MS;
        if (out >= 1f) {
            on = false;
            return false;
        }
        float t = (nowMs - startMs) / 1000f;
        float in = Math.min(1f, (nowMs - startMs) / (float) IN_MS);
        float alpha = in * (1f - out) * (1f - out);
        // The ring grows out of the selection, and opens further when the answer lands.
        float grow = (10f + (1f - in) * -8f + (found ? out * 14f : 0f)) * dp;
        box.set(around);
        box.inset(-grow, -grow);
        float cx = box.centerX(), cy = box.centerY();
        float radius = Math.min(16f * dp, Math.min(box.width(), box.height()) / 2f);

        if (gradient == null || cx != gradientX || cy != gradientY) {
            gradient = new SweepGradient(cx, cy, RING, null);
            gradientX = cx;
            gradientY = cy;
        }
        spin.setRotate((t * 200f) % 360f, cx, cy);
        gradient.setLocalMatrix(spin);
        ring.setShader(gradient);
        ring.setStrokeWidth(7f * dp);
        ring.setAlpha(Math.round(alpha * 60f));
        canvas.drawRoundRect(box, radius, radius, ring);
        ring.setStrokeWidth(2.2f * dp);
        ring.setAlpha(Math.round(alpha * 255f));
        canvas.drawRoundRect(box, radius, radius, ring);

        float w = box.width(), h = box.height();
        float perimeter = 2f * (w + h);
        for (int i = 0; i < STARS; i++) {
            // Each star drifts along the ring at its own pace and twinkles out of step.
            float seed = frac(i * 0.6180339f);
            float along = frac(i / (float) STARS + t * (0.05f + 0.05f * seed)) * perimeter;
            float x, y, nx, ny;
            if (along < w) {
                x = box.left + along; y = box.top; nx = 0f; ny = -1f;
            } else if (along < w + h) {
                x = box.right; y = box.top + along - w; nx = 1f; ny = 0f;
            } else if (along < 2f * w + h) {
                x = box.right - (along - w - h); y = box.bottom; nx = 0f; ny = 1f;
            } else {
                x = box.left; y = box.bottom - (along - 2f * w - h); nx = -1f; ny = 0f;
            }
            float twinkle = 0.5f + 0.5f * (float) Math.sin(t * (4.5f + 3f * seed) + i * 1.9f);
            float off = ((seed - 0.5f) * 14f + (found ? out * (26f + 30f * seed) : 0f)) * dp;
            float size = (2.5f + 5.5f * seed) * dp * (0.35f + 0.65f * twinkle) * (found ? 1f + out * 0.6f : 1f);
            star.setColor(COLORS[i % COLORS.length]);
            star.setAlpha(Math.round(alpha * (0.45f + 0.55f * twinkle) * 255f));
            drawStar(canvas, x + nx * off, y + ny * off, size);
        }
        return true;
    }

    /** A four-pointed star: four curves pinched towards the middle. */
    private void drawStar(Canvas canvas, float x, float y, float s) {
        float c = s * 0.18f;
        path.reset();
        path.moveTo(x, y - s);
        path.quadTo(x + c, y - c, x + s, y);
        path.quadTo(x + c, y + c, x, y + s);
        path.quadTo(x - c, y + c, x - s, y);
        path.quadTo(x - c, y - c, x, y - s);
        path.close();
        canvas.drawPath(path, star);
    }

    private static float frac(float v) {
        return v - (float) Math.floor(v);
    }
}
