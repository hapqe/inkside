package me.hapke.inkside;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * The professor of Professor mode: a small (lowercase) φ, written by hand in one stroke the
 * way φ is written in maths: the bowl begins open at its upper left, goes round, and runs from
 * its top down into the long stem below it (no capital Φ: the stem hardly rises above the
 * bowl). Two eyes in the bowl and nothing else on it. The bottom of the stem is its pen tip:
 * the spot it writes at or shows. It leans like a pen in a hand.
 * <p>
 * Everything it does is animated, and it moves smoothly from one state to the next:
 * <ul>
 * <li>{@link #IDLE}: breathes, sways a little, blinks now and then;</li>
 * <li>{@link #LISTENING} (the user asks): stands up straighter, bounces with the voice, sound
 * waves at its side;</li>
 * <li>{@link #THINKING} (the answer is on its way): rocks, looks up and around, thought bubbles
 * rise one after the other;</li>
 * <li>{@link #WRITING}: wiggles like a pen at work, eyes on the tip;</li>
 * <li>{@link #POINTING}: nods at what it shows;</li>
 * <li>{@link #ERASING}: turns upside down and scrubs with the top of its stem;</li>
 * <li>{@link #SPEAKING}: bobs along with its words.</li>
 * </ul>
 * What the user just did shows on it at once ({@link #react}): it hops, and a small badge
 * (pause, go on, microphone, keyboard, send, discard) pops up beside it and fades; while it
 * is paused a small pause badge stays ({@link #pausedMark}).
 * <p>
 * Its eyes follow the pen when the user hovers it over the page ({@code lookX, lookY}), and
 * close while the pen hovers over the professor itself ({@link #hovered}): it can be tapped
 * there. Drawn in the theme's colours with an edge (and the sketch look) that keeps it apart
 * from the page.
 */
final class ProfessorFigure {
    static final int IDLE = 0, LISTENING = 1, THINKING = 2, WRITING = 3, POINTING = 4, ERASING = 5, SPEAKING = 6;

    /** How long one frame of the idle animation may wait (it is calm); the others want every frame. */
    static long frameMs(int state) {
        return state == IDLE ? 50 : 16;
    }

    /** What the user just did, shown at once by {@link #react}. */
    static final int REACT_NOTICE = 0, REACT_PAUSE = 1, REACT_RESUME = 2, REACT_LISTEN = 3,
            REACT_SEND = 4, REACT_DISCARD = 5, REACT_TYPE = 6;
    /** How long a reaction plays: the hop, and the badge until it has faded. */
    private static final long HOP_MS = 520L, BADGE_MS = 1150L;

    /** On the page it is drawn this much smaller than its shapes below (a small φ). */
    private static final float SIZE = 0.78f;

    // Shapes, in dp, with the pen tip at (0, 0) and the stem going up (negative y). The bowl
    // sits at the top; the stem below it is long (a descender), above it there is next to none.
    private static final float STEM_TOP = -57f;
    private static final float LOOP_Y = -44.2f, LOOP_RX = 14.6f, LOOP_RY = 12.4f;
    private static final float EYE_X = 6.1f, EYE_Y = -44.5f, EYE_R = 3.9f;
    private static final float LEAN = 22f;

    /** The pen is hovering over the professor: its eyes close (set before {@link #drawAt}). */
    boolean hovered;
    /** Paused by the user: a small pause badge stays beside it (set before {@link #drawAt}). */
    boolean pausedMark;

    private int reactKind = -1;
    private long reactAt;
    private float markShown;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF oval = new RectF();
    private final RectF loop = new RectF();

    private int cBody, cFace, cEye, cPupil, cLid, cEdge, cBadge, cBadgeFg;
    private float edgeW;

    // The animation's state, eased towards each state's targets frame by frame.
    private long last;
    private float tilt = LEAN, flip, scale = 1f, pupX, pupY = 0.6f, lean, shut;
    private boolean started;

    // Where it was last drawn (screen): its tip, the top of its stem, the loop's middle.
    private float tipX = Float.NaN, tipY, topX, topY, headX, headY, unit;

    /**
     * Something the user did, shown on the professor at once: a hop, and for all but
     * {@link #REACT_NOTICE} a badge with its sign that pops up beside it and fades.
     */
    void react(int kind, long now) {
        reactKind = kind;
        reactAt = now;
    }

    /** A reaction is still playing (it wants every frame). */
    boolean reacting(long now) {
        return reactKind >= 0 && now - reactAt < BADGE_MS;
    }

    /**
     * Draws the professor with its tip (or, erasing, the top of its stem) at screen point
     * ({@code x}, {@code y}). {@code d}: display density. {@code lookX/lookY}: where it looks
     * (screen; NaN: where its state says). {@code level}: the user's voice, 0…1, while
     * listening. {@code mirror}: leaning left (near the right edge).
     */
    void drawAt(Canvas canvas, float x, float y, float d, ThemeConfig.AppTheme t, long now, int state,
                float lookX, float lookY, float level, boolean mirror) {
        float d0 = d;
        d *= SIZE;
        colours(t, d, true);
        float dt = !started || last == 0 ? 16f : Math.max(1f, Math.min(80f, now - last));
        started = true;
        last = now;
        float s = (float) now;
        float side = mirror ? -1f : 1f;

        // ---- targets for this state ----
        float tTilt = LEAN, tFlip = 0f, tScale = 1f, tLean = 0f;
        float tPupX = 0f, tPupY = 0.55f;
        switch (state) {
            case LISTENING:
                tTilt = LEAN - 12f + 4f * level * (float) Math.sin(s / 95.0);
                tScale = 1.02f + 0.09f * level;
                tPupX = 0f;
                tPupY = 0f;
                break;
            case THINKING:
                tTilt = LEAN + 8f * (float) Math.sin(s / 620.0);
                tPupX = 0.75f * (float) Math.cos(s / 520.0);
                tPupY = -0.7f + 0.2f * (float) Math.sin(s / 520.0);
                break;
            case WRITING:
                tTilt = LEAN + 4.5f * (float) Math.sin(s / 70.0) + 2f * (float) Math.sin(s / 190.0);
                tPupX = -0.25f;
                tPupY = 0.95f;
                break;
            case POINTING:
                tTilt = LEAN - 4f + 7f * (float) Math.max(0.0, Math.sin(s / 140.0));
                tPupX = -0.2f;
                tPupY = 1f;
                break;
            case ERASING:
                tFlip = 1f;
                tTilt = LEAN + 14f * (float) Math.sin(s / 55.0);
                tPupX = 0f;
                tPupY = -1f;
                break;
            case SPEAKING:
                tTilt = LEAN + 3.5f * (float) Math.sin(s / 260.0);
                tScale = 1f + 0.025f * (float) Math.abs(Math.sin(s / 170.0));
                tLean = 1.5f * (float) Math.sin(s / 340.0);
                break;
            default: // IDLE
                tTilt = LEAN + 2.5f * (float) Math.sin(s / 900.0);
                tScale = 1f + 0.018f * (float) Math.sin(s / 700.0);
                break;
        }
        // Moves that follow the beat (wiggle, scrub, nod) are taken as they are; the rest eases.
        boolean beat = state == WRITING || state == ERASING || state == POINTING || state == LISTENING;
        float k = 1f - (float) Math.exp(-dt / (beat ? 45f : 140f));
        tilt += (tTilt - tilt) * k;
        float kf = 1f - (float) Math.exp(-dt / 110f);
        flip += (tFlip - flip) * kf;
        if (Math.abs(flip - tFlip) < 0.002f) flip = tFlip;
        scale += (tScale - scale) * k;
        lean += (tLean - lean) * k;
        // The eyes close under the hovering pen, and open again when it leaves.
        float ks = 1f - (float) Math.exp(-dt / 60f);
        shut += ((hovered ? 1f : 0f) - shut) * ks;
        if (Math.abs(shut - (hovered ? 1f : 0f)) < 0.01f) shut = hovered ? 1f : 0f;

        float fs = flip * flip * (3f - 2f * flip);
        float angle = side * tilt + 180f * fs;
        float anchorY = STEM_TOP * fs * d;

        double a = Math.toRadians(angle);
        float cos = (float) Math.cos(a), sin = (float) Math.sin(a);
        // Eyes: towards where the pen hovers, else where the state looks.
        if (!Float.isNaN(lookX) && !Float.isNaN(lookY) && !hovered) {
            // The eyes' middle on screen, then the direction to the target in the figure's frame.
            float ly = EYE_Y * d * scale - anchorY;
            float ex = x - ly * sin;
            float ey = y + ly * cos;
            float vx = lookX - ex, vy = lookY - ey;
            float len = (float) Math.hypot(vx, vy);
            if (len > 1f) {
                float rx = (vx * cos + vy * sin) / len;
                float ry = (-vx * sin + vy * cos) / len;
                float near = Math.min(1f, len / (40f * d));
                tPupX = rx * near * side;
                tPupY = ry * near;
            }
        }
        float kp = 1f - (float) Math.exp(-dt / 70f);
        pupX += (tPupX - pupX) * kp;
        pupY += (tPupY - pupY) * kp;

        float open = blink(now, state == THINKING ? 2900 : 3700);
        if (state == ERASING || state == WRITING) open = Math.max(open, 0.75f);

        // Where it stands, for taps and the hovering pen.
        tipX = x - (-anchorY) * sin;
        tipY = y + (-anchorY) * cos;
        topX = x - (STEM_TOP * d - anchorY) * sin;
        topY = y + (STEM_TOP * d - anchorY) * cos;
        headX = x - (LOOP_Y * d - anchorY) * sin;
        headY = y + (LOOP_Y * d - anchorY) * cos;
        unit = d0;

        // A reaction: it hops (up and a little bigger), at once, then settles.
        float hop = 0f, pop = 1f;
        long ra = reactKind >= 0 ? now - reactAt : Long.MAX_VALUE;
        if (ra < HOP_MS) {
            float p = ra / (float) HOP_MS;
            float b = (float) Math.sin(Math.PI * Math.min(1f, ra / 300f)) * (1f - p * 0.6f);
            if (ra > 300) b = -0.18f * (float) Math.sin(Math.PI * (ra - 300) / (HOP_MS - 300f)) * (1f - p);
            hop = -7f * d * Math.max(0f, b);
            pop = 1f + 0.2f * b;
        }

        canvas.save();
        canvas.translate(x, y + hop);
        canvas.rotate(angle);
        canvas.translate(0, -anchorY);
        if (mirror) canvas.scale(-1f, 1f);
        canvas.scale(scale * pop, scale * pop, 0, LOOP_Y * d);
        canvas.translate(lean * d, 0);
        body(canvas, d, open, shut, pupX, pupY);
        canvas.restore();

        // Around it, upright: thought bubbles, sound waves.
        float hx = x + side * (float) Math.sin(Math.toRadians(tilt)) * -LOOP_Y * d;
        float hy = y + (float) Math.cos(Math.toRadians(tilt)) * LOOP_Y * d;
        if (state == THINKING && fs < 0.5f) thoughts(canvas, hx, hy, d, now, side);
        if (state == LISTENING) waves(canvas, hx, hy + hop, d, now, level, side);

        // The badge of the reaction; while paused, a small pause badge that stays.
        float bx = hx + side * 22f * d, by = hy + hop - 24f * d;
        boolean badge = reactKind >= 0 && reactKind != REACT_NOTICE && ra < BADGE_MS;
        float km = 1f - (float) Math.exp(-dt / 120f);
        markShown += ((pausedMark && !badge ? 1f : 0f) - markShown) * km;
        if (badge) {
            float t1 = ra / 1000f;
            // In with a little overshoot, up a bit while it fades.
            float in = Math.min(1f, ra / 260f);
            float grow = in >= 1f ? 1f : 1f + 2.70158f * (float) Math.pow(in - 1f, 3) + 1.70158f * (float) Math.pow(in - 1f, 2);
            float fade = ra < 700 ? 1f : Math.max(0f, 1f - (ra - 700) / (float) (BADGE_MS - 700));
            badge(canvas, bx, by - 10f * d * t1, 9.5f * d * grow, fade, reactKind, d);
        } else if (markShown > 0.02f) {
            float bob = 1.2f * d * (float) Math.sin(now / 520.0);
            badge(canvas, bx, by + bob, 7.5f * d * (0.6f + 0.4f * markShown), markShown * 0.92f, REACT_PAUSE, d);
        }
    }

    /** A round badge with the sign of {@code kind} in it, at ({@code x}, {@code y}), radius {@code r}. */
    private void badge(Canvas c, float x, float y, float r, float alpha, int kind, float d) {
        if (r <= 0.5f || alpha <= 0.01f) return;
        int a = Math.round(255 * Math.max(0f, Math.min(1f, alpha)));
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(cEdge);
        fill.setAlpha(a);
        c.drawCircle(x, y, r + 1.6f * d, fill);
        fill.setColor(cBadge);
        fill.setAlpha(a);
        c.drawCircle(x, y, r, fill);
        float u = r / 9.5f;
        fill.setColor(cBadgeFg);
        fill.setAlpha(a);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        line.setColor(cBadgeFg);
        line.setAlpha(a);
        line.setStrokeWidth(1.6f * u);
        switch (kind) {
            case REACT_PAUSE:
                oval.set(x - 3.6f * u, y - 4f * u, x - 1.2f * u, y + 4f * u);
                c.drawRoundRect(oval, 1f * u, 1f * u, fill);
                oval.set(x + 1.2f * u, y - 4f * u, x + 3.6f * u, y + 4f * u);
                c.drawRoundRect(oval, 1f * u, 1f * u, fill);
                break;
            case REACT_RESUME:
                path.rewind();
                path.moveTo(x - 2.6f * u, y - 4.4f * u);
                path.lineTo(x + 4.4f * u, y);
                path.lineTo(x - 2.6f * u, y + 4.4f * u);
                path.close();
                c.drawPath(path, fill);
                break;
            case REACT_LISTEN:
                oval.set(x - 2.2f * u, y - 5.4f * u, x + 2.2f * u, y + 1.2f * u);
                c.drawRoundRect(oval, 2.2f * u, 2.2f * u, fill);
                oval.set(x - 4f * u, y - 3.6f * u, x + 4f * u, y + 3.4f * u);
                c.drawArc(oval, 10f, 160f, false, line);
                c.drawLine(x, y + 3.4f * u, x, y + 5.4f * u, line);
                break;
            case REACT_SEND:
                c.drawLine(x, y + 4.6f * u, x, y - 4.2f * u, line);
                path.rewind();
                path.moveTo(x - 3.6f * u, y - 0.8f * u);
                path.lineTo(x, y - 4.4f * u);
                path.lineTo(x + 3.6f * u, y - 0.8f * u);
                c.drawPath(path, line);
                break;
            case REACT_DISCARD:
                c.drawLine(x - 3.4f * u, y - 3.4f * u, x + 3.4f * u, y + 3.4f * u, line);
                c.drawLine(x + 3.4f * u, y - 3.4f * u, x - 3.4f * u, y + 3.4f * u, line);
                break;
            case REACT_TYPE:
                line.setStrokeWidth(1.3f * u);
                oval.set(x - 5.2f * u, y - 3.6f * u, x + 5.2f * u, y + 3.6f * u);
                c.drawRoundRect(oval, 1.2f * u, 1.2f * u, line);
                for (int i = -1; i <= 1; i++) c.drawCircle(x + i * 2.6f * u, y - 1.2f * u, 0.75f * u, fill);
                c.drawLine(x - 2.2f * u, y + 1.6f * u, x + 2.2f * u, y + 1.6f * u, line);
                break;
            default:
                break;
        }
        fill.setAlpha(255);
        line.setAlpha(255);
    }

    /**
     * True when screen point ({@code px}, {@code py}) is on the professor as last drawn: its
     * loop or its stem, with room around them for a finger.
     */
    boolean contains(float px, float py) {
        if (Float.isNaN(tipX)) return false;
        float headR = (LOOP_RX * SIZE + 12f) * unit;
        if (Math.hypot(px - headX, py - headY) <= headR) return true;
        // Near the stem (tip to top).
        float vx = topX - tipX, vy = topY - tipY;
        float len2 = vx * vx + vy * vy;
        float u = len2 <= 0f ? 0f : Math.max(0f, Math.min(1f, ((px - tipX) * vx + (py - tipY) * vy) / len2));
        float cx = tipX + u * vx, cy = tipY + u * vy;
        return Math.hypot(px - cx, py - cy) <= 16f * unit;
    }

    /** The middle of the professor on screen (where its menu opens), or null before it was drawn. */
    float[] center() {
        if (Float.isNaN(tipX)) return null;
        return new float[]{headX, headY};
    }

    /** Forgets where it was drawn (it is not on screen). */
    void hidden() {
        tipX = Float.NaN;
        hovered = false;
    }

    /** The φ itself, in its own frame (tip at 0,0). */
    private void body(Canvas c, float d, float open, float shutness, float px, float py) {
        float w = 3.4f * d;
        phiPath(d);
        // Edge first (under everything), then the face, then the ink.
        edge.setStrokeWidth(w + edgeW);
        c.drawPath(path, edge);

        loop.set(-LOOP_RX * d, (LOOP_Y - LOOP_RY) * d, LOOP_RX * d, (LOOP_Y + LOOP_RY) * d);
        fill.setColor((cFace & 0x00FFFFFF) | 0x66000000);
        c.drawOval(loop, fill);

        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        line.setColor(cBody);
        line.setStrokeWidth(w);
        c.drawPath(path, line);

        // The eyes: open (a pupil that looks around, a blink now and then) or closed (a soft arc).
        float o = Math.min(open, 1f - shutness);
        for (int sgn = -1; sgn <= 1; sgn += 2) {
            float lx = sgn * EYE_X * d, ly = EYE_Y * d, r = EYE_R * d;
            if (o > 0.2f) {
                fill.setColor(cEye);
                oval.set(lx - r, ly - r * o, lx + r, ly + r * o);
                c.drawOval(oval, fill);
                fill.setColor(cPupil);
                float pr = 1.9f * d;
                float ox = px * 1.5f * d, oy = py * 1.4f * d * o;
                oval.set(lx + ox - pr, ly + oy - pr * o, lx + ox + pr, ly + oy + pr * o);
                c.drawOval(oval, fill);
            } else {
                line.setColor(cLid);
                line.setStrokeWidth(1.5f * d);
                // Closed for the pen: a content curve; a blink: nearly flat.
                float sag = (shutness > 0.5f ? 2.2f : 0.6f) * d;
                path.rewind();
                path.moveTo(lx - 3.1f * d, ly - sag * 0.3f);
                path.quadTo(lx, ly + sag * 1.4f, lx + 3.1f * d, ly - sag * 0.3f);
                c.drawPath(path, line);
            }
        }
    }

    /**
     * The φ in one stroke, as it is written in maths: from the open upper left of the bowl
     * down and round its bottom, up its right side, over the top and from there down through
     * the bowl into the long stem, to the tip.
     */
    private void phiPath(float d) {
        path.rewind();
        path.moveTo(-10.5f * d, -53.5f * d);
        path.cubicTo(-16.5f * d, -48f * d, -15.5f * d, -36f * d, -7.5f * d, -32.6f * d);
        path.cubicTo(-1.5f * d, -30.4f * d, 9.5f * d, -31.3f * d, 13.6f * d, -38.5f * d);
        path.cubicTo(16.6f * d, -44.5f * d, 12.8f * d, -55.6f * d, 4.2f * d, -56.6f * d);
        path.cubicTo(-0.6f * d, -57.2f * d, -2.2f * d, -53.5f * d, -1.4f * d, -47.5f * d);
        path.cubicTo(-0.4f * d, -33f * d, 0.9f * d, -15f * d, 0f, 0f);
    }

    /** Thought bubbles rising one after another beside the head. */
    private void thoughts(Canvas c, float hx, float hy, float d, long now, float side) {
        float phase = (now % 1500L) / 1500f;
        for (int i = 0; i < 3; i++) {
            float appear = Math.max(0f, Math.min(1f, phase * 3f - i));
            if (appear <= 0f) continue;
            float bx = hx + side * (20f + 8f * i) * d;
            float by = hy - (20f + 10f * i) * d - 2f * d * (float) Math.sin(now / 300.0 + i);
            float r = (2.4f + 1.6f * i) * d * (0.6f + 0.4f * appear);
            fill.setColor(cEdge);
            fill.setAlpha(Math.round(255 * appear));
            c.drawCircle(bx, by, r + 1.6f * d, fill);
            fill.setColor(cBody);
            fill.setAlpha(Math.round(255 * appear));
            c.drawCircle(bx, by, r, fill);
            fill.setAlpha(255);
        }
    }

    /** Sound waves beside the head while the user speaks: as loud as the voice. */
    private void waves(Canvas c, float hx, float hy, float d, long now, float level, float side) {
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(2f * d);
        for (int i = 0; i < 2; i++) {
            float r = (22f + 7f * i) * d + 2f * d * (float) Math.sin(now / 160.0 + i);
            float a = Math.max(0.15f, Math.min(1f, level * 1.6f)) * (i == 0 ? 1f : 0.6f);
            line.setColor((cBody & 0x00FFFFFF) | (Math.round(220 * a) << 24));
            oval.set(hx - r, hy - r, hx + r, hy + r);
            float start = side > 0 ? -35f : 145f;
            c.drawArc(oval, start, 70f, false, line);
        }
    }

    /** Eyes closed for a moment every {@code period} ms: 1 open … 0 shut. */
    private static float blink(long now, long period) {
        long ph = now % period;
        if (ph > 200) return 1f;
        return Math.abs(ph - 100) / 100f;
    }

    private void colours(ThemeConfig.AppTheme t, float d, boolean shadow) {
        cBody = t.primary;
        cFace = t.primaryContainer;
        // Eyes are light with dark pupils in every theme.
        cEye = t.light ? t.surface : t.onSurface;
        cPupil = t.light ? t.onSurface : t.surface;
        // Closed eyes are lines on the face: in the text colour, seen on light and dark.
        cLid = t.onSurface;
        cBadge = t.primaryContainer;
        cBadgeFg = t.onPrimaryContainer;
        cEdge = SketchStyle.on ? t.onSurface : t.surface;
        edgeW = (shadow ? 4.5f : 2.5f) * d;
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeJoin(Paint.Join.ROUND);
        edge.setStrokeCap(Paint.Cap.ROUND);
        edge.setColor(cEdge);
        if (shadow && !SketchStyle.on) edge.setShadowLayer(4f * d, 0, 1.5f * d, (t.onSurface & 0x00FFFFFF) | 0x66000000);
        else edge.clearShadowLayer();
        fill.setStyle(Paint.Style.FILL);
    }

    /** For menus: the professor upright and resting, fitted into {@code b}. */
    void drawIcon(Canvas canvas, Rect b, ThemeConfig.AppTheme t) {
        float h = -STEM_TOP + 2f;
        float d = Math.min(b.height() / h, b.width() / (2f * LOOP_RX + 6f));
        colours(t, d, false);
        canvas.save();
        canvas.translate(b.exactCenterX(), b.exactCenterY() + (-STEM_TOP / 2f) * d);
        body(canvas, d, 1f, 0f, 0f, 0.2f);
        canvas.restore();
    }

    /** The professor as a Drawable, for menu rows. */
    static final class Icon extends Drawable {
        private final ProfessorFigure fig = new ProfessorFigure();

        @Override
        public void draw(Canvas canvas) {
            fig.drawIcon(canvas, getBounds(), ThemeConfig.current());
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(ColorFilter cf) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return -1; }
        @Override public int getIntrinsicHeight() { return -1; }
    }
}
