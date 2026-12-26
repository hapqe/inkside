package me.hapke.inkside;

/**
 * Tells a shake from a drag, the usual way pointer shakes are detected (cursor "shake to
 * find", window shake): count quick reversals of direction, and only while the thing stays
 * where it is.
 *
 * <ul>
 *   <li>A reversal counts once the pointer has come back {@code minLegPx} from its furthest
 *       point, so a hand that merely trembles does not count, but a small shake does: the
 *       element does not have to travel far.</li>
 *   <li>{@link #REVERSALS} reversals within {@link #WINDOW_MS}, so a drag that changes its
 *       mind now and then, or a slow back and forth, does not count.</li>
 *   <li>Everything the shake covered (both axes) fits in {@code maxSpanPx}, and the turning
 *       points on one side stay close together: a drag that wobbles while it travels, or
 *       anything moved far, is a move, never a shake.</li>
 * </ul>
 * Pure logic; positions in px, times in ms.
 */
final class ShakeDetector {
    /** This many turns of direction… */
    static final int REVERSALS = 3;
    /** …within this long. */
    static final long WINDOW_MS = 800L;
    /** Samples kept: enough for the window at any touch rate. */
    private static final int HISTORY = 256;

    private final float minLegPx;
    private final float maxSpanPx;
    private final Axis ax = new Axis();
    private final Axis ay = new Axis();
    private final long[] hT = new long[HISTORY];
    private final float[] hX = new float[HISTORY];
    private final float[] hY = new float[HISTORY];
    private int hHead, hSize;

    ShakeDetector(float minLegPx, float maxSpanPx) {
        this.minLegPx = minLegPx;
        this.maxSpanPx = maxSpanPx;
    }

    void reset(float x, float y, long timeMs) {
        ax.reset(x);
        ay.reset(y);
        hHead = 0;
        hSize = 0;
        record(x, y, timeMs);
    }

    /** The held thing is at ({@code x}, {@code y}); true the moment it has been shaken. */
    boolean onMove(float x, float y, long timeMs) {
        record(x, y, timeMs);
        boolean turnX = ax.onMove(x, timeMs, minLegPx);
        boolean turnY = ay.onMove(y, timeMs, minLegPx);
        return (turnX && shaken(ax, timeMs)) || (turnY && shaken(ay, timeMs));
    }

    private boolean shaken(Axis a, long now) {
        if (a.turnCount < REVERSALS) return false;
        long first = a.turnTimes[0];
        if (now - first > WINDOW_MS) return false;
        // Turning points on the same side stay put: the thing went back and forth around one
        // place instead of travelling while it wobbled.
        float leg = Math.abs(a.turnAt[1] - a.turnAt[0]);
        for (int i = 2; i < a.turnCount; i++) {
            if (Math.abs(a.turnAt[i] - a.turnAt[i - 2]) > Math.max(minLegPx, leg * 0.6f)) return false;
        }
        // Everything since the leg before the first turn fits in a small box.
        long since = first - Math.max(0L, a.turnTimes[1] - first);
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < hSize; i++) {
            int k = (hHead - 1 - i + HISTORY) % HISTORY;
            if (hT[k] < since) break;
            minX = Math.min(minX, hX[k]);
            maxX = Math.max(maxX, hX[k]);
            minY = Math.min(minY, hY[k]);
            maxY = Math.max(maxY, hY[k]);
        }
        return maxX - minX <= maxSpanPx && maxY - minY <= maxSpanPx;
    }

    private void record(float x, float y, long t) {
        hT[hHead] = t;
        hX[hHead] = x;
        hY[hHead] = y;
        hHead = (hHead + 1) % HISTORY;
        if (hSize < HISTORY) hSize++;
    }

    /** Reversals along one axis. */
    private static final class Axis {
        final long[] turnTimes = new long[REVERSALS];
        /** Where each turn happened (the furthest point before it). */
        final float[] turnAt = new float[REVERSALS];
        int turnCount;
        int dir;
        float extreme;

        void reset(float at) {
            extreme = at;
            dir = 0;
            turnCount = 0;
        }

        /** True when this sample completed a turn. */
        boolean onMove(float at, long timeMs, float legPx) {
            if (dir == 0) {
                if (Math.abs(at - extreme) >= legPx) {
                    dir = at > extreme ? 1 : -1;
                    extreme = at;
                }
                return false;
            }
            if ((at - extreme) * dir > 0f) {
                extreme = at;
                return false;
            }
            if ((extreme - at) * dir < legPx) return false;
            // Far enough back the other way: a turn at the extreme.
            if (turnCount == REVERSALS) {
                System.arraycopy(turnTimes, 1, turnTimes, 0, REVERSALS - 1);
                System.arraycopy(turnAt, 1, turnAt, 0, REVERSALS - 1);
                turnCount--;
            }
            turnTimes[turnCount] = timeMs;
            turnAt[turnCount] = extreme;
            turnCount++;
            dir = -dir;
            extreme = at;
            return true;
        }
    }
}
