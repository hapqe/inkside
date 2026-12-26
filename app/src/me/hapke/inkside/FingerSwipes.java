package me.hapke.inkside;

/**
 * Reads three and four fingers. A very quick three-finger swipe does one thing and shows nothing
 * on the way: sideways one undo or redo, up or down the other of the last two documents. Anything
 * that takes longer opens the undo scrubber or the document switcher, as soon as the short quick
 * window is over and the fingers have picked an axis, however fast they are still going. The
 * scrubber and the switcher count the fingers' way from where they landed, so the step they show
 * is the whole swipe's, not just what came after they opened. Until the window is over nothing
 * has happened, so a fourth finger landing late, with the hand already moving, still makes it a
 * four-finger swipe.
 *
 * <p>Pure logic without Android types, like {@link PalmRejector}: the view feeds it each event as
 * a finger count and the fingers' centre, and acts on what it is told. Times in ms, positions in px.
 */
final class FingerSwipes {
    // MotionEvent's action values, so events come in as they are.
    static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2, ACTION_CANCEL = 3,
            ACTION_POINTER_DOWN = 5, ACTION_POINTER_UP = 6;

    /** Which way a swipe went; the four-finger settings are kept by these numbers. */
    static final int NO_SWIPE = -1, LEFT = 0, RIGHT = 1, UP = 2, DOWN = 3;
    static final int DIRECTIONS = 4;

    /**
     * Fingers off sooner than this after landing: a swipe, however far or fast it went. After it
     * the scrubber or the switcher opens. Was 400 ms, which with the flick allowance below kept
     * them from opening for up to a second (the user found that slow, 2026-11-12); then 250 ms,
     * still too late for the menu (2026-11-13): only a very short swipe is the quick step now.
     * Measured quick swipes on the pad take 90-230 ms; the slower of them are still thrown at
     * speed, which {@link #FLICK_MS} keeps counting as one step.
     */
    static final long SWIPE_MS = 150L;
    /** An open scrubber or switcher thrown away this soon, still at speed, is one step. */
    static final long FLICK_MS = 1000L;
    /** Faster than this (dp/s) the fingers are on their way, not choosing a step. */
    static final float FLICK_DP_S = 400f;
    /** No movement for this long before the fingers lifted: they had stopped. */
    static final long STOPPED_MS = 80L;
    /** A quick swipe goes at least this far (dp); a three-finger tap wobbles less. */
    static final float SWIPE_MIN_DP = 24f;
    /** A four-finger swipe goes at least this far (dp). */
    static final float FOUR_MIN_DP = 48f;

    interface Host {
        /** Whether three fingers mean anything here right now. */
        boolean ready();

        /** Three fingers came down: whatever the first two began is over. */
        void landed();

        /** A quick sideways swipe: one undo ({@code dir} < 0) or redo. */
        default void undoSwipe(int dir, boolean scrubbing) {}

        default void scrubStart(float x, float y) {}

        /** The fingers are {@code dx} px from where the scrub started. */
        default void scrubDrag(float dx) {}

        default void scrubEnd() {}

        /** A quick swipe up or down: to the other of the last two documents. */
        void docSwipe();

        /** The fingers stayed and went up ({@code up}) or down: show the switcher around (x, y). */
        void docsStart(float x, float y, boolean up);

        /** The fingers are {@code dy} px from where the switcher opened. */
        void docsDrag(float dy);

        void docsEnd();

        /** Four fingers swiped {@code direction} ({@link #NO_SWIPE}: not clearly), from around (x, y). */
        default void fourSwipe(int direction, float x, float y) {}
    }

    private static final int NONE = 0, ARMED = 1, SCRUB = 2, SPENT = 3, DOCS = 4, FOUR = 5;

    /** Which gestures are on (Settings → Gestures). */
    boolean undoOn = true, docsOn = true, fourOn = true;

    private final Host host;
    private final float holdMin, swipeMin, fourMin, flickPxPerS;
    private int state = NONE;
    private float startX, startY, originX, originY;
    private long startMs;
    private float lastX, lastY, velX, velY;
    private long lastMs;

    FingerSwipes(float touchSlopPx, float density, Host host) {
        this.host = host;
        holdMin = touchSlopPx * 1.5f;
        swipeMin = Math.max(holdMin, SWIPE_MIN_DP * density);
        fourMin = Math.max(touchSlopPx * 3f, FOUR_MIN_DP * density);
        flickPxPerS = FLICK_DP_S * density;
    }

    /** Which way (dx, dy) went: at least {@code min} far, and {@code ratio} times more along one axis. */
    static int direction(float dx, float dy, float min, float ratio) {
        float ax = Math.abs(dx), ay = Math.abs(dy);
        if (Math.max(ax, ay) < min) return NO_SWIPE;
        if (ax >= ay * ratio) return dx < 0 ? LEFT : RIGHT;
        if (ay >= ax * ratio) return dy < 0 ? UP : DOWN;
        return NO_SWIPE;
    }

    /**
     * One touch event, with how many fingers it has and where their centre is (the lifting finger
     * still counts). True when it belongs to this gesture and should go no further.
     */
    boolean onEvent(int action, int pointers, float x, float y, long t) {
        // A new touch always starts clean, even if the last one's end went missing.
        if (action == ACTION_DOWN) state = NONE;
        if (state == NONE) {
            if (!(undoOn || docsOn || fourOn) || action != ACTION_POINTER_DOWN
                    || pointers != 3 || !host.ready()) {
                return false;
            }
            host.landed();
            state = ARMED;
            startX = lastX = x;
            startY = lastY = y;
            startMs = lastMs = t;
            velX = velY = 0f;
            return true;
        }
        // A fourth finger before three did anything: a four-finger swipe.
        if (action == ACTION_POINTER_DOWN && state == ARMED && fourOn && pointers == 4) {
            state = FOUR;
            startX = x;
            startY = y;
            return true;
        }
        if (state == FOUR) {
            if (action == ACTION_POINTER_UP || action == ACTION_UP) {
                // The first finger off decides; the rest of the lift is swallowed.
                host.fourSwipe(direction(x - startX, y - startY, fourMin, 1f), startX, startY);
                state = action == ACTION_UP ? NONE : SPENT;
            } else if (action == ACTION_CANCEL) {
                state = NONE;
            }
            return true;
        }
        switch (action) {
            case ACTION_MOVE:
                trackSpeed(x, y, t);
                if (state == ARMED && t - startMs > SWIPE_MS) beginDrag(x, y);
                if (state == SCRUB) host.scrubDrag(x - originX);
                if (state == DOCS) host.docsDrag(y - originY);
                return true;
            case ACTION_POINTER_UP:
                // The first finger off ends it; the rest of the lift is swallowed.
                finish(x, y, t);
                state = SPENT;
                return true;
            case ACTION_UP:
                finish(x, y, t);
                state = NONE;
                return true;
            case ACTION_CANCEL:
                if (state == SCRUB) host.scrubEnd();
                if (state == DOCS) host.docsEnd();
                state = NONE;
                return true;
            default:
                return true;
        }
    }

    private void trackSpeed(float x, float y, long t) {
        long dt = Math.max(1L, t - lastMs);
        // After a pause there is nothing to smooth with.
        float keep = dt > STOPPED_MS ? 0f : 0.6f;
        velX = velX * keep + (x - lastX) * 1000f / dt * (1f - keep);
        velY = velY * keep + (y - lastY) * 1000f / dt * (1f - keep);
        lastX = x;
        lastY = y;
        lastMs = t;
    }

    /**
     * Whether fingers lifting at {@code t} make a quick swipe: inside the quick window, or (with
     * the scrubber or switcher already showing) thrown away while still moving fast.
     */
    private boolean stillQuick(long t) {
        long held = t - startMs;
        if (held <= SWIPE_MS) return true;
        if (held > FLICK_MS || t - lastMs > STOPPED_MS) return false;
        return Math.hypot(velX, velY) >= flickPxPerS;
    }

    /**
     * The quick window is over: moving along one axis opens the scrubber or the switcher. Its
     * step counts from where the fingers landed, so the way they went inside the quick window
     * already picks (it used to start at zero from where they were when it opened, and a long
     * way down before that picked nothing).
     */
    private void beginDrag(float x, float y) {
        int way = direction(x - startX, y - startY, holdMin, 1.2f);
        if ((way == LEFT || way == RIGHT) && undoOn) {
            state = SCRUB;
            originX = startX;
            host.scrubStart(startX, startY);
        } else if ((way == UP || way == DOWN) && docsOn) {
            state = DOCS;
            originY = startY;
            host.docsStart(startX, startY, way == UP);
        }
    }

    /** The first finger off: one step if it was a quick swipe, else whatever the drag reached. */
    private void finish(float x, float y, long t) {
        if (state != ARMED && state != SCRUB && state != DOCS) return;
        int way = stillQuick(t) ? direction(x - startX, y - startY, swipeMin, 1f) : NO_SWIPE;
        boolean sideways = way == LEFT || way == RIGHT, upDown = way == UP || way == DOWN;
        if (sideways && undoOn && state != DOCS) host.undoSwipe(way == LEFT ? -1 : 1, state == SCRUB);
        if (state == SCRUB) host.scrubEnd();
        if (upDown && docsOn && state != SCRUB) host.docSwipe();
        else if (state == DOCS) host.docsEnd();
    }
}
