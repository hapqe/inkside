package me.hapke.inkside;

/** Run: run_two_finger_taps_test.sh */
public class TwoFingerTapsTest {
    static int failed;
    static final int DOWN = TwoFingerTaps.ACTION_DOWN, UP = TwoFingerTaps.ACTION_UP, MOVE = TwoFingerTaps.ACTION_MOVE,
            CANCEL = TwoFingerTaps.ACTION_CANCEL, PDOWN = TwoFingerTaps.ACTION_POINTER_DOWN,
            PUP = TwoFingerTaps.ACTION_POINTER_UP;

    final StringBuilder log = new StringBuilder();
    boolean ready = true;
    long t = 1_000_000L;
    final TwoFingerTaps g = new TwoFingerTaps(30f, new TwoFingerTaps.Host() {
        @Override public boolean ready() { return ready; }
        @Override public void tap() { log.append("tap "); }
        @Override public void pending(boolean held) { log.append(held ? "hold " : "go "); }
        @Override public void doubleTap() { log.append("double "); }
    });

    /** Two fingers land 30 ms apart, stay {@code holdMs}, the centre moving {@code dx}, the distance {@code dspan}, and lift. */
    void tap(long holdMs, float dx, float dspan, boolean ok) {
        g.onEvent(DOWN, 1, 500, 500, 0, t, ok);
        t += 30;
        g.onEvent(PDOWN, 2, 500, 500, 200, t, ok);
        t += holdMs / 2;
        g.onEvent(MOVE, 2, 500 + dx, 500, 200 + dspan, t, ok);
        t += holdMs / 2;
        g.onEvent(PUP, 2, 500 + dx, 500, 200 + dspan, t, ok);
        t += 20;
        g.onEvent(UP, 1, 500 + dx, 500, 0, t, ok);
    }

    void oneFinger() {
        g.onEvent(DOWN, 1, 100, 100, 0, t, true);
        t += 60;
        g.onEvent(MOVE, 1, 100, 100, 0, t, true);
        g.onEvent(UP, 1, 100, 100, 0, t, true);
    }

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "ok   " : "FAIL ") + name + (ok ? "" : "  " + detail));
        if (!ok) failed++;
    }

    public static void main(String[] args) {
        {
            TwoFingerTapsTest s = new TwoFingerTapsTest();
            s.tap(120, 0, 0, true);
            check("a quick two-finger tap is a tap", s.log.toString().equals("tap "), s.log.toString());
            s.t += 150;
            s.tap(120, 0, 0, true);
            check("a second one soon after: held, then a double tap", s.log.toString().equals("tap hold double "), s.log.toString());
            s.t += 150;
            s.tap(120, 0, 0, true);
            check("a third tap starts over", s.log.toString().endsWith("double tap "), s.log.toString());
        }
        {
            TwoFingerTapsTest s = new TwoFingerTapsTest();
            s.tap(120, 0, 0, true);
            s.t += TwoFingerTaps.DOUBLE_MS + 50;
            s.tap(120, 0, 0, true);
            check("two taps far apart: two taps", s.log.toString().equals("tap tap "), s.log.toString());
        }
        {
            TwoFingerTapsTest s = new TwoFingerTapsTest();
            s.tap(120, 80, 0, true);
            check("a pan is no tap", s.log.toString().isEmpty(), s.log.toString());
            s.tap(120, 0, 90, true);
            check("a pinch is no tap", s.log.toString().isEmpty(), s.log.toString());
            s.tap(600, 0, 0, true);
            check("a long hold is no tap", s.log.toString().isEmpty(), s.log.toString());
            s.tap(120, 0, 0, false);
            check("a pen or a touch off the page is no tap", s.log.toString().isEmpty(), s.log.toString());
            s.ready = false;
            s.tap(120, 0, 0, true);
            check("only while ready", s.log.toString().isEmpty(), s.log.toString());
        }
        {
            TwoFingerTapsTest s = new TwoFingerTapsTest();
            s.tap(120, 0, 0, true);
            s.t += 100;
            s.oneFinger();
            check("one finger right after a tap: held, then the single tap goes", s.log.toString().equals("tap hold go "), s.log.toString());
        }
        {
            TwoFingerTapsTest s = new TwoFingerTapsTest();
            s.g.onEvent(DOWN, 1, 500, 500, 0, s.t, true);
            s.t += 30;
            s.g.onEvent(PDOWN, 2, 500, 500, 200, s.t, true);
            s.t += 20;
            s.g.onEvent(PDOWN, 3, 500, 500, 200, s.t, true);
            s.t += 50;
            s.g.onEvent(PUP, 3, 500, 500, 200, s.t, true);
            s.g.onEvent(PUP, 2, 500, 500, 200, s.t, true);
            s.g.onEvent(UP, 1, 500, 500, 0, s.t, true);
            check("three fingers are no tap", s.log.toString().isEmpty(), s.log.toString());
            s.g.onEvent(DOWN, 1, 500, 500, 0, s.t, true);
            s.t += 400;
            s.g.onEvent(PDOWN, 2, 500, 500, 200, s.t, true);
            s.t += 50;
            s.g.onEvent(UP, 1, 500, 500, 0, s.t, true);
            check("a second finger long after the first is no tap", s.log.toString().isEmpty(), s.log.toString());
        }
        {
            TwoFingerTapsTest s = new TwoFingerTapsTest();
            s.tap(120, 0, 0, true);
            s.t += 100;
            s.g.onEvent(DOWN, 1, 500, 500, 0, s.t, true);
            s.g.onEvent(CANCEL, 1, 500, 500, 0, s.t, true);
            check("a cancelled touch after a tap lets the single tap go", s.log.toString().equals("tap hold go "), s.log.toString());
        }
        if (failed > 0) {
            System.out.println(failed + " failed");
            System.exit(1);
        }
        System.out.println("all ok");
    }
}
