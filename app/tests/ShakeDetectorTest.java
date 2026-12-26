package me.hapke.inkside;

/** Run: run_shake_detector_test.sh */
public class ShakeDetectorTest {
    static int failed;
    /** The pad: 2.5 px per dp. */
    static final float DP = 2.5f;

    /** Moves in a straight line in 8 ms steps of about {@code step} px; true if it fired. */
    static boolean line(ShakeDetector d, float[] at, float tx, float ty, float step, long[] t) {
        boolean fired = false;
        float dx = tx - at[0], dy = ty - at[1];
        int n = Math.max(1, (int) Math.ceil(Math.hypot(dx, dy) / step));
        float x0 = at[0], y0 = at[1];
        for (int i = 1; i <= n; i++) {
            t[0] += 8L;
            at[0] = x0 + dx * i / n;
            at[1] = y0 + dy * i / n;
            fired |= d.onMove(at[0], at[1], t[0]);
        }
        return fired;
    }

    static boolean shakeX(ShakeDetector d, float[] at, float amp, float step, int times, long[] t) {
        boolean fired = false;
        float cx = at[0], y = at[1];
        for (int i = 0; i < times; i++) {
            fired |= line(d, at, cx + amp, y, step, t);
            fired |= line(d, at, cx, y, step, t);
        }
        return fired;
    }

    static void check(String what, boolean got, boolean want) {
        if (got != want) {
            failed++;
            System.out.println("FAIL " + what + ": got " + got + ", want " + want);
        } else {
            System.out.println("ok   " + what);
        }
    }

    public static void main(String[] args) {
        ShakeDetector d = new ShakeDetector(10f * DP, 100f * DP);
        long[] t = {1000L};
        float[] at = new float[2];

        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        check("a straight drag", line(d, at, 1400f, 500f, 12f, t), false);

        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        check("a quick shake (48 dp)", shakeX(d, at, 120f, 20f, 3, t), true);

        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        check("a small quick shake (16 dp)", shakeX(d, at, 40f, 10f, 3, t), true);

        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        check("a small vertical shake", line(d, at, 500f, 540f, 10f, t) | line(d, at, 500f, 500f, 10f, t)
                | line(d, at, 500f, 540f, 10f, t) | line(d, at, 500f, 500f, 10f, t), true);

        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        check("a trembling hand (8 dp)", shakeX(d, at, 20f, 4f, 4, t), false);

        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        check("slowly back and forth", shakeX(d, at, 200f, 2f, 3, t), false);

        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        check("a drag that turns back once", line(d, at, 800f, 500f, 20f, t) | line(d, at, 650f, 500f, 20f, t), false);

        // Big swings: the element is being carried around, not shaken.
        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        check("fast swings over 160 dp", shakeX(d, at, 400f, 60f, 3, t), false);

        // A long drag to the right that wobbles up and down on the way.
        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        boolean fired = false;
        for (int i = 0; i < 6; i++) {
            fired |= line(d, at, at[0] + 120f, 540f, 12f, t);
            fired |= line(d, at, at[0] + 120f, 500f, 12f, t);
        }
        check("a drag that wobbles across", fired, false);

        // A drag along x that jerks back a little now and then (moves on each time).
        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        fired = false;
        for (int i = 0; i < 5; i++) {
            fired |= line(d, at, at[0] + 120f, 500f, 15f, t);
            fired |= line(d, at, at[0] - 30f, 500f, 15f, t);
        }
        check("a drag that jerks back now and then", fired, false);

        // Carried far, then shaken in place: still a shake.
        at[0] = 500f; at[1] = 500f; d.reset(500f, 500f, t[0]);
        boolean early = line(d, at, 1400f, 900f, 15f, t);
        t[0] += 200L;
        check("carried far, then shaken", !early && shakeX(d, at, 60f, 15f, 3, t), true);

        if (failed > 0) System.exit(1);
        System.out.println("all passed");
    }
}
