package me.hapke.inkside;

import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * TexInk + HandFont: text and formulas come out as strokes, in a sensible box, in writing
 * order, never empty for something that has ink. With an argument (a PNG path) it also draws
 * the samples, to look at.
 */
public class TexInkTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        }
    }

    private static boolean finite(TexInk.Box b) {
        if (!Float.isFinite(b.w) || !Float.isFinite(b.h) || !Float.isFinite(b.d)) return false;
        for (float[] s : b.strokes) for (float v : s) if (!Float.isFinite(v)) return false;
        return true;
    }

    /** Every stroke point lies in the box (with a little slack for the handwriting's lean). */
    private static boolean inside(TexInk.Box b) {
        for (float[] s : b.strokes) {
            for (int i = 0; i + 1 < s.length; i += 2) {
                if (s[i] < -0.3f || s[i] > b.w + 0.3f) return false;
                if (s[i + 1] > b.h + 0.3f || s[i + 1] < -b.d - 0.3f) return false;
            }
        }
        return true;
    }

    static final String[] SAMPLES = {
            "text:Grover-Algorithmus: Suche in $\\sqrt{N}$ Schritten",
            "text:Übergänge, Größe, Maß",
            "|s\\rangle = \\frac{1}{\\sqrt{N}} \\sum_{x=0}^{N-1} |x\\rangle",
            "\\ket{\\psi} = \\alpha\\ket{0} + \\beta\\ket{1}",
            "\\braket{w|s} = \\sin\\theta",
            "U_s = 2\\ket{s}\\bra{s} - I",
            "\\int_0^\\infty e^{-x^2}\\,dx = \\frac{\\sqrt{\\pi}}{2}",
            "\\left( \\frac{a}{b} \\right)^2 \\neq \\frac{a^2}{b}",
            "H = \\frac{1}{\\sqrt 2}\\begin{pmatrix} 1 & 1 \\\\ 1 & -1 \\end{pmatrix}",
            "f(x) = \\begin{cases} x^2 & x \\ge 0 \\\\ -x & x < 0 \\end{cases}",
            "\\vec F = m \\vec a, \\quad \\hat n \\cdot \\vec v, \\quad \\bar x, \\dot q",
            "\\lim_{n \\to \\infty} \\left(1 + \\frac{1}{n}\\right)^n = e",
            "\\nabla \\times \\vec B = \\mu_0 \\vec J + \\mu_0\\varepsilon_0 \\frac{\\partial \\vec E}{\\partial t}",
            "\\sqrt[3]{x} \\approx 1.26, \\quad \\mathbb{R}, \\quad \\text{für alle } x \\in \\mathbb{R}",
            "\\unknowncommand{x} + \\mathrm{Tr}(\\rho) = 1",
    };

    public static void main(String[] args) throws Exception {
        String fontPath = "../assets/professor/handfont.txt";
        HandFont font;
        try (InputStreamReader r = new InputStreamReader(new FileInputStream(fontPath), StandardCharsets.UTF_8)) {
            font = HandFont.parse(r);
        }
        check(font.has('a') && font.has(0xE4) && font.has(0x3B1) && font.has(0x2211) && font.has(0x27E9),
                "font has Latin, umlauts, Greek, sums and kets");

        TexInk.Box[] boxes = new TexInk.Box[SAMPLES.length];
        for (int i = 0; i < SAMPLES.length; i++) {
            String s = SAMPLES[i];
            TexInk ink = new TexInk(font, 7);
            TexInk.Box b = s.startsWith("text:") ? ink.text(s.substring(5)) : ink.math(s);
            boxes[i] = b;
            check(!b.strokes.isEmpty(), "strokes for " + s);
            check(finite(b), "finite numbers for " + s);
            check(b.w > 1f && b.h > 0.5f, "a real box for " + s + " (" + b.w + " × " + b.h + ")");
            check(inside(b), "strokes inside the box for " + s);
        }

        // Same seed, same writing; another seed, slightly other writing.
        TexInk.Box a1 = new TexInk(font, 1).math("x^2"), a2 = new TexInk(font, 1).math("x^2"), a3 = new TexInk(font, 2).math("x^2");
        check(a1.strokes.get(0)[0] == a2.strokes.get(0)[0], "seeded: the same twice");
        check(a1.strokes.get(0)[0] != a3.strokes.get(0)[0], "another seed varies it");

        // Writing order: the numerator before the bar before the denominator.
        TexInk.Box f = new TexInk(font, 3).math("\\frac{a}{b}");
        List<float[]> st = f.strokes;
        check(st.size() >= 3, "fraction has a, bar, b");
        float firstY = st.get(0)[1], lastY = st.get(st.size() - 1)[1];
        check(firstY > lastY, "numerator written before denominator");

        // A superscript sits higher than its base; a subscript lower.
        TexInk.Box sup = new TexInk(font, 4).math("x^2");
        TexInk.Box sub = new TexInk(font, 4).math("x_2");
        check(sup.h > 1.0f, "superscript raises the box (" + sup.h + ")");
        check(sub.d > 0.15f, "subscript goes below the baseline (" + sub.d + ")");

        // Text lines stack downwards.
        TexInk.Box two = new TexInk(font, 5).text("eins\\\\zwei");
        check(two.d > 1.2f, "second line below the first (" + two.d + ")");

        // Unknown commands are written out, not lost.
        TexInk.Box unk = new TexInk(font, 6).math("\\foo");
        check(unk.strokes.size() >= 3, "unknown command written as its name");

        // Empty input: an empty box, no crash.
        check(new TexInk(font, 1).math("").strokes.isEmpty(), "empty formula");
        check(new TexInk(font, 1).math("\\frac{").w >= 0, "unfinished formula does not crash");
        check(new TexInk(font, 1).math("}}&&\\\\").w >= 0, "stray braces do not crash");
        check(new TexInk(font, 1).text("$x^2").w > 0, "unclosed $ in text");

        // What Professor answers really looked like: no dollar drawn for a delimiter, no
        // command written out by name, no "?" for a sign the font lacks.
        String[][] real = {
                {"math", "$T = [E] \\subseteq [D] = \\ker f \\cap U_2$"},
                {"math", "$B\\cup E=C$ Basis $\\Rightarrow$ l.u.$"},
                {"math", "$$\\dim V=\\dim\\ker f+\\dim fV$$"},
                {"math", "\\(x\\in U_1+T\\)"},
                {"math", "\\[ y=f(\\,\\square\\,) \\]"},
                {"math", "x \\text{ minimal} \\iff \\nexists\\, y\\in M:\\ y \\prec x"},
                {"math", "x \\text{ kleinstes} \\iff \\forall y\\in M\\setminus\\{x\\}:\\ x \\prec y"},
                {"math", "d \\in \\{\\,2,\\ 2\\sqrt{2}\\,\\} \\Rightarrow d \\ge 2 > \\sqrt{2}"},
                {"math", "A \\supseteq B \\supsetneq C,\\ a \\preceq b \\succ c,\\ a \\ll b,\\ x \\cong y \\simeq z"},
                {"math", "a \\nleq b,\\ a \\nequiv b,\\ p \\vdash q,\\ \\mathcal{M} \\models \\varphi,\\ \\top, \\bot"},
                {"math", "A \\Leftarrow B,\\ f: A \\hookrightarrow B,\\ a \\xrightarrow{f} b,\\ a \\equiv b \\pmod{n}"},
                {"math", "x \\coloneqq 3,\\ \\ell \\parallel g,\\ a \\mid b,\\ a \\nmid c,\\ \\vdots \\ddots \\qed"},
                {"math", "ℝ^n, ℕ, ℤ \\subseteq ℚ \\subset ℂ"},
                {"write", "Es fehlt: $t = $ (Teil aus $[C]$) $+$ (Teil aus $[E]$)"},
                {"write", "Ergebnis: $R_2$ Funktion \\\\ $\\Rightarrow$ nicht bijektiv"},
                {"write", "Also \\Rightarrow nicht injektiv, weil \\frac{1}{2} \\neq \\sqrt 2"},
                {"write", "Kosten: 5 \\$ und 50 \\% Rabatt"},
                {"write", "$$a^2+b^2=c^2$$ gilt"},
                {"write", "Mit \\(x \\in \\mathbb{R}\\) und \\vec v"},
        };
        List<TexInk.Box> all = new java.util.ArrayList<>(java.util.Arrays.asList(boxes));
        for (String[] r : real) {
            TexInk ink = new TexInk(font, 9);
            TexInk.Box b = r[0].equals("math") ? ink.math(r[1]) : ink.text(r[1]);
            all.add(b);
            String drawn = ink.drawn.toString();
            boolean wantsDollar = r[1].contains("\\$");
            check(wantsDollar || drawn.indexOf('$') < 0, "no $ drawn for " + r[1] + " (drew " + drawn + ")");
            check(drawn.indexOf(0xFFFD) < 0, "every sign in the font for " + r[1] + " (drew " + drawn + ")");
            check(ink.unknown.isEmpty(), "no command written out for " + r[1] + ": " + ink.unknown);
            check(drawn.indexOf('\\') < 0, "no backslash drawn for " + r[1] + " (drew " + drawn + ")");
            check(!b.strokes.isEmpty() && finite(b) && inside(b), "a sound box for " + r[1]);
        }
        // Commands outside the dollars in text are maths, with their arguments.
        TexInk tv = new TexInk(font, 3);
        tv.text("weil \\frac{1}{2} klein");
        check(!tv.drawn.toString().contains("frac"), "\\frac in text is a fraction (" + tv.drawn + ")");
        check(tv.drawn.toString().contains("klein"), "text after \\frac{1}{2} stays text (" + tv.drawn + ")");
        TexInk tr = new TexInk(font, 3);
        tr.text("A \\Rightarrow B");
        check(tr.drawn.toString().contains("\u21D2") && tr.drawn.toString().contains("B"), "\\Rightarrow in text (" + tr.drawn + ")");
        // An escaped dollar is still a dollar.
        TexInk td = new TexInk(font, 3);
        td.math("5\\$");
        check(td.drawn.toString().contains("$"), "\\$ draws a dollar (" + td.drawn + ")");
        check(TexInk.unwrapMath("$x$").equals("x") && TexInk.unwrapMath("$$x$$").equals("x")
                && TexInk.unwrapMath("\\[x\\]").equals("x") && TexInk.unwrapMath("\\(x\\)").equals("x")
                && TexInk.unwrapMath("$a$ und $b$").equals("$a$ und $b$"), "unwrapMath");

        if (args.length > 0) render(all.toArray(new TexInk.Box[0]), args[0]);
        if (failures > 0) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        System.out.println("TexInkTest: all passed");
    }

    private static void render(TexInk.Box[] boxes, String out) throws Exception {
        int scale = 34;
        int width = 1400, height = 0;
        for (TexInk.Box b : boxes) height += (int) ((b.h + b.d) * scale) + 30;
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(width, height + 20, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, width, height + 20);
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g.setStroke(new java.awt.BasicStroke(2.2f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
        int y = 20;
        for (TexInk.Box b : boxes) {
            int top = y;
            g.setColor(new java.awt.Color(230, 230, 240));
            g.drawRect(20, top, (int) (b.w * scale), (int) ((b.h + b.d) * scale));
            g.setColor(new java.awt.Color(40, 70, 160));
            for (float[] s : b.strokesTopDown()) {
                for (int i = 2; i + 1 < s.length; i += 2) {
                    g.drawLine(20 + (int) (s[i - 2] * scale), top + (int) (s[i - 1] * scale),
                            20 + (int) (s[i] * scale), top + (int) (s[i + 1] * scale));
                }
                if (s.length == 2) g.drawLine(20 + (int) (s[0] * scale), top + (int) (s[1] * scale), 20 + (int) (s[0] * scale), top + (int) (s[1] * scale));
            }
            y += (int) ((b.h + b.d) * scale) + 30;
        }
        javax.imageio.ImageIO.write(img, "png", new java.io.File(out));
    }
}
