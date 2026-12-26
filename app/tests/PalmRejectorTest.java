package me.hapke.inkside;

import java.util.List;

/** Run: run_palm_test.sh */
public class PalmRejectorTest {
    static int failed;
    static final float PX_PER_MM = 10f;
    static final int DOWN = PalmRejector.DOWN, UP = PalmRejector.UP, MOVE = PalmRejector.MOVE,
            CANCEL = PalmRejector.CANCEL, PDOWN = PalmRejector.POINTER_DOWN, PUP = PalmRejector.POINTER_UP;

    PalmRejector r = new PalmRejector(PX_PER_MM);
    long now = 1_000_000L;

    static final class Ptr {
        final int id, kind;
        final float x, y, mm;
        boolean palmTool;

        Ptr(int id, int kind, float x, float y, float mm) {
            this.id = id;
            this.kind = kind;
            this.x = x;
            this.y = y;
            this.mm = mm;
        }
    }

    /** A finger at (x, y) mm, its contact mm wide. */
    static Ptr f(int id, float x, float y, float mm) {
        return new Ptr(id, PalmRejector.KIND_FINGER, x, y, mm);
    }

    static Ptr pen(int id, float x, float y) {
        return new Ptr(id, PalmRejector.KIND_PEN, x, y, 0f);
    }

    static Ptr palmTool(Ptr p) {
        p.palmTool = true;
        return p;
    }

    String ev(int action, int actionId, Ptr... ps) {
        return ev(1, action, actionId, false, false, ps);
    }

    String ev(int device, int action, int actionId, boolean canceled, boolean flinging, Ptr... ps) {
        PalmRejector.Frame fr = new PalmRejector.Frame();
        fr.device = device;
        fr.action = action;
        fr.actionId = actionId;
        fr.time = now;
        fr.downTime = now;
        fr.canceled = canceled;
        fr.flinging = flinging;
        fr.count = ps.length;
        for (int i = 0; i < ps.length; i++) {
            fr.ids[i] = ps[i].id;
            fr.kinds[i] = ps[i].kind;
            fr.x[i] = ps[i].x * PX_PER_MM;
            fr.y[i] = ps[i].y * PX_PER_MM;
            fr.mm[i] = ps[i].mm;
            fr.palmTool[i] = ps[i].palmTool;
        }
        return join(r.frame(fr));
    }

    String hover(float x, float y) {
        return join(r.penHover(x * PX_PER_MM, y * PX_PER_MM, now));
    }

    String timer() {
        return join(r.timer(now));
    }

    /** The pen writes a short stroke at (x, y) and lifts. */
    void penStroke(float x, float y) {
        ev(DOWN, 9, pen(9, x, y));
        now += 100;
        ev(UP, 9, pen(9, x + 5, y));
    }

    static String join(List<PalmRejector.Op> ops) {
        StringBuilder sb = new StringBuilder();
        for (PalmRejector.Op op : ops) sb.append(sb.length() > 0 ? " " : "").append(op);
        return sb.toString();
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
        {
            PalmRejectorTest t = new PalmRejectorTest();
            check("no pen ever: a finger goes straight through", t.ev(DOWN, 0, f(0, 50, 50, 8)), "PASS");
            t.now += 10;
            check("  its moves too", t.ev(MOVE, 0, f(0, 52, 50, 8)), "PASS");
            check("  a second finger", t.ev(PDOWN, 1, f(0, 52, 50, 8), f(1, 90, 50, 8)), "PASS");
            t.now += 10;
            check("  the pinch", t.ev(MOVE, 0, f(0, 50, 50, 8), f(1, 95, 50, 8)), "PASS");
            check("  one lifts", t.ev(PUP, 1, f(0, 50, 50, 8), f(1, 95, 50, 8)), "PASS");
            check("  the other", t.ev(UP, 0, f(0, 50, 50, 8)), "PASS");
            check("  nothing left held back", t.r.nextDecision() == -1);
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 5000;
            check("writing lately: a finger far from the pen is held back", t.ev(DOWN, 0, f(0, 20, 20, 8)), "");
            check("  until its hold runs out", t.r.nextDecision() == t.now + PalmRejector.HOLD_MS);
            t.now += 30;
            check("  still held", t.ev(MOVE, 0, f(0, 22, 20, 8)), "");
            t.now += 50;
            check("  then given where it landed, and brought to where it is",
                    t.ev(MOVE, 0, f(0, 25, 20, 8)), "DOWN(0)[0] landed=0 MOVE[0]");
            t.now += 10;
            check("  from then on its own events", t.ev(MOVE, 0, f(0, 27, 20, 8)), "PASS");
            check("  and its lift", t.ev(UP, 0, f(0, 27, 20, 8)), "PASS");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 5000;
            check("writing lately: a finger setting off on a pan is held back", t.ev(DOWN, 0, f(0, 20, 20, 8)), "");
            t.now += 8;
            check("  a little way, still held", t.ev(MOVE, 0, f(0, 22, 20, 8)), "");
            t.now += 8;
            check("  once it has slid far without spreading, given at once, before its hold runs out",
                    t.ev(MOVE, 0, f(0, 25, 20, 8)), "DOWN(0)[0] landed=0 MOVE[0]");
            t.now += 8;
            check("  then its own events", t.ev(MOVE, 0, f(0, 30, 20, 8)), "PASS");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 5000;
            t.ev(DOWN, 0, f(0, 20, 20, 5));
            t.now += 8;
            check("a contact sliding as it spreads is not let through early",
                    t.ev(MOVE, 0, f(0, 25, 20, 9)), "");
            t.now += 70;
            check("  it waits out its hold", t.ev(MOVE, 0, f(0, 26, 20, 9)), "DOWN(0)[0] landed=0 MOVE[0]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 300;
            t.ev(DOWN, 0, f(0, 135, 140, 8));
            t.now += 8;
            check("sliding fast where the hand rests is still the hand", t.ev(MOVE, 0, f(0, 145, 140, 8)), "");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 5000;
            t.ev(DOWN, 0, f(0, 20, 20, 8));
            t.now += 40;
            check("a tap while held back is still a tap", t.ev(UP, 0, f(0, 20, 20, 8)), "DOWN(0)[0] landed=0 UP(0)[0]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 5000;
            t.ev(DOWN, 0, f(0, 20, 20, 8));
            t.now += 40;
            check("a still finger sends nothing: not decided early", t.timer(), "");
            t.now += 30;
            check("  the hold running out gives it", t.timer(), "DOWN(0)[0] landed=0 MOVE[0]");
            t.now += 5;
            check("  and its next event goes through", t.ev(MOVE, 0, f(0, 20, 21, 8)), "PASS");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 300;
            check("just after the pen, a contact where the hand rests is the hand",
                    t.ev(DOWN, 0, f(0, 135, 140, 9)), "");
            t.now += 200;
            check("  for as long as it stays down", t.ev(MOVE, 0, f(0, 140, 150, 9)), "");
            check("  and its lift", t.ev(UP, 0, f(0, 140, 150, 9)), "");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 300;
            check("which hand writes unknown: close beside the nib on the left is the hand too",
                    t.ev(DOWN, 0, f(0, 30, 120, 8)), "");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 300;
            check("far from the nib it is the other hand", t.ev(DOWN, 0, f(0, 230, 40, 8)), "");
            t.now += 80;
            check("  given after its hold", t.ev(MOVE, 0, f(0, 231, 40, 8)), "DOWN(0)[0] landed=0 MOVE[0]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 5000;
            t.ev(DOWN, 0, f(0, 20, 20, 6));
            t.now += 30;
            check("a contact spreading wide while held back is the hand", t.ev(MOVE, 0, f(0, 21, 20, 24)), "");
            t.now += 60;
            check("  and is never given", t.ev(MOVE, 0, f(0, 22, 20, 12)), "");
            t.now += 500;
            check("  however long it stays", t.ev(MOVE, 0, f(0, 22, 20, 8)), "");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            check("a finger that spreads into a hand later", t.ev(DOWN, 0, f(0, 50, 50, 8)), "PASS");
            t.now += 100;
            check("  is withdrawn as the hand", t.ev(MOVE, 0, f(0, 50, 50, 16)), "CANCEL[0] palm");
            t.now += 10;
            check("  and gone from then on", t.ev(MOVE, 0, f(0, 51, 50, 9)), "");
            check("  its lift too", t.ev(UP, 0, f(0, 51, 50, 9)), "");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            check("a hand resting", t.ev(DOWN, 0, f(0, 140, 150, 30)), "");
            t.now += 50;
            check("  the pen lands beside it: the canvas gets the pen alone",
                    t.ev(PDOWN, 1, f(0, 140, 150, 30), pen(1, 100, 100)), "DOWN(1)[1]");
            t.now += 4;
            check("  its strokes without the hand", t.ev(MOVE, 1, f(0, 140, 151, 31), pen(1, 102, 100)), "MOVE[1]");
            check("  a finger landing while it writes is ignored",
                    t.ev(PDOWN, 2, f(0, 140, 151, 31), pen(1, 102, 100), f(2, 20, 20, 8)), "MOVE[1]");
            t.now += 4;
            check("  the pen lifts", t.ev(PUP, 1, f(0, 140, 151, 31), pen(1, 104, 100), f(2, 20, 20, 8)), "UP(1)[1]");
            t.now += 4;
            check("  the hand is still the hand", t.ev(MOVE, 0, f(0, 140, 152, 31), f(2, 20, 20, 8)), "");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            check("a finger far away, no pen around", t.ev(DOWN, 0, f(0, 20, 20, 8)), "PASS");
            t.now += 50;
            check("  the pen lands: the finger is over, nothing undone",
                    t.ev(PDOWN, 1, f(0, 20, 20, 8), pen(1, 150, 100)), "CANCEL[0] DOWN(1)[1]");
            t.now += 4;
            check("  the pen goes on alone", t.ev(MOVE, 1, f(0, 20, 20, 8), pen(1, 152, 100)), "MOVE[1]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.ev(DOWN, 0, f(0, 120, 130, 8));
            t.now += 50;
            check("a contact by where the pen lands is withdrawn as the hand",
                    t.ev(PDOWN, 1, f(0, 120, 130, 8), pen(1, 100, 100)), "CANCEL[0] palm DOWN(1)[1]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            check("a small contact taken for a finger", t.ev(DOWN, 0, f(0, 120, 130, 8)), "PASS");
            t.now += 600;
            check("  the pen comes near on its side: withdrawn as the hand", t.hover(100, 100), "CANCEL[0] palm");
            t.now += 5;
            check("  hovering on, nothing more to withdraw", t.hover(101, 100), "");
            check("  its events are gone", t.ev(MOVE, 0, f(0, 121, 130, 8)), "");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            check("a palm by its width", t.ev(DOWN, 0, f(0, 100, 100, 25)), "");
            check("  a small contact landing next to it is the same hand",
                    t.ev(PDOWN, 1, f(0, 100, 100, 25), f(1, 140, 100, 8)), "");
            check("  a finger far off is a finger",
                    t.ev(PDOWN, 2, f(0, 100, 100, 25), f(1, 140, 100, 8), f(2, 250, 20, 8)), "DOWN(2)[2]");
            t.now += 5;
            check("  and only it moves the view",
                    t.ev(MOVE, 0, f(0, 101, 100, 25), f(1, 140, 101, 8), f(2, 252, 20, 8)), "MOVE[2]");
            check("  the palm lifting does not touch it",
                    t.ev(PUP, 0, f(0, 101, 100, 25), f(1, 140, 101, 8), f(2, 252, 20, 8)), "MOVE[2]");
            t.now += 100;
            check("  a contact landing where the palm just was is the hand",
                    t.ev(PDOWN, 3, f(1, 140, 101, 8), f(2, 252, 20, 8), f(3, 105, 102, 7)), "MOVE[2]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            check("the system calls it a palm", t.ev(DOWN, 0, palmTool(f(0, 50, 50, 5))), "");
            check("  a finger beside... far beside it",
                    t.ev(PDOWN, 1, palmTool(f(0, 50, 50, 5)), f(1, 200, 50, 8)), "DOWN(1)[1]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.ev(DOWN, 0, f(0, 50, 50, 8));
            t.ev(PDOWN, 1, f(0, 50, 50, 8), f(1, 150, 50, 8));
            check("the system withdraws a finger the canvas had",
                    t.ev(1, PUP, 1, true, false, f(0, 50, 50, 8), f(1, 150, 50, 8)), "POINTER_UP(1)[0, 1] palm MOVE[0]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.ev(DOWN, 0, f(0, 50, 50, 8));
            check("a cancel is passed on", t.ev(CANCEL, 0, f(0, 50, 50, 8)), "PASS");
            t.ev(DOWN, 0, f(0, 50, 50, 30));
            t.ev(PDOWN, 1, f(0, 50, 50, 30), f(1, 200, 50, 8));
            check("  for what the canvas has only", t.ev(CANCEL, 0, f(0, 50, 50, 30), f(1, 200, 50, 8)), "CANCEL[1]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 5000;
            check("coasting: a touch to stop it is not held back",
                    t.ev(1, DOWN, 0, false, true, f(0, 20, 20, 8)), "PASS");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            check("before fingertips are measured, 13 mm is a hand", t.ev(DOWN, 0, f(0, 50, 50, 14)), "");
            t.ev(UP, 0, f(0, 50, 50, 14));
            for (int i = 0; i < PalmRejector.LEARN_MIN; i++) {
                t.now += 1000;
                t.ev(DOWN, 0, f(0, 50, 50, 7.5f + (i % 3) * 0.5f));
                t.now += 60;
                t.ev(UP, 0, f(0, 50, 50, 8));
            }
            float limit = t.r.palmLimitMm();
            check("  fingertips of 7.5-8.5 mm make it " + limit + " mm", Math.abs(limit - 17.6f) < 0.01f);
            t.now += 1000;
            check("  a 15 mm thumb is a finger", t.ev(DOWN, 0, f(0, 50, 50, 15)), "PASS");
            t.ev(UP, 0, f(0, 50, 50, 15));
            t.now += 1000;
            check("  19 mm is a hand", t.ev(DOWN, 0, f(0, 50, 50, 19)), "");
            t.ev(UP, 0, f(0, 50, 50, 19));
            PalmRejector copy = new PalmRejector(PX_PER_MM);
            copy.restoreLearned(t.r.saveLearned());
            check("  kept across launches", Math.abs(copy.palmLimitMm() - t.r.palmLimitMm()) < 0.01f);
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            for (int i = 0; i < PalmRejector.HAND_VOTES; i++) {
                t.penStroke(100, 100);
                t.now += 200;
                t.ev(DOWN, 0, f(0, 150, 130, 30));
                t.now += 100;
                t.ev(UP, 0, f(0, 150, 130, 30));
            }
            check("hands seen right of the pen: it is held in the right hand", t.r.hand() == 1);
            t.penStroke(100, 100);
            t.now += 300;
            check("  then close beside the nib on the left is the other hand", t.ev(DOWN, 0, f(0, 50, 120, 8)), "");
            t.now += 80;
            check("  and given after its hold", t.ev(MOVE, 0, f(0, 50, 121, 8)), "DOWN(0)[0] landed=0 MOVE[0]");
            t.ev(UP, 0, f(0, 50, 121, 8));
            t.now += 100;
            check("  while further out on the right is still the hand", t.ev(DOWN, 0, f(0, 250, 160, 8)), "");
            PalmRejector copy = new PalmRejector(PX_PER_MM);
            copy.restoreLearned(t.r.saveLearned());
            check("  kept across launches", copy.hand() == 1);
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.ev(2, DOWN, 9, false, false, pen(9, 100, 100));
            t.now += 3000;
            check("a pen whose lift went missing does not block fingers forever",
                    t.ev(DOWN, 0, f(0, 20, 20, 8)), "");
            t.now += 80;
            check("  given after the usual hold", t.ev(MOVE, 0, f(0, 21, 20, 8)), "DOWN(0)[0] landed=0 MOVE[0]");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            t.penStroke(100, 100);
            t.now += 5000;
            t.ev(DOWN, 0, f(0, 20, 20, 8));
            t.now += 20;
            t.ev(PDOWN, 1, f(0, 20, 20, 8), f(1, 60, 20, 8));
            t.now += 60;
            check("two fingers held back together come out together",
                    t.ev(MOVE, 0, f(0, 21, 20, 8), f(1, 61, 20, 8)), "DOWN(0)[0] landed=0 MOVE[0]");
            t.now += 20;
            check("  the second after its own hold",
                    t.ev(MOVE, 0, f(0, 22, 20, 8), f(1, 62, 20, 8)), "POINTER_DOWN(1)[0, 1] landed=1 MOVE[0, 1]");
            t.now += 5;
            check("  then the pinch is the real thing", t.ev(MOVE, 0, f(0, 23, 20, 8), f(1, 63, 20, 8)), "PASS");
        }
        {
            PalmRejectorTest t = new PalmRejectorTest();
            check("a new touch after one whose end never came",
                    t.ev(DOWN, 0, f(0, 50, 50, 8)), "PASS");
            check("  ends the old one first", t.ev(DOWN, 3, f(3, 60, 60, 8)), "CANCEL[0] DOWN(3)[3]");
        }
        System.out.println(failed == 0 ? "\nall passed" : "\n" + failed + " FAILED");
        if (failed > 0) System.exit(1);
    }
}
