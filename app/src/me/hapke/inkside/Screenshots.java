package me.hapke.inkside;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;

/**
 * Double-tap with three fingers anywhere in the app, then drag open the area to keep.
 * The picture goes to the clipboard — the one every paste uses, see {@link CanvasPaste} — and
 * is offered in the chat until something else is copied.
 */
final class Screenshots {
    private static final long TAP_MS = 350L;
    private static final long DOUBLE_MS = 500L;

    private final MainActivity act;
    private final float slop;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private long downMs;
    private long lastTapMs;
    private int maxPointers;
    private boolean moved;
    private float downX, downY;
    private Overlay overlay;

    Screenshots(MainActivity act) {
        this.act = act;
        this.slop = ViewConfiguration.get(act).getScaledTouchSlop() * 2f;
    }

    boolean isActive() {
        return overlay != null;
    }

    /** Sees every touch before the views do; never consumes. */
    void onTouch(MotionEvent ev) {
        if (overlay != null) return;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                maxPointers = 1;
                moved = false;
                downMs = ev.getEventTime();
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                maxPointers = Math.max(maxPointers, ev.getPointerCount());
                if (ev.getPointerCount() == 3) {
                    downX = meanX(ev);
                    downY = meanY(ev);
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (ev.getPointerCount() == 3 && Math.hypot(meanX(ev) - downX, meanY(ev) - downY) > slop) {
                    moved = true;
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
                // The first finger off ends a three-finger tap (or not).
                if (ev.getPointerCount() == 3 && maxPointers == 3 && !moved
                        && ev.getEventTime() - downMs <= TAP_MS) {
                    long now = ev.getEventTime();
                    if (lastTapMs != 0 && now - lastTapMs <= DOUBLE_MS) {
                        lastTapMs = 0;
                        handler.post(this::begin);
                    } else {
                        lastTapMs = now;
                    }
                } else if (ev.getPointerCount() == 3) {
                    lastTapMs = 0;
                }
                maxPointers = 0;
                break;
            case MotionEvent.ACTION_CANCEL:
                maxPointers = 0;
                lastTapMs = 0;
                break;
            default:
                break;
        }
    }

    private static float meanX(MotionEvent e) {
        float s = 0f;
        for (int i = 0; i < e.getPointerCount(); i++) s += e.getRawX(i);
        return s / Math.max(1, e.getPointerCount());
    }

    private static float meanY(MotionEvent e) {
        float s = 0f;
        for (int i = 0; i < e.getPointerCount(); i++) s += e.getRawY(i);
        return s / Math.max(1, e.getPointerCount());
    }

    private void begin() {
        if (overlay != null || act.isFinishing()) return;
        ViewGroup decor = (ViewGroup) act.getWindow().getDecorView();
        overlay = new Overlay(act);
        decor.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK);
    }

    private void finish(Rect area) {
        Overlay o = overlay;
        overlay = null;
        lastTapMs = 0;
        if (o != null && o.getParent() != null) ((ViewGroup) o.getParent()).removeView(o);
        if (area == null) return;
        // Let the dim layer leave the screen before the pixels are read.
        handler.postDelayed(() -> capture(area), 120);
    }

    private void capture(Rect area) {
        if (act.isFinishing()) return;
        try {
            final Bitmap bmp = Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888);
            PixelCopy.request(act.getWindow(), area, bmp, result -> {
                if (result == PixelCopy.SUCCESS) done(bmp);
                else act.snackbar("Could not take the screenshot", false);
            }, handler);
        } catch (Throwable t) {
            act.snackbar("Could not take the screenshot", false);
        }
    }

    private void done(Bitmap bmp) {
        // Encoding a full-screen PNG takes a few hundred ms: not on the UI thread.
        new Thread(() -> {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
            bmp.recycle();
            byte[] png = bos.toByteArray();
            boolean saved = false;
            try (FileOutputStream out = new FileOutputStream(ScreenshotProvider.file(act))) {
                out.write(png);
                saved = true;
            } catch (Exception ignored) {
                // The chat still gets it.
            }
            final boolean onClipboard = saved;
            act.runOnUiThread(() -> {
                if (act.isDead()) return;
                if (onClipboard) {
                    ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newUri(act.getContentResolver(), "Screenshot", ScreenshotProvider.URI));
                    }
                }
                act.offeredClipImage = png;
                act.offeredClipName = "screenshot.png";
                if (act.conversations != null) act.conversations.refreshAttachRow();
                act.snackbar(onClipboard ? "Screenshot copied" : "Screenshot ready in the chat", false);
            });
        }, "screenshot").start();
    }

    /**
     * Dims the screen; a drag clears the rectangle to keep, letting go takes it. While a second
     * finger is down the rectangle moves instead of growing (either finger moves it); lifting the
     * second finger goes back to resizing from where the first one now is.
     */
    private final class Overlay extends View {
        private final Paint dim = new Paint();
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float x0, y0, x1, y1;
        private boolean dragging;
        /** The finger that resizes, and where the dragged corner sits relative to it. */
        private int sizer = -1;
        private float offX, offY;
        /** Last position of every finger, for the move deltas. */
        private final android.util.SparseArray<float[]> last = new android.util.SparseArray<>();

        Overlay(Context c) {
            super(c);
            dim.setColor(0x88000000); // theme-ok: screenshot scrim, not chrome
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(act.dp(2));
            edge.setColor(Color.WHITE); // theme-ok: drawn on the scrim
            hint.setColor(Color.WHITE); // theme-ok: drawn on the scrim
            hint.setTextAlign(Paint.Align.CENTER);
            hint.setTextSize(act.dp(16));
            setElevation(act.dp(200));
        }

        private RectF rect() {
            return new RectF(Math.min(x0, x1), Math.min(y0, y1), Math.max(x0, x1), Math.max(y0, y1));
        }

        @Override
        protected void onDraw(Canvas c) {
            if (!dragging) {
                c.drawRect(0, 0, getWidth(), getHeight(), dim);
                c.drawText("Drag to take a screenshot", getWidth() / 2f, getHeight() / 2f, hint);
                return;
            }
            RectF r = rect();
            c.save();
            c.clipOutRect(r);
            c.drawRect(0, 0, getWidth(), getHeight(), dim);
            c.restore();
            c.drawRoundRect(r, act.dp(4), act.dp(4), edge);
        }

        private void remember(MotionEvent e) {
            last.clear();
            for (int i = 0; i < e.getPointerCount(); i++) {
                last.put(e.getPointerId(i), new float[]{e.getX(i), e.getY(i)});
            }
        }

        /** Makes the finger at {@code index} the one that resizes, from the corner's current spot. */
        private void takeSizer(MotionEvent e, int index) {
            sizer = e.getPointerId(index);
            offX = x1 - e.getX(index);
            offY = y1 - e.getY(index);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    x0 = x1 = e.getX();
                    y0 = y1 = e.getY();
                    dragging = true;
                    takeSizer(e, 0);
                    remember(e);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    remember(e);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (e.getPointerCount() >= 2) {
                        // Move: follow whichever finger moved most, so a still finger doesn't
                        // halve the motion and two fingers moving together don't double it.
                        float dx = 0, dy = 0, best = -1;
                        for (int i = 0; i < e.getPointerCount(); i++) {
                            float[] p = last.get(e.getPointerId(i));
                            if (p == null) continue;
                            float ddx = e.getX(i) - p[0], ddy = e.getY(i) - p[1];
                            float m = ddx * ddx + ddy * ddy;
                            if (m > best) { best = m; dx = ddx; dy = ddy; }
                        }
                        RectF r = rect();
                        dx = Math.max(-r.left, Math.min(getWidth() - r.right, dx));
                        dy = Math.max(-r.top, Math.min(getHeight() - r.bottom, dy));
                        x0 += dx; x1 += dx; y0 += dy; y1 += dy;
                    } else {
                        int i = Math.max(0, e.findPointerIndex(sizer));
                        x1 = e.getX(i) + offX;
                        y1 = e.getY(i) + offY;
                    }
                    remember(e);
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    int gone = e.getActionIndex();
                    // The finger that stays resizes again, from where the corner is now.
                    for (int i = 0; i < e.getPointerCount(); i++) {
                        if (i != gone) { takeSizer(e, i); break; }
                    }
                    remember(e);
                    last.remove(e.getPointerId(gone));
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    if (e.getPointerId(0) == sizer) {
                        x1 = e.getX() + offX;
                        y1 = e.getY() + offY;
                    }
                    RectF r = rect();
                    int[] loc = new int[2];
                    getLocationInWindow(loc);
                    Rect area = new Rect(Math.round(r.left) + loc[0], Math.round(r.top) + loc[1],
                            Math.round(r.right) + loc[0], Math.round(r.bottom) + loc[1]);
                    boolean big = area.width() >= act.dp(24) && area.height() >= act.dp(24);
                    finish(big ? area : null);
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    finish(null);
                    return true;
                default:
                    return true;
            }
        }
    }
}
