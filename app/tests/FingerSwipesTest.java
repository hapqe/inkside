package me.hapke.inkside;

/** Run: run_finger_swipes_test.sh */
public class FingerSwipesTest {
    static int failed;
    static final int DOWN = FingerSwipes.ACTION_DOWN, UP = FingerSwipes.ACTION_UP, MOVE = FingerSwipes.ACTION_MOVE,
            CANCEL = FingerSwipes.ACTION_CANCEL, PDOWN = FingerSwipes.ACTION_POINTER_DOWN,
            PUP = FingerSwipes.ACTION_POINTER_UP;

    final StringBuilder log = new StringBuilder();
    boolean ready = true;
    long t = 1_000_000L;
    float x = 1000f, y = 800f;
    int drags;
    float firstDrag = Float.NaN, lastDrag = Float.NaN;

    /** The pad's numbers: 2.5 px per dp, an 8 dp touch slop. */
    final FingerSwipes g = new FingerSwipes(20f, 2.5f, new FingerSwipes.Host() {
        @Override public boolean ready() { return ready; }
        @Override public void landed() { say("landed"); }
        @Override public void undoSwipe(int dir, boolean scrubbing) {
            say((dir < 0 ? "undo" : "redo") + (scrubbing ? "(scrubbing)" : ""));
        }
        @Override public void scrubStart(float sx, float sy) { say("scrub"); }
        @Override public void scrubDrag(float dx) { drag(dx); }
        @Override public void scrubEnd() { say("scrubEnd"); }
        @Override public void docSwipe() { say("lastDoc"); }
        @Override public void docsStart(float sx, float sy, boolean up) { say(up ? "docsUp" : "docsDown"); }
        @Override public void docsDrag(float dy) { drag(dy); }
        @Override public void docsEnd() { say("docsEnd"); }
        @Override public void fourSwipe(int d, float sx, float sy) { say("four:" + way(d)); }
    });

    static String way(int d) {
        switch (d) {
            case FingerSwipes.LEFT: return "left";
            case FingerSwipes.RIGHT: return "right";
            case FingerSwipes.UP: return "up";
            case FingerSwipes.DOWN: return "down";
            default: return "none";
        }
    }

    void say(String s) {
        if (log.length() > 0) log.append(' ');
        log.append(s);
    }

    void drag(float d) {
        if (drags++ == 0) firstDrag = d;
        lastDrag = d;
    }

    /** The fingers land one after another, the way a real hand's do. */
    void land(int fingers) {
        g.onEvent(DOWN, 1, x, y, t);
        for (int n = 2; n <= fingers; n++) {
            t += 8;
            g.onEvent(PDOWN, n, x, y, t);
        }
    }

    /** The fingers' centre goes (dx, dy) in {@code ms}, a sample every 8 ms or so. */
    void move(int fingers, float dx, float dy, int ms) {
        int samples = Math.max(1, ms / 8);
        float x0 = x, y0 = y;
        long t0 = t;
        for (int i = 1; i <= samples; i++) {
            x = x0 + dx * i / samples;
            y = y0 + dy * i / samples;
            t = t0 + (long) ms * i / samples;
            g.onEvent(MOVE, fingers, x, y, t);
        }
    }

    /** All the fingers lift, the first one deciding; the rest should change nothing. */
    void lift(int fingers) {
        for (int n = fingers; n >= 2; n--) {
            t += 1;
            g.onEvent(PUP, n, x, y, t);
        }
        t += 1;
        g.onEvent(UP, 1, x, y, t);
    }

    String swipe(int fingers, float dx, float dy, int ms) {
        land(fingers);
        move(fingers, dx, dy, ms);
        lift(fingers);
        return log.toString();
    }

    static void check(String name, String got, String want) {
        boolean ok = got.equals(want);
        System.out.println((ok ? "ok    " : "FAIL  ") + name + (ok ? "" : "\n      want '" + want + "'\n      got  '" + got + "'"));
        if (!ok) failed++;
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name);
        if (!ok) failed++;
    }

    public static void main(String[] args) {
        // Quick three-finger swipes do one thing, and nothing opens on the way. The timings are
        // real ones: the 91 ms flick and the 640 ms swipe were measured on the pad.
        check("a 91 ms flick left: one undo", new FingerSwipesTest().swipe(3, -900, 0, 91), "landed undo");
        check("a flick right: one redo", new FingerSwipesTest().swipe(3, 900, 0, 108), "landed redo");
        check("a flick up: the last document", new FingerSwipesTest().swipe(3, 0, -900, 100), "landed lastDoc");
        check("a flick down: the last document", new FingerSwipesTest().swipe(3, 0, 900, 100), "landed lastDoc");
        check("a short quick swipe still counts", new FingerSwipesTest().swipe(3, -170, 0, 140), "landed undo");
        check("a slower swipe of the same length opens the scrubber",
                new FingerSwipesTest().swipe(3, -170, 0, 233), "landed scrub scrubEnd");
        check("right at the distance limit", new FingerSwipesTest().swipe(3, -60, 0, 140), "landed undo");
        check("just under it: nothing", new FingerSwipesTest().swipe(3, -55, 0, 140), "landed");
        check("a 640 ms swipe opens the scrubber, but thrown away at speed it is one undo",
                new FingerSwipesTest().swipe(3, -1300, 0, 640), "landed scrub undo(scrubbing) scrubEnd");
        check("the same swipe going down", new FingerSwipesTest().swipe(3, 0, 1300, 640), "landed docsDown lastDoc");
        check("a 240 ms swipe opens the scrubber, but thrown at speed it is one undo",
                new FingerSwipesTest().swipe(3, -500, 0, 240), "landed scrub undo(scrubbing) scrubEnd");
        check("a 200 ms swipe thrown at speed is still one step",
                new FingerSwipesTest().swipe(3, 0, 600, 200), "landed docsDown lastDoc");
        check("a 330 ms swipe that slows down opens the scrubber",
                new FingerSwipesTest().swipe(3, -120, 0, 330), "landed scrub scrubEnd");
        check("a curved swipe goes by its longer axis", new FingerSwipesTest().swipe(3, -200, -160, 150), "landed undo");
        check("  and the other way", new FingerSwipesTest().swipe(3, -160, -200, 150), "landed lastDoc");
        check("a three-finger tap does nothing", new FingerSwipesTest().swipe(3, 0, 0, 80), "landed");
        check("a tap that wobbles does nothing", new FingerSwipesTest().swipe(3, 12, -8, 120), "landed");

        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.swipe(3, -900, 0, 91);
            s.log.setLength(0);
            check("a second swipe right after is its own swipe", s.swipe(3, -900, 0, 91), "landed undo");
        }

        {
            // Far down while the quick window is still open: the switcher opens there.
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, 0, 400, 140);
            s.move(3, 0, 10, 60);
            check("a long way down in the quick window opens the switcher", s.log.toString(), "landed docsDown");
            check("  at the row that way reaches", s.firstDrag > 390f);
        }

        // Fingers that stay down drag instead.
        {
            FingerSwipesTest s = new FingerSwipesTest();
            String got = s.swipe(3, -300, 0, 1200);
            check("a slow drag left: the scrubber, no quick undo", got, "landed scrub scrubEnd");
            check("  counting from where the fingers landed", s.firstDrag < -20f && s.firstDrag > -60f);
            check("  and following them all the way", s.lastDrag > -301f && s.lastDrag < -290f);
        }
        check("a slow drag right too", new FingerSwipesTest().swipe(3, 300, 0, 1200), "landed scrub scrubEnd");
        check("a slow drag down: the switcher", new FingerSwipesTest().swipe(3, 0, 300, 1200), "landed docsDown docsEnd");
        check("a slow drag up: the switcher", new FingerSwipesTest().swipe(3, 0, -300, 1200), "landed docsUp docsEnd");
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, -60, 0, 140);
            check("nothing opens inside the quick window", s.log.toString(), "landed");
            s.move(3, -30, 0, 40);
            check("  right after it the drag takes over, though the fingers are still moving",
                    s.log.toString(), "landed scrub");
            check("  already at the step the whole way reached", s.lastDrag > -91f && s.lastDrag < -80f);
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, -800, 0, 300);
            s.move(3, -3, 0, 300);
            s.move(3, -1, 0, 200);
            s.lift(3);
            check("a fast swipe that stops and waits is a drag, no quick step",
                    s.log.toString(), "landed scrub scrubEnd");
            check("  at the step the whole way reached", s.lastDrag < -800f);
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, -40, 0, 450);
            s.move(3, -700, 0, 200);
            s.lift(3);
            check("a drag thrown away quickly is one undo", s.log.toString(), "landed scrub undo(scrubbing) scrubEnd");
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, 0, -40, 450);
            s.move(3, 0, -700, 200);
            s.lift(3);
            check("the switcher thrown away quickly goes to the last document, not a row",
                    s.log.toString(), "landed docsUp lastDoc");
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, 0, 0, 1500);
            s.lift(3);
            check("fingers held still and lifted: nothing", s.log.toString(), "landed");
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, -500, 0, 1300);
            s.lift(3);
            check("too long to be a swipe, even moving", s.log.toString(), "landed scrub scrubEnd");
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, -60, 0, 500);
            s.t += 1;
            s.g.onEvent(CANCEL, 3, s.x, s.y, s.t);
            check("a cancel closes the scrubber", s.log.toString(), "landed scrub scrubEnd");
            s.log.setLength(0);
            check("  and the next touch starts clean", s.swipe(3, -900, 0, 91), "landed undo");
        }

        // Four fingers.
        check("four up", new FingerSwipesTest().swipe(4, 0, -500, 200), "landed four:up");
        check("four down", new FingerSwipesTest().swipe(4, 0, 500, 200), "landed four:down");
        check("four left", new FingerSwipesTest().swipe(4, -500, 0, 200), "landed four:left");
        check("four right", new FingerSwipesTest().swipe(4, 500, 0, 200), "landed four:right");
        check("four, slowly, still counts", new FingerSwipesTest().swipe(4, 0, -500, 2000), "landed four:up");
        check("four, too short", new FingerSwipesTest().swipe(4, 0, -100, 200), "landed four:none");
        {
            // The swipe measured at 12:31:32 on the pad: 190-225 ms, the hand already moving
            // when the fourth finger landed. It used to count as three fingers.
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, 0, -260, 32);
            s.t += 4;
            s.g.onEvent(PDOWN, 4, s.x, s.y, s.t);
            s.move(4, 0, -900, 180);
            s.lift(4);
            check("a fourth finger landing with the hand in flight", s.log.toString(), "landed four:up");
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, 0, 0, 900);
            s.t += 4;
            s.g.onEvent(PDOWN, 4, s.x, s.y, s.t);
            s.move(4, 300, 0, 200);
            s.lift(4);
            check("three resting, then a fourth", s.log.toString(), "landed four:right");
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.land(3);
            s.move(3, -300, 0, 700);
            s.t += 4;
            s.g.onEvent(PDOWN, 4, s.x, s.y, s.t);
            s.move(4, -300, 0, 900);
            s.lift(4);
            check("a fourth finger once the drag is open changes nothing",
                    s.log.toString(), "landed scrub scrubEnd");
        }

        // Switches.
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.g.undoOn = false;
            check("undo off: a sideways swipe does nothing", s.swipe(3, -900, 0, 91), "landed");
            s.log.setLength(0);
            check("  and a drag opens nothing", s.swipe(3, -300, 0, 1200), "landed");
            s.log.setLength(0);
            check("  documents still work", s.swipe(3, 0, -900, 91), "landed lastDoc");
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.g.docsOn = false;
            check("documents off: up does nothing", s.swipe(3, 0, -900, 91), "landed");
            s.log.setLength(0);
            check("  undo still works", s.swipe(3, -900, 0, 91), "landed undo");
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.g.fourOn = false;
            check("no four-finger actions: four is read as three", s.swipe(4, -900, 0, 91), "landed undo");
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.g.undoOn = s.g.docsOn = s.g.fourOn = false;
            check("all off: three fingers are left alone",
                    s.g.onEvent(DOWN, 1, s.x, s.y, s.t) || s.g.onEvent(PDOWN, 2, s.x, s.y, s.t)
                            || s.g.onEvent(PDOWN, 3, s.x, s.y, s.t), false);
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            s.ready = false;
            check("no document: three fingers are left alone",
                    s.g.onEvent(DOWN, 1, s.x, s.y, s.t) || s.g.onEvent(PDOWN, 2, s.x, s.y, s.t)
                            || s.g.onEvent(PDOWN, 3, s.x, s.y, s.t), false);
        }
        {
            FingerSwipesTest s = new FingerSwipesTest();
            boolean took = s.g.onEvent(DOWN, 1, s.x, s.y, s.t);
            took |= s.g.onEvent(PDOWN, 2, s.x, s.y, s.t + 8);
            took |= s.g.onEvent(MOVE, 2, s.x - 300, s.y, s.t + 30);
            took |= s.g.onEvent(PUP, 2, s.x - 300, s.y, s.t + 60);
            took |= s.g.onEvent(UP, 1, s.x - 300, s.y, s.t + 62);
            check("two fingers are not this gesture's", !took && s.log.length() == 0);
        }
        System.out.println(failed == 0 ? "\nall passed" : "\n" + failed + " FAILED");
        if (failed > 0) System.exit(1);
    }

    static void check(String name, boolean got, boolean want) {
        check(name, got == want);
    }
}
