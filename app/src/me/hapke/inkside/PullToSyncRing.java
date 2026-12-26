package me.hapke.inkside;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.View;

/**
 * The ring above the explorer's list while it is pulled down past its top: it fills with the
 * pull (the same ring as the canvas's "add a page" overscroll), turns into a filled disc once
 * letting go would sync, and spins while the sync runs. Colours are read from the current
 * theme on every frame, so a theme change never leaves it behind.
 */
final class PullToSyncRing extends View {
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();
    private final Drawable icon;
    private final float density;

    /** 0..1 of the pull needed to sync. */
    private float charge;
    private boolean spinning;
    private long spinStart;
    /** 1 = full size; shrinks to 0 as the ring leaves. */
    private float scale = 1f;

    PullToSyncRing(Context ctx) {
        super(ctx);
        density = ctx.getResources().getDisplayMetrics().density;
        Drawable d = ctx.getDrawable(R.drawable.ic_sync);
        icon = d != null ? d.mutate() : null;
        track.setStyle(Paint.Style.STROKE);
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeCap(Paint.Cap.ROUND);
        disc.setStyle(Paint.Style.FILL);
        setWillNotDraw(false);
    }

    void setCharge(float c) {
        charge = Math.max(0f, Math.min(1f, c));
        invalidate();
    }

    boolean ready() {
        return charge >= 0.999f;
    }

    void setSpinning(boolean on) {
        if (spinning == on) return;
        spinning = on;
        spinStart = SystemClock.uptimeMillis();
        postInvalidateOnAnimation();
    }

    void setRingScale(float s) {
        scale = Math.max(0f, Math.min(1f, s));
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (charge <= 0.01f && !spinning) return;
        ThemeConfig.AppTheme t = ThemeConfig.current();
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float r = dp(18) * scale;
        if (r <= 0.5f) return;
        long now = SystemClock.uptimeMillis();
        int iconColor;
        float iconAngle;
        float iconAlpha;
        if (spinning || ready()) {
            // Ready (and running): a filled disc, like the canvas ring saying "let go now".
            r *= 1.12f;
            disc.setColor(t.primaryContainer);
            c.drawCircle(cx, cy, r, disc);
            if (SketchStyle.on) {
                track.setStrokeWidth(dp(2));
                track.setColor(SketchStyle.ink);
                c.drawCircle(cx, cy, r, track);
            }
            iconColor = t.onPrimaryContainer;
            iconAlpha = 1f;
            iconAngle = spinning ? ((now - spinStart) % 1000L) / 1000f * 360f : 180f;
        } else {
            track.setStrokeWidth(dp(3));
            track.setColor((t.primary & 0x00FFFFFF) | 0x55000000);
            c.drawCircle(cx, cy, r, track);
            arc.setStrokeWidth(dp(3.5f));
            arc.setColor(t.primary);
            arcRect.set(cx - r, cy - r, cx + r, cy + r);
            c.drawArc(arcRect, -90f, 360f * charge, false, arc);
            iconColor = t.primary;
            iconAlpha = 0.35f + 0.65f * charge;
            iconAngle = 180f * charge;
        }
        if (icon != null) {
            int half = Math.round(r * 0.62f);
            icon.setTint(iconColor);
            icon.setAlpha(Math.round(255 * iconAlpha));
            icon.setBounds(Math.round(cx) - half, Math.round(cy) - half,
                    Math.round(cx) + half, Math.round(cy) + half);
            c.save();
            c.rotate(iconAngle, cx, cy);
            icon.draw(c);
            c.restore();
        }
        if (spinning) postInvalidateOnAnimation();
    }

    private float dp(float v) {
        return v * density;
    }
}
