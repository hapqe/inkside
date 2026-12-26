package me.hapke.inkside;

/**
 * Drops pen samples a finished stroke does not need (Ramer–Douglas–Peucker on position
 * and width). The pen reports a point every fraction of a pixel; most lie on the line
 * between their neighbours, and every one of them costs time in each redraw, in each
 * save and in memory. A point stays when leaving it out would move the line by more
 * than {@link #EPS}, change the width by more than {@link #WIDTH_TOL}, or leave a gap
 * longer than {@link #MAX_GAP_WIDTHS} pen widths (the eraser and the lasso test
 * samples, so they must stay close together).
 *
 * <p>The curve is drawn through the midpoints between samples, so at a sharp turn it
 * cuts the corner by more the farther away the neighbouring samples are. Each sharp
 * kept corner therefore keeps its near neighbours too. Measured on a page of 9,700 real
 * strokes: 57% of samples kept, drawn curve moved by at most 0.06 units (p99 0.05).
 */
final class InkThinning {
    /** Largest sideways error, in world units (a page is about 800 wide). */
    static final float EPS = 0.04f;
    /** Largest width error, as a fraction of the width there. */
    static final float WIDTH_TOL = 0.08f;
    /** Longest gap left between kept samples, in pen widths. */
    static final float MAX_GAP_WIDTHS = 1.5f;
    /** A kept sample turning the line by more than this is a corner. */
    private static final double CORNER_COS = Math.cos(Math.toRadians(30));
    /** Around a corner, the samples within this many pen widths stay. */
    private static final float CORNER_KEEP_WIDTHS = 0.15f;

    private InkThinning() {}

    /**
     * Which of the samples to keep. {@code xs}, {@code ys} and {@code ws} hold {@code n}
     * samples; the result is true for each one that stays. The ends always stay.
     */
    static boolean[] keep(float[] xs, float[] ys, float[] ws, int n) {
        boolean[] keep = new boolean[n];
        if (n <= 2) {
            java.util.Arrays.fill(keep, true);
            return keep;
        }
        keep[0] = true;
        keep[n - 1] = true;
        int[] stack = new int[2 * n];
        int top = 0;
        stack[top++] = 0;
        stack[top++] = n - 1;
        while (top > 0) {
            int b = stack[--top];
            int a = stack[--top];
            if (b - a < 2) continue;
            float ax = xs[a], ay = ys[a], aw = ws[a];
            float dx = xs[b] - ax, dy = ys[b] - ay, dw = ws[b] - aw;
            float len2 = dx * dx + dy * dy;
            float worst = -1f;
            int at = -1;
            for (int i = a + 1; i < b; i++) {
                float px = xs[i] - ax, py = ys[i] - ay;
                float t = len2 > 0f ? Math.max(0f, Math.min(1f, (px * dx + py * dy) / len2)) : 0f;
                float ex = px - t * dx, ey = py - t * dy;
                float off = (float) Math.sqrt(ex * ex + ey * ey) / EPS;
                float wAt = aw + dw * (i - a) / (float) (b - a);
                float wErr = Math.abs(ws[i] - wAt) / Math.max(ws[i], 1e-3f) / WIDTH_TOL;
                float score = Math.max(off, wErr);
                if (score > worst) {
                    worst = score;
                    at = i;
                }
            }
            float gap = (float) Math.sqrt(len2);
            boolean tooLong = gap > MAX_GAP_WIDTHS * Math.max(Math.max(aw, ws[b]), 0.1f);
            if (worst > 1f || tooLong) {
                keep[at] = true;
                stack[top++] = a;
                stack[top++] = at;
                stack[top++] = at;
                stack[top++] = b;
            }
        }
        keepCornerNeighbours(xs, ys, ws, n, keep);
        return keep;
    }

    private static void keepCornerNeighbours(float[] xs, float[] ys, float[] ws, int n, boolean[] keep) {
        int count = 0;
        for (boolean k : keep) if (k) count++;
        int[] kept = new int[count];
        for (int i = 0, j = 0; i < n; i++) if (keep[i]) kept[j++] = i;
        for (int j = 1; j < count - 1; j++) {
            int a = kept[j - 1], i = kept[j], c = kept[j + 1];
            float x1 = xs[i] - xs[a], y1 = ys[i] - ys[a];
            float x2 = xs[c] - xs[i], y2 = ys[c] - ys[i];
            double n1 = Math.hypot(x1, y1), n2 = Math.hypot(x2, y2);
            if (n1 == 0 || n2 == 0) continue;
            if ((x1 * x2 + y1 * y2) / (n1 * n2) >= CORNER_COS) continue;
            float reach = CORNER_KEEP_WIDTHS * ws[i];
            // The last sample still within reach on each side, or else the very next one.
            int k = i - 1;
            while (k > a && Math.hypot(xs[k] - xs[i], ys[k] - ys[i]) <= reach) k--;
            keep[k + 1 < i ? k + 1 : i - 1] = true;
            k = i + 1;
            while (k < c && Math.hypot(xs[k] - xs[i], ys[k] - ys[i]) <= reach) k++;
            keep[k - 1 > i ? k - 1 : i + 1] = true;
        }
    }
}
