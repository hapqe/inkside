package me.hapke.inkside;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns a {@link ProfessorCommand} into what the professor's pen draws: strokes on the board
 * (board units, y down), in the order they are drawn, each with the speed the pen moves along
 * it. Writing goes at a calm handwriting pace that grows with the letter size; lines and
 * shapes a little faster, never in a flash.
 * <p>
 * Plain Java (no Android), unit-tested: see ProfessorScriptTest.
 */
final class ProfessorPen {
    /** Writing speed: this many letter heights per second along the stroke. */
    static final float WRITE_SPEED = 8.5f;
    /** Lines and shapes: board units per second (the board is 1000 wide). */
    static final float SHAPE_SPEED = 500f;
    /** Thinnest line, in board units. */
    static final float MIN_WIDTH = 1.7f;

    /** What one command draws. */
    static final class Drawing {
        final String word;
        final String id;
        final String color;
        /** Strokes as x0, y0, x1, y1, … in board units. */
        final List<float[]> strokes = new ArrayList<>();
        /** Pen speed for each stroke, board units per second. */
        final List<Float> speeds = new ArrayList<>();
        /** Line thickness in board units. */
        float penWidth;
        /** Writing: the letter size used (smaller than asked when it did not fit). */
        float size;
        /** Bounds: left, top, right, bottom (board units). */
        final float[] bounds = {Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};

        Drawing(String word, String id, String color) {
            this.word = word;
            this.id = id;
            this.color = color;
        }

        void add(float[] s, float speed) {
            if (s == null || s.length < 2) return;
            strokes.add(s);
            speeds.add(speed);
            for (int i = 0; i + 1 < s.length; i += 2) {
                bounds[0] = Math.min(bounds[0], s[i]);
                bounds[1] = Math.min(bounds[1], s[i + 1]);
                bounds[2] = Math.max(bounds[2], s[i]);
                bounds[3] = Math.max(bounds[3], s[i + 1]);
            }
        }

        boolean isEmpty() {
            return strokes.isEmpty();
        }

        /** Seconds the pen takes for all of it, not counting the lifts between strokes. */
        float seconds() {
            float t = 0;
            for (int i = 0; i < strokes.size(); i++) t += length(strokes.get(i)) / speeds.get(i);
            return t;
        }
    }

    private ProfessorPen() {
    }

    static float length(float[] s) {
        float len = 0;
        for (int i = 2; i + 1 < s.length; i += 2) {
            float dx = s[i] - s[i - 2], dy = s[i + 1] - s[i - 1];
            len += (float) Math.sqrt(dx * dx + dy * dy);
        }
        return len;
    }

    /**
     * The strokes of a drawing command; null for those that draw nothing (point, erase,
     * newboard). {@code seed} varies the handwriting.
     */
    static Drawing draw(ProfessorCommand c, HandFont font, long seed) {
        return draw(c, font, seed, Float.NaN);
    }

    /**
     * As above, with the board's right edge: writing that would run past it is wrapped at word
     * ends (text) or made smaller (a formula, a single long word), down to 60 % of its size.
     */
    static Drawing draw(ProfessorCommand c, HandFont font, long seed, float right) {
        java.util.Random rng = new java.util.Random(seed);
        Drawing d = new Drawing(c.word, c.id, c.color);
        float lineW = Math.max(MIN_WIDTH, 2.4f * c.width);
        d.penWidth = lineW;
        float[] n = c.nums;
        switch (c.word) {
            case "write":
            case "math": {
                boolean math = c.word.equals("math");
                TexInk.Box box = math ? new TexInk(font, seed).math(c.text) : new TexInk(font, seed).text(c.text);
                float s = c.size;
                float room = Float.isNaN(right) ? Float.MAX_VALUE : right - 8f - n[0];
                if (box.w * s > room && room > s) {
                    if (!math) {
                        String wrapped = wrap(c.text, font, seed, room / s);
                        if (wrapped != null) box = new TexInk(font, seed).text(wrapped);
                    }
                    if (box.w * s > room) s = Math.max(c.size * 0.6f, room / box.w);
                }
                float speed = WRITE_SPEED * s;
                for (float[] st : box.strokesTopDown()) {
                    float[] t = new float[st.length];
                    for (int i = 0; i + 1 < st.length; i += 2) {
                        t[i] = n[0] + st[i] * s;
                        t[i + 1] = n[1] + st[i + 1] * s;
                    }
                    // A dot (one point) gets a tiny length, so it shows.
                    if (t.length == 2) t = new float[]{t[0], t[1], t[0] + 0.01f * s, t[1] + 0.02f * s};
                    d.add(t, speed);
                }
                d.penWidth = Math.max(MIN_WIDTH, s * 0.085f * c.width);
                d.size = s;
                return d;
            }
            case "line":
                d.add(handLine(n[0], n[1], n[2], n[3], rng), SHAPE_SPEED);
                return d;
            case "arrow": {
                d.add(handLine(n[0], n[1], n[2], n[3], rng), SHAPE_SPEED);
                float dx = n[2] - n[0], dy = n[3] - n[1];
                float len = (float) Math.sqrt(dx * dx + dy * dy);
                if (len > 1e-3f) {
                    float head = Math.max(12f, Math.min(34f, len * 0.12f)) * (0.85f + 0.3f * c.width / 2f);
                    float ux = dx / len, uy = dy / len;
                    float ang = 0.45f;
                    float cos = (float) Math.cos(ang), sin = (float) Math.sin(ang);
                    float lx = -(ux * cos - uy * sin) * head, ly = -(ux * sin + uy * cos) * head;
                    float rx = -(ux * cos + uy * sin) * head, ry = -(-ux * sin + uy * cos) * head;
                    d.add(sharp(new float[]{n[2] + lx, n[3] + ly, n[2], n[3], n[2] + rx, n[3] + ry}, lineW),
                            SHAPE_SPEED * 0.7f);
                }
                return d;
            }
            case "circle":
                d.add(ellipse(n[0], n[1], n[2], n[2], rng), SHAPE_SPEED);
                return d;
            case "ellipse":
                d.add(ellipse(n[0], n[1], Math.abs(n[2]), Math.abs(n[3]), rng), SHAPE_SPEED);
                return d;
            case "rect": {
                float x = Math.min(n[0], n[0] + n[2]), y = Math.min(n[1], n[1] + n[3]);
                float w = Math.abs(n[2]), h = Math.abs(n[3]);
                d.add(sharp(new float[]{x, y, x + w, y + jitter(rng, 1.5f), x + w + jitter(rng, 1.5f), y + h,
                        x, y + h + jitter(rng, 1.5f), x + jitter(rng, 1f), y}, lineW), SHAPE_SPEED);
                return d;
            }
            case "arc": {
                float from = n[3], to = n[4];
                if (Math.abs(to - from) > 720) to = from + Math.signum(to - from) * 720;
                int steps = Math.max(6, (int) (Math.abs(to - from) / 5f));
                float[] p = new float[(steps + 1) * 2];
                for (int i = 0; i <= steps; i++) {
                    double a = Math.toRadians(from + (to - from) * i / steps);
                    p[2 * i] = n[0] + n[2] * (float) Math.cos(a);
                    p[2 * i + 1] = n[1] - n[2] * (float) Math.sin(a);
                }
                d.add(p, SHAPE_SPEED);
                return d;
            }
            case "curve":
                d.add(catmullRom(n, 10), SHAPE_SPEED);
                return d;
            case "poly":
                d.add(sharp(n, lineW), SHAPE_SPEED);
                return d;
            case "dot": {
                float r = Math.max(2.2f, 2.2f * c.width);
                d.add(ellipse(n[0], n[1], r, r, rng), SHAPE_SPEED * 0.3f);
                d.penWidth = r * 1.2f;
                return d;
            }
            default:
                return null;
        }
    }

    /**
     * {@code text} with line breaks ("\\\\") between words so each line is at most {@code width}
     * letter heights wide; null when a break would not help (one word, or maths only).
     */
    static String wrap(String text, HandFont font, long seed, float width) {
        String[] words = text.trim().split(" +");
        if (words.length < 2 || text.contains("\\\\") || text.indexOf('\n') >= 0) return null;
        StringBuilder out = new StringBuilder();
        StringBuilder line = new StringBuilder();
        int lines = 0;
        for (String w : words) {
            String tryLine = line.length() == 0 ? w : line + " " + w;
            // A word inside $…$ is not split from its maths (the line is measured whole).
            if (line.length() > 0 && dollars(tryLine) % 2 == 0
                    && new TexInk(font, seed).text(tryLine).w > width) {
                if (out.length() > 0) out.append(" \\\\ ");
                out.append(line);
                lines++;
                line.setLength(0);
                line.append(w);
            } else {
                line.setLength(0);
                line.append(tryLine);
            }
        }
        if (lines == 0) return null;
        if (out.length() > 0) out.append(" \\\\ ");
        out.append(line);
        return out.toString();
    }

    private static int dollars(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '$') i++;
            else if (s.charAt(i) == '$') n++;
        }
        return n;
    }

    private static float jitter(java.util.Random rng, float amount) {
        return (rng.nextFloat() - 0.5f) * 2f * amount;
    }

    /**
     * A polyline with straight segments and sharp corners, as ink keeps it. Ink is drawn as a
     * smoothed curve through the midpoints between samples, so a corner with only far-away
     * neighbours (a rect of five points) comes out as a round blob. Here each segment gets a
     * sample at least every pen width, and one just before and after each corner, close
     * enough that ink thinning keeps them ({@link InkThinning}'s corner neighbours).
     */
    static float[] sharp(float[] p, float penWidth) {
        int m = p.length / 2;
        if (m < 2) return p.clone();
        float step = Math.max(0.5f, penWidth);
        float near = Math.max(0.05f, 0.08f * penWidth);
        float[] out = new float[16];
        int k = 0;
        out[k++] = p[0];
        out[k++] = p[1];
        for (int i = 1; i < m; i++) {
            float ax = p[2 * i - 2], ay = p[2 * i - 1], bx = p[2 * i], by = p[2 * i + 1];
            float dx = bx - ax, dy = by - ay;
            float len = (float) Math.sqrt(dx * dx + dy * dy);
            if (len < 1e-4f) continue;
            int parts = Math.max(1, (int) Math.ceil(len / step));
            if (out.length < k + 2 * (parts + 3)) out = java.util.Arrays.copyOf(out, 2 * (out.length + 2 * (parts + 3)));
            float nearT = near / len;
            if (nearT < 0.25f) {
                out[k++] = ax + dx * nearT;
                out[k++] = ay + dy * nearT;
            }
            for (int j = 1; j < parts; j++) {
                float t = j / (float) parts;
                if (nearT < 0.25f && (t <= nearT || t >= 1f - nearT)) continue;
                out[k++] = ax + dx * t;
                out[k++] = ay + dy * t;
            }
            if (nearT < 0.25f) {
                out[k++] = bx - dx * nearT;
                out[k++] = by - dy * nearT;
            }
            out[k++] = bx;
            out[k++] = by;
        }
        return java.util.Arrays.copyOf(out, k);
    }

    /** A straight line as a hand draws it: very slightly bowed. */
    private static float[] handLine(float x0, float y0, float x1, float y1, java.util.Random rng) {
        float dx = x1 - x0, dy = y1 - y0;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        int steps = Math.max(2, Math.min(24, (int) (len / 25f)));
        float bow = jitter(rng, 1f) * Math.min(4f, len * 0.012f);
        float nx = len > 0 ? -dy / len : 0, ny = len > 0 ? dx / len : 0;
        float[] p = new float[(steps + 1) * 2];
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            float b = bow * (float) Math.sin(Math.PI * t);
            p[2 * i] = x0 + dx * t + nx * b;
            p[2 * i + 1] = y0 + dy * t + ny * b;
        }
        return p;
    }

    /**
     * An ellipse as a hand draws one: starting up and a little left, going round
     * anticlockwise, closing with a small overlap.
     */
    private static float[] ellipse(float cx, float cy, float rx, float ry, java.util.Random rng) {
        int steps = Math.max(16, Math.min(96, (int) ((rx + ry) / 4f)));
        double start = Math.toRadians(100 + jitter(rng, 10));
        double sweep = Math.toRadians(368 + jitter(rng, 4));
        float wob = jitter(rng, 1f) * 0.02f;
        float[] p = new float[(steps + 1) * 2];
        for (int i = 0; i <= steps; i++) {
            double a = start + sweep * i / steps;
            float k = 1f + wob * (float) Math.sin(3 * a);
            p[2 * i] = cx + rx * k * (float) Math.cos(a);
            p[2 * i + 1] = cy - ry * k * (float) Math.sin(a);
        }
        return p;
    }

    /** A smooth curve through the points (Catmull-Rom), {@code per} samples per span. */
    static float[] catmullRom(float[] pts, int per) {
        int m = pts.length / 2;
        if (m < 3) return pts.clone();
        float[] out = new float[((m - 1) * per + 1) * 2];
        int k = 0;
        for (int i = 0; i < m - 1; i++) {
            int i0 = Math.max(0, i - 1), i2 = i + 1, i3 = Math.min(m - 1, i + 2);
            for (int j = 0; j < per; j++) {
                float t = j / (float) per;
                out[k++] = cr(pts[2 * i0], pts[2 * i], pts[2 * i2], pts[2 * i3], t);
                out[k++] = cr(pts[2 * i0 + 1], pts[2 * i + 1], pts[2 * i2 + 1], pts[2 * i3 + 1], t);
            }
        }
        out[k++] = pts[2 * (m - 1)];
        out[k] = pts[2 * (m - 1) + 1];
        return out;
    }

    private static float cr(float p0, float p1, float p2, float p3, float t) {
        float t2 = t * t, t3 = t2 * t;
        return 0.5f * ((2 * p1) + (-p0 + p2) * t + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t2 + (-p0 + 3 * p1 - 3 * p2 + p3) * t3);
    }
}
