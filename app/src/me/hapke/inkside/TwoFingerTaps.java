package me.hapke.inkside;

/**
 * Reads taps with two fingers on the page (Professor mode: one tap pauses or goes on, two
 * taps ask). It only watches: the touch goes on to the views as it is (a quick tap with two
 * fingers does nothing there; a pan or a pinch is no tap). A tap is two fingers that land
 * together, stay where they landed (neither their centre nor their distance moves) and lift
 * soon; a third finger, a pen or a touch that does not start on the page makes it none.
 * {@link Host#tap} comes at once for a tap (the professor shows it noticed it); the host holds
 * its single-tap meaning back for {@link #DOUBLE_MS}. A touch that begins within that time
 * holds it longer ({@link Host#pending} true) until it is clear: a second tap makes the two a
 * {@link Host#doubleTap} (the single one is dropped), anything else lets the single one go
 * ({@link Host#pending} false).
 *
 * <p>Pure logic without Android types, like {@link FingerSwipes}: the activity feeds it every
 * touch as a finger count, the fingers' centre and their distance. Times in ms, positions in px.
 */
final class TwoFingerTaps {
    // MotionEvent's action values, so events come in as they are.
    static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2, ACTION_CANCEL = 3,
            ACTION_POINTER_DOWN = 5, ACTION_POINTER_UP = 6;

    /** The second finger lands this soon after the first, at most (ms). */
    static final long LAND_MS = 220L;
    /** From the first finger landing to the last lifting, at most (ms). */
    static final long TAP_MS = 380L;
    /** From the end of one tap to the next touch, at most, for a double tap (ms). */
    static final long DOUBLE_MS = 300L;

    interface Host {
        /** Whether two-finger taps mean anything right now. */
        boolean ready();

        /** A tap ended (it may still become the first of a double tap). */
        void tap();

        /**
         * True: a touch began right after a tap, which may be its second (hold the single tap
         * back). False: it was none (the single tap goes now).
         */
        void pending(boolean held);

        /** The second tap of a double tap ended. */
        void doubleTap();
    }

    private final Host host;
    private final float slop;
    private boolean candidate;
    private int downs;
    private long firstAt;
    private float cx, cy, span0;
    private long lastTapAt;
    /** This touch began right after a tap: it may be the second of a double tap. */
    private boolean second;

    /** {@code slopPx}: how far the fingers' centre and distance may change during a tap. */
    TwoFingerTaps(float slopPx, Host host) {
        this.slop = slopPx;
        this.host = host;
    }

    /**
     * One touch event: how many fingers it has (the lifting one still counts), their centre
     * and distance (0 with one finger), and {@code ok}: every finger is a finger (no pen) on
     * the page.
     */
    void onEvent(int action, int pointers, float x, float y, float span, long t, boolean ok) {
        switch (action) {
            case ACTION_DOWN:
                downs = 1;
                firstAt = t;
                candidate = false;
                second = false;
                if (lastTapAt != 0 && ok && t - lastTapAt <= DOUBLE_MS) {
                    second = true;
                    host.pending(true);
                }
                lastTapAt = 0;
                return;
            case ACTION_POINTER_DOWN:
                downs++;
                if (downs == 2 && pointers == 2 && ok && t - firstAt <= LAND_MS && host.ready()) {
                    candidate = true;
                    cx = x;
                    cy = y;
                    span0 = span;
                } else {
                    candidate = false;
                }
                return;
            case ACTION_MOVE:
                if (candidate && pointers == 2
                        && (Math.hypot(x - cx, y - cy) > slop || Math.abs(span - span0) > slop)) {
                    candidate = false;
                }
                if (!ok) candidate = false;
                return;
            case ACTION_POINTER_UP:
                return;
            case ACTION_UP: {
                boolean tap = candidate && downs == 2 && t - firstAt <= TAP_MS;
                boolean wasSecond = second;
                candidate = false;
                second = false;
                if (tap && wasSecond) {
                    host.doubleTap();
                } else if (tap) {
                    lastTapAt = t;
                    host.tap();
                } else if (wasSecond) {
                    // Some other touch after a tap: no double tap, the single one goes.
                    host.pending(false);
                }
                return;
            }
            case ACTION_CANCEL:
                candidate = false;
                lastTapAt = 0;
                if (second) {
                    second = false;
                    host.pending(false);
                }
                return;
            default:
        }
    }
}
