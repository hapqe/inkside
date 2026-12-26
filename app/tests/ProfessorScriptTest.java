package me.hapke.inkside;

import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Plain-Java checks of ProfessorScript, ProfessorCommand and ProfessorPen (run_professor_script_test.sh). */
public final class ProfessorScriptTest {
    private static int failures = 0;

    private static void eq(String what, Object want, Object got) {
        if (want == null ? got == null : want.equals(got)) return;
        failures++;
        System.out.println("FAIL " + what + "\n  want: " + want + "\n  got:  " + got);
    }

    private static void ok(String what, boolean cond) {
        if (!cond) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    private static ProfessorCommand cmd(String src) throws Exception {
        ProfessorScript.Parsed p = ProfessorScript.parse(src, true);
        ProfessorScript.Mark m = p.marks.get(0);
        return ProfessorCommand.parse(m.word, m.args);
    }

    private static String bad(String src) {
        try {
            cmd(src);
            return null;
        } catch (ProfessorCommand.Bad e) {
            return e.getMessage();
        } catch (Exception e) {
            return "crash: " + e;
        }
    }

    public static void main(String[] args) throws Exception {
        // ---- the script: commands out of the spoken text, at their places ----
        ProfessorScript.Parsed p = ProfessorScript.parse("Look here. [[circle 500 400 200]]This is the state space.", true);
        eq("clean", "Look here. This is the state space.", p.clean);
        eq("one mark", 1, p.marks.size());
        eq("mark at", 11, p.marks.get(0).at);
        eq("word", "circle", p.marks.get(0).word);
        eq("args", "500 400 200", p.marks.get(0).args);

        p = ProfessorScript.parse("the amplitude[[point 500 200]]grows", true);
        eq("space between words", "the amplitude grows", p.clean);

        // Streaming: an open command holds the text back from its start; text only grows.
        p = ProfessorScript.parse("First. [[math 100 100 \\frac{1}{", false);
        eq("held back", "First. ", p.clean);
        eq("no mark yet", 0, p.marks.size());
        p = ProfessorScript.parse("First. [[wri", false);
        eq("maybe a command", "First. ", p.clean);
        p = ProfessorScript.parse("First. [", false);
        eq("lone bracket waits", "First. ", p.clean);
        p = ProfessorScript.parse("First. [[math 100 300 H = \\begin{pmatrix}1 & 1 \\\\ 1 & -1\\end{pmatrix}]] Then.", false);
        eq("math clean", "First.  Then.", p.clean);
        eq("math args", "100 300 H = \\begin{pmatrix}1 & 1 \\\\ 1 & -1\\end{pmatrix}", p.marks.get(0).args);

        // Brackets inside maths.
        p = ProfessorScript.parse("A [[math 10 10 [A,[B,C]] = 0]] B", true);
        eq("commutator", "10 10 [A,[B,C]] = 0", p.marks.get(0).args);
        eq("commutator clean", "A  B", p.clean);
        p = ProfessorScript.parse("A [[math 10 10 \\sqrt[3]{x}]] B", true);
        eq("root index", "10 10 \\sqrt[3]{x}", p.marks.get(0).args);
        p = ProfessorScript.parse("A [[math 10 10 x \\in [0, 1)]] B", true);
        eq("interval", "10 10 x \\in [0, 1)", p.marks.get(0).args);
        eq("interval clean", "A  B", p.clean);

        // Not commands: links and other brackets stay.
        p = ProfessorScript.parse("See [[viz:a.html]] and [[settings]].", true);
        eq("not commands", "See [[viz:a.html]] and [[settings]].", p.clean);
        eq("no marks", 0, p.marks.size());

        // Growing: each parse's clean text continues the last.
        String full = "One [[line 0 0 100 100]]two [[write 10 20 size=40 Hallo $x^2$]]three [[newboard]]four.";
        String last = "";
        for (int i = 0; i <= full.length(); i++) {
            String c = ProfessorScript.parse(full.substring(0, i), false).clean;
            if (!c.startsWith(last)) eq("prefix at " + i, last, c);
            last = c;
        }
        eq("grown", "One two three four.", ProfessorScript.parse(full, true).clean);
        eq("three marks", 3, ProfessorScript.parse(full, true).marks.size());

        // ---- the commands ----
        ProfessorCommand c = cmd("[[write 120 80 size=40 color=rot id=title Grover: $\\sqrt N$ Schritte]]");
        eq("write x", 120f, c.nums[0]);
        eq("write y", 80f, c.nums[1]);
        eq("write size", 40f, c.size);
        eq("write color", "red", c.color);
        eq("write id", "title", c.id);
        eq("write text", "Grover: $\\sqrt N$ Schritte", c.text);
        c = cmd("[[write 120, 80 3 Schritte]]");
        eq("text starting with a number", "3 Schritte", c.text);
        c = cmd("[[write 120,80 x=5]]");
        eq("text like an option", "x=5", c.text);
        c = cmd("[[write 60 40 Grover-Algorithmus size=50]]");
        eq("options after the text: size", 50f, c.size);
        eq("options after the text: text", "Grover-Algorithmus", c.text);
        c = cmd("[[math 60 220 \\ket{s} = \\sum_x \\ket{x} size=30 color=green id=s]]");
        eq("trailing options on math", "\\ket{s} = \\sum_x \\ket{x}", c.text);
        eq("trailing id", "s", c.id);
        eq("trailing color", "green", c.color);
        c = cmd("[[math 100 300 \\frac{a}{b}]]");
        eq("math text", "\\frac{a}{b}", c.text);
        c = cmd("[[circle 500 400 200 color=blue id=space]]");
        eq("circle", 3, c.nums.length);
        eq("circle id", "space", c.id);
        c = cmd("[[arrow 500 400 700 250 width=2]]");
        eq("arrow width", 2f, c.width);
        c = cmd("[[curve 0 0 50 80 100 0 150 80]]");
        eq("curve points", 8, c.nums.length);
        c = cmd("[[point 640 220]]");
        eq("point xy", 2, c.nums.length);
        c = cmd("[[point space]]");
        eq("point id", "space", c.text);
        c = cmd("[[erase arrow1]]");
        eq("erase id", "arrow1", c.text);
        c = cmd("[[erase id=arrow1]]");
        eq("erase id=", "arrow1", c.text);
        c = cmd("[[newboard]]");
        eq("newboard", "newboard", c.word);
        c = cmd("[[write 0 0 size=9999 big]]");
        eq("size clamped", 160f, c.size);
        ok("too few numbers", bad("[[line 0 0 100]]") != null);
        ok("write without text", bad("[[write 10 10]]") != null);
        ok("odd curve", bad("[[curve 0 0 10]]") != null);
        ok("zero circle", bad("[[circle 0 0 0]]") != null);
        ok("junk", bad("[[line a b c d]]") != null);
        ok("erase without id", bad("[[erase]]") != null);
        c = cmd("[[erase all]]");
        eq("erase all", ProfessorCommand.ERASE_ALL, c.text);
        eq("erase all, any colour", null, c.color);
        c = cmd("[[erase all color=blue]]");
        eq("erase all blue", ProfessorCommand.ERASE_ALL, c.text);
        eq("erase all blue colour", "blue", c.color);
        c = cmd("[[erase color=rot]]");
        eq("erase colour alone", ProfessorCommand.ERASE_ALL, c.text);
        eq("erase colour alone: red", "red", c.color);
        c = cmd("[[erase page]]");
        eq("erase page", ProfessorCommand.ERASE_ALL, c.text);
        c = cmd("[[erase 100 200 300 150 color=green]]");
        eq("erase area", 4, c.nums.length);
        eq("erase area colour", "green", c.color);
        eq("erase area: no id", null, c.text);
        c = cmd("[[erase v1 color=red]]");
        eq("erase id + colour", "v1", c.text);
        ok("erase 3 numbers", bad("[[erase 1 2 3]]") != null);
        ok("erase two ids", bad("[[erase a b]]") != null);
        ok("erase bad colour", bad("[[erase all color=pink]]") != null);

        // ---- the pen ----
        HandFont font;
        try (InputStreamReader r = new InputStreamReader(new FileInputStream("../assets/professor/handfont.txt"), StandardCharsets.UTF_8)) {
            font = HandFont.parse(r);
        }
        ProfessorPen.Drawing d = ProfessorPen.draw(cmd("[[write 100 50 size=30 Hallo]]"), font, 1);
        ok("write has strokes", d.strokes.size() >= 5);
        ok("write starts near its place", d.bounds[0] >= 95 && d.bounds[0] < 115 && d.bounds[1] >= 45 && d.bounds[1] < 70);
        ok("letters ~ size high", d.bounds[3] - d.bounds[1] > 25 && d.bounds[3] - d.bounds[1] < 45);
        float secs = d.seconds();
        ok("five letters take a calm second or two (" + secs + ")", secs > 0.6f && secs < 3.5f);
        d = ProfessorPen.draw(cmd("[[circle 500 400 200]]"), font, 2);
        ok("circle bounds", Math.abs(d.bounds[0] - 300) < 15 && Math.abs(d.bounds[2] - 700) < 15);
        ok("circle takes about two seconds (" + d.seconds() + ")", d.seconds() > 1.2f && d.seconds() < 3.5f);
        d = ProfessorPen.draw(cmd("[[arrow 0 0 300 0]]"), font, 3);
        eq("arrow: line and head", 2, d.strokes.size());
        float[] head = d.strokes.get(1);
        float tipX = -1f;
        for (int i = 0; i < head.length; i += 2) tipX = Math.max(tipX, head[i]);
        eq("arrow head tip", 300f, tipX);
        ok("arrow head behind the tip", head[0] < 300 && head[head.length - 2] < 300);
        ok("arrow tip stays sharp", sharpCorner(head, 300f, 0f, d.penWidth));
        // A rect keeps square corners: ink is a smoothed curve through the samples, so a
        // corner needs samples close by on both sides, also after ink thinning.
        d = ProfessorPen.draw(cmd("[[rect 100 100 400 200]]"), font, 9);
        float[] rect = d.strokes.get(0);
        ok("rect corners stay sharp", sharpCorner(rect, 500f, 100f, d.penWidth)
                && sharpCorner(rect, 100f, 300f, d.penWidth));
        d = ProfessorPen.draw(cmd("[[poly 0 0 200 0 200 200]]"), font, 10);
        ok("poly corner stays sharp", sharpCorner(d.strokes.get(0), 200f, 0f, d.penWidth));
        d = ProfessorPen.draw(cmd("[[arc 0 0 100 0 90]]"), font, 4);
        float[] arc = d.strokes.get(0);
        ok("arc starts right", Math.abs(arc[0] - 100) < 0.5f && Math.abs(arc[1]) < 0.5f);
        ok("arc ends up (y down)", Math.abs(arc[arc.length - 2]) < 0.5f && Math.abs(arc[arc.length - 1] + 100) < 0.5f);
        d = ProfessorPen.draw(cmd("[[curve 0 0 50 80 100 0]]"), font, 5);
        float[] cv = d.strokes.get(0);
        ok("curve through its ends", cv[0] == 0 && cv[cv.length - 2] == 100);
        eq("point draws nothing", null, ProfessorPen.draw(cmd("[[point 1 2]]"), font, 6));
        // Too long for the board: wrapped at word ends, kept inside.
        d = ProfessorPen.draw(cmd("[[write 40 235 Derivative = slope of the curve at one point size=34]]"), font, 7, 1000f);
        ok("wrapped inside the board (" + d.bounds[2] + ")", d.bounds[2] <= 1000f);
        ok("wrapped onto two lines", d.bounds[3] - d.bounds[1] > 70f);
        eq("size kept when wrapping does it", 34f, d.size);
        d = ProfessorPen.draw(cmd("[[math 700 100 \\frac{f(x+h)-f(x)}{h} = \\lim_{h \\to 0} \\frac{\\Delta y}{\\Delta x} size=40]]"), font, 8, 1000f);
        ok("formula made smaller to fit (" + d.bounds[2] + ")", d.bounds[2] <= 1001f || d.size <= 24.01f);
        eq("no wrap for one word", null, ProfessorPen.wrap("Supercalifragilistic", font, 1, 3f));

        if (failures > 0) {
            System.out.println(failures + " failed");
            System.exit(1);
        }
        System.out.println("ProfessorScriptTest: all passed");
    }

    /**
     * Whether, after ink thinning, the stroke has samples within a third of a pen width on
     * both sides of its corner nearest (cx, cy) (each side within ~1.5 units of the corner).
     */
    static boolean sharpCorner(float[] s, float cx, float cy, float w) {
        int n = s.length / 2;
        float[] xs = new float[n], ys = new float[n], ws = new float[n];
        for (int i = 0; i < n; i++) {
            xs[i] = s[2 * i];
            ys[i] = s[2 * i + 1];
            ws[i] = w;
        }
        boolean[] keep = InkThinning.keep(xs, ys, ws, n);
        int c = -1;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            float d = (float) Math.hypot(xs[i] - cx, ys[i] - cy);
            if (d < best) {
                best = d;
                c = i;
            }
        }
        // The corner itself: the sharpest turn next to the nearest sample (the hand's jitter
        // can put a corner's neighbour nearer to where the corner was asked for).
        double turn = -2;
        int at = c;
        for (int i = Math.max(1, c - 2); i <= Math.min(n - 2, c + 2); i++) {
            double t = -((xs[i] - xs[i - 1]) * (xs[i + 1] - xs[i]) + (ys[i] - ys[i - 1]) * (ys[i + 1] - ys[i]))
                    / (Math.hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1]) * Math.hypot(xs[i + 1] - xs[i], ys[i + 1] - ys[i]) + 1e-9);
            if (t > turn) {
                turn = t;
                at = i;
            }
        }
        c = at;
        if (best > 2f || !keep[c] || c == 0 || c == n - 1) return false;
        int a = c - 1, b = c + 1;
        while (a > 0 && !keep[a]) a--;
        while (b < n - 1 && !keep[b]) b++;
        float lim = w / 3f;
        return Math.hypot(xs[a] - xs[c], ys[a] - ys[c]) <= lim && Math.hypot(xs[b] - xs[c], ys[b] - ys[c]) <= lim;
    }
}

