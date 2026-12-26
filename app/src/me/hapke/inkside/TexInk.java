package me.hapke.inkside;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Lays out text and formulas as handwriting: every letter, symbol, fraction bar, root and
 * bracket becomes pen strokes in the order a person writes them (left to right; numerator,
 * bar, denominator; root sign, then what is under it). Professor mode draws them one by one.
 * <p>
 * The maths is a small part of LaTeX, enough for a lecture: letters, digits, Greek, operators
 * and relations, {@code ^ _}, {@code \frac \sqrt \left \right}, sums, products, integrals and
 * limits, accents ({@code \vec \hat \bar \dot \tilde}), {@code \text}, matrices
 * ({@code pmatrix bmatrix vmatrix matrix cases aligned}), bra-ket ({@code \ket \bra \braket}),
 * spacing. What it does not know is written out as its name, never dropped.
 * <p>
 * Units: the cap height of the letters is 1 at the top level. Boxes have their baseline at
 * y = 0 with y up; {@link Box#strokesTopDown} gives the strokes from the box's top left, y down.
 * Each glyph is slightly varied (size, tilt, place) by a seeded random source, so the same text
 * always comes out the same, and never quite like type.
 * <p>
 * Plain Java (no Android), unit-tested: see TexInkTest.
 */
final class TexInk {
    /** A laid out piece: width, height above the baseline, depth below it, and its strokes. */
    static final class Box {
        float w, h, d;
        final List<float[]> strokes = new ArrayList<>();

        /** Adds {@code b}'s strokes moved by (dx, dy), without changing this box's size. */
        void put(Box b, float dx, float dy) {
            for (float[] s : b.strokes) {
                float[] t = new float[s.length];
                for (int i = 0; i + 1 < s.length; i += 2) {
                    t[i] = s[i] + dx;
                    t[i + 1] = s[i + 1] + dy;
                }
                strokes.add(t);
            }
        }

        /** The strokes with (0, 0) at the box's top left and y going down. */
        List<float[]> strokesTopDown() {
            List<float[]> out = new ArrayList<>(strokes.size());
            for (float[] s : strokes) {
                float[] t = new float[s.length];
                for (int i = 0; i + 1 < s.length; i += 2) {
                    t[i] = s[i];
                    t[i + 1] = h - s[i + 1];
                }
                out.add(t);
            }
            return out;
        }
    }

    private static final int ORD = 0, BIN = 1, REL = 2, OP = 3, OPEN = 4, CLOSE = 5, PUNCT = 6, SPACE = 7;
    /** Height of the maths axis (fraction bars, the middle of + and =), in cap heights. */
    private static final float AXIS = 0.36f;
    /** Lines of text are this far apart, in cap heights. */
    static final float LINE_GAP = 1.75f;
    /** Handwriting leans a little to the right. */
    private static final float SLANT = 0.07f;

    private final HandFont font;
    /** For the tests: every glyph drawn, in order, and the commands written out by name. */
    final StringBuilder drawn = new StringBuilder();
    final List<String> unknown = new ArrayList<>();
    private final Random rng;
    private String src = "";
    private int pos;

    TexInk(HandFont font, long seed) {
        this.font = font;
        this.rng = new Random(seed);
    }

    // ---- entry points ---------------------------------------------------------------------

    /**
     * Plain text with {@code $…$} maths in it ({@code $$…$$}, {@code \(…\)} and {@code \[…\]} too);
     * {@code \\} (or a newline) starts a new line. A command outside the dollars
     * ({@code \Rightarrow Basis}) is maths all the same, never its name in letters.
     */
    Box text(String s) {
        List<Box> lines = new ArrayList<>();
        for (String line : splitTextLines(normalizeDollars(s == null ? "" : s))) lines.add(textLine(line.trim()));
        return stack(lines);
    }

    /**
     * A formula; {@code \\} at the top level starts a new line. Dollars around it are taken off
     * ({@code $x$}, {@code $$x$$}, {@code \(x\)}, {@code \[x\]}); with dollars inside it is text with
     * maths in it ({@code $a$ und $b$}), so a dollar sign is never drawn for a delimiter.
     */
    Box math(String tex) {
        tex = tex == null ? "" : tex.trim();
        String bare = unwrapMath(tex);
        if (hasDollar(bare)) return text(tex);
        tex = bare;
        src = tex;
        pos = 0;
        List<Box> lines = new ArrayList<>();
        while (true) {
            Box line = parseList(1f, true);
            lines.add(line);
            if (pos >= src.length()) break;
            if (src.startsWith("\\\\", pos)) {
                pos += 2;
                continue;
            }
            // A stray '}' or '&' at the top level: skip it and go on.
            pos++;
        }
        return stack(lines);
    }

    /** Index of the first unescaped '$' in {@code s} from {@code from}, or -1. */
    private static int dollar(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') i++;
            else if (c == '$') return i;
        }
        return -1;
    }

    private static boolean hasDollar(String s) {
        return dollar(s, 0) >= 0;
    }

    /** {@code $x$}, {@code $$x$$}, {@code \(x\)}, {@code \[x\]} → {@code x}; anything else as it is. */
    static String unwrapMath(String t) {
        t = t.trim();
        String[][] pairs = {{"$$", "$$"}, {"\\[", "\\]"}, {"\\(", "\\)"}, {"$", "$"}};
        for (String[] p : pairs) {
            if (t.length() >= p[0].length() + p[1].length() && t.startsWith(p[0]) && t.endsWith(p[1])
                    && !(p[1].equals("$") && t.endsWith("\\$"))) {
                String inner = t.substring(p[0].length(), t.length() - p[1].length());
                // "$a$ und $b$" is not one formula: the inside must not close and reopen.
                if (p[0].startsWith("$") && hasDollar(inner)) continue;
                return inner.trim();
            }
        }
        return t;
    }

    /** Text: {@code $$}, {@code \(} {@code \)} {@code \[} {@code \]} become plain {@code $} delimiters. */
    static String normalizeDollars(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            char n = i + 1 < s.length() ? s.charAt(i + 1) : 0;
            if (c == '\\' && (n == '(' || n == ')' || n == '[' || n == ']')) {
                out.append('$');
                i++;
            } else if (c == '\\' && n != 0) {
                out.append(c).append(n);
                i++;
            } else if (c == '$' && n == '$') {
                out.append('$');
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static List<String> splitTextLines(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inMath = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '$') {
                cur.append("\\$");
                i++;
                continue;
            }
            if (c == '$') inMath = !inMath;
            if (!inMath && (c == '\n' || (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '\\'))) {
                out.add(cur.toString());
                cur.setLength(0);
                if (c == '\\') i++;
                continue;
            }
            cur.append(c);
        }
        out.add(cur.toString());
        return out;
    }

    private Box stack(List<Box> lines) {
        Box out = new Box();
        if (lines.isEmpty()) return out;
        float y = 0;
        for (int i = 0; i < lines.size(); i++) {
            Box l = lines.get(i);
            if (i > 0) y -= Math.max(LINE_GAP, lines.get(i - 1).d + l.h + 0.5f);
            out.put(l, 0, y);
            out.w = Math.max(out.w, l.w);
            if (i == 0) out.h = l.h;
            out.d = Math.max(out.d, -y + l.d);
        }
        return out;
    }

    private Box textLine(String line) {
        Box out = new Box();
        int i = 0;
        StringBuilder plain = new StringBuilder();
        while (i <= line.length()) {
            boolean end = i == line.length();
            char c = end ? 0 : line.charAt(i);
            if (!end && c == '\\' && i + 1 < line.length() && !Character.isLetter(line.charAt(i + 1))) {
                // \$ \% \& \# \_ \{ \}: the sign itself; \, \; \: \! \  : a little space or none.
                char n = line.charAt(i + 1);
                if (n == ',' || n == ';' || n == ':' || n == ' ') plain.append(' ');
                else if (n != '!') plain.append(n);
                i += 2;
                continue;
            }
            if (!end && c == '\\' && i + 1 < line.length()) {
                // A command outside the dollars: maths up to the end of it (its arguments, scripts).
                append(out, plainText(plain.toString(), 1f), 0f);
                plain.setLength(0);
                int stop = commandEnd(line, i);
                append(out, inlineMath(line.substring(i, stop)), 0.08f);
                i = stop;
                continue;
            }
            if (end || c == '$') {
                append(out, plainText(plain.toString(), 1f), 0f);
                plain.setLength(0);
                if (end) break;
                int close = dollar(line, i + 1);
                if (close < 0) close = line.length();
                append(out, inlineMath(line.substring(i + 1, close)), 0.08f);
                i = close + 1;
                continue;
            }
            plain.append(c);
            i++;
        }
        return out;
    }

    private Box inlineMath(String tex) {
        String saveSrc = src;
        int savePos = pos;
        src = tex;
        pos = 0;
        Box m = parseList(1f, true);
        src = saveSrc;
        pos = savePos;
        return m;
    }

    /**
     * Where a command written in plain text ends: its name, then any {…} / […] arguments and
     * ^ _ scripts right after it ({@code \frac{a}{b}}, {@code \sum_{i=1}^n}, {@code \vec v}).
     */
    private static int commandEnd(String line, int i) {
        int n = line.length();
        int j = i + 1;
        while (j < n && Character.isLetter(line.charAt(j))) j++;
        String name = line.substring(i + 1, j);
        boolean takesBareArg = ARG_COMMANDS.contains(name);
        while (j < n) {
            char c = line.charAt(j);
            if (c == '{' || c == '[') {
                char close = c == '{' ? '}' : ']';
                int depth = 0, k = j;
                for (; k < n; k++) {
                    char d = line.charAt(k);
                    if (d == '\\') {
                        k++;
                        continue;
                    }
                    if (d == c) depth++;
                    else if (d == close && --depth == 0) break;
                }
                j = Math.min(n, k + 1);
                takesBareArg = false;
                continue;
            }
            if (c == '^' || c == '_') {
                j++;
                if (j < n && line.charAt(j) == '\\') {
                    j++;
                    while (j < n && Character.isLetter(line.charAt(j))) j++;
                } else if (j < n && line.charAt(j) != '{') {
                    j++;
                }
                continue;
            }
            if (takesBareArg && c == ' ' && j + 1 < n && line.charAt(j + 1) != ' ') {
                // "\vec v": one letter (or command) after a space is its argument.
                int k = j + 1;
                if (line.charAt(k) == '\\') {
                    k++;
                    while (k < n && Character.isLetter(line.charAt(k))) k++;
                } else {
                    k++;
                }
                j = k;
                takesBareArg = false;
                continue;
            }
            break;
        }
        return j;
    }

    /** Commands that take an argument, so "\vec v" in plain text keeps its v. */
    private static final java.util.Set<String> ARG_COMMANDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "vec", "hat", "bar", "dot", "ddot", "tilde", "sqrt", "mathbb", "mathcal", "ket", "bra", "overline",
            "underline", "widehat", "widetilde", "boxed", "not", "mathbf", "mathrm", "check", "breve"));

    // ---- glyphs ---------------------------------------------------------------------------

    /** One glyph at size {@code s}, a little varied as by hand. */
    private Box glyph(int cp, float s) {
        HandFont.Glyph g = font.glyph(cp);
        drawn.appendCodePoint(g != null && g == font.glyph('?') && cp != '?' ? 0xFFFD : cp);
        Box b = new Box();
        if (g == null) {
            b.w = 0.5f * s;
            return b;
        }
        float scale = s * (1f + (rng.nextFloat() - 0.5f) * 0.07f);
        float rot = (rng.nextFloat() - 0.5f) * 0.06f;
        float dy = (rng.nextFloat() - 0.5f) * 0.045f * s;
        float dx = (rng.nextFloat() - 0.5f) * 0.03f * s;
        float cos = (float) Math.cos(rot), sin = (float) Math.sin(rot);
        float minY = 0, maxY = 0;
        for (float[] st : g.strokes) {
            float[] t = new float[st.length];
            for (int i = 0; i + 1 < st.length; i += 2) {
                float x = st[i] - g.advance / 2f, y = st[i + 1] - 0.4f;
                float rx = x * cos - y * sin, ry = x * sin + y * cos;
                x = (rx + g.advance / 2f) * scale + dx;
                y = (ry + 0.4f) * scale + dy;
                x += y * SLANT;
                t[i] = x;
                t[i + 1] = y;
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
            }
            b.strokes.add(t);
        }
        b.w = g.advance * s;
        b.h = Math.max(maxY, 0f);
        b.d = Math.max(-minY, 0f);
        return b;
    }

    /** A glyph sized to span from {@code bottom} to {@code top} (big operators), centred in its advance. */
    private Box glyphSpanning(int cp, float bottom, float top, float widthScale) {
        HandFont.Glyph g = font.glyph(cp);
        Box b = new Box();
        if (g == null || g.strokes.length == 0) return b;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE, minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        for (float[] st : g.strokes) {
            for (int i = 0; i + 1 < st.length; i += 2) {
                minX = Math.min(minX, st[i]);
                maxX = Math.max(maxX, st[i]);
                minY = Math.min(minY, st[i + 1]);
                maxY = Math.max(maxY, st[i + 1]);
            }
        }
        float k = (top - bottom) / Math.max(1e-3f, maxY - minY);
        float kx = k * widthScale;
        float pad = 0.12f * (top - bottom) / 1.6f;
        for (float[] st : g.strokes) {
            float[] t = new float[st.length];
            for (int i = 0; i + 1 < st.length; i += 2) {
                t[i] = pad + (st[i] - minX) * kx;
                t[i + 1] = bottom + (st[i + 1] - minY) * k;
            }
            b.strokes.add(t);
        }
        b.w = (maxX - minX) * kx + 2 * pad;
        b.h = Math.max(top, 0);
        b.d = Math.max(-bottom, 0);
        return b;
    }

    /** Upright text at size {@code s} (in a formula: \text, function names). */
    private Box plainText(String t, float s) {
        Box out = new Box();
        for (int i = 0; i < t.length(); ) {
            int cp = t.codePointAt(i);
            i += Character.charCount(cp);
            append(out, charBox(cp, s), 0f);
        }
        return out;
    }

    /** Puts {@code b} after what {@code out} has, {@code gap} (in its size) apart. */
    private static void append(Box out, Box b, float gap) {
        float x = out.w + (out.strokes.isEmpty() && out.w == 0 ? 0 : gap);
        out.put(b, x, 0);
        out.w = x + b.w;
        out.h = Math.max(out.h, b.h);
        out.d = Math.max(out.d, b.d);
    }

    // ---- maths: lists and atoms -----------------------------------------------------------

    private static final class Atom {
        Box box;
        int kind;
        /** Scripts go under and over (sums, limits, underbraces) instead of to the side. */
        boolean limits;

        Atom(Box box, int kind) {
            this.box = box;
            this.kind = kind;
        }
    }

    private boolean atEnd() {
        return pos >= src.length();
    }

    private char peek() {
        return pos < src.length() ? src.charAt(pos) : 0;
    }

    private void skipSpaces() {
        while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) pos++;
    }

    /** Atoms up to a '}', '&', "\\", \right, \end or the end. {@code top}: "\\" ends it too. */
    private Box parseList(float s, boolean top) {
        List<Atom> atoms = new ArrayList<>();
        while (true) {
            skipSpaces();
            if (atEnd()) break;
            char c = peek();
            if (c == '}' || c == '&') break;
            if (src.startsWith("\\\\", pos)) break;
            if (src.startsWith("\\right", pos) && !Character.isLetter(charAt(pos + 6))) break;
            if (src.startsWith("\\end", pos) && !Character.isLetter(charAt(pos + 4))) break;
            if (c == '^' || c == '_') {
                // A script with nothing before it: on an empty base.
                atoms.add(new Atom(new Box(), ORD));
                scripts(atoms.get(atoms.size() - 1), s);
                continue;
            }
            Atom a = parseAtom(s);
            if (a == null) continue;
            scripts(a, s);
            atoms.add(a);
        }
        return join(atoms, s);
    }

    private char charAt(int i) {
        return i >= 0 && i < src.length() ? src.charAt(i) : 0;
    }

    /** Lays atoms side by side, with TeX's spacing between operators and relations. */
    private Box join(List<Atom> atoms, float s) {
        Box out = new Box();
        int prev = -1;
        float k = s < 0.8f ? 0.5f : 1f;
        for (int i = 0; i < atoms.size(); i++) {
            Atom a = atoms.get(i);
            int kind = a.kind;
            // A minus or plus that starts something is a sign, not an operation.
            if (kind == BIN && (prev == -1 || prev == BIN || prev == REL || prev == OPEN || prev == PUNCT || prev == OP)) {
                kind = ORD;
            }
            float gap = 0;
            if (prev != -1) {
                if (kind == REL || prev == REL) gap = 0.32f * s * k;
                else if (kind == BIN || prev == BIN) gap = 0.24f * s * k;
                else if (prev == PUNCT) gap = 0.2f * s;
                // "ker f", "dim V": by hand a word gap, so the name does not run into the letter.
                else if (prev == OP && kind == ORD) gap = 0.24f * s;
                else if (prev == OP && kind != CLOSE && kind != PUNCT) gap = 0.12f * s;
                else if (kind == OP && prev != OPEN) gap = 0.12f * s;
            }
            float x = out.w + gap;
            out.put(a.box, x, 0);
            out.w = x + a.box.w;
            out.h = Math.max(out.h, a.box.h);
            out.d = Math.max(out.d, a.box.d);
            if (kind != SPACE) prev = kind;
        }
        return out;
    }

    /** ^ and _ after an atom: its scripts, to the side or (limits) under and over. */
    private void scripts(Atom a, float s) {
        Box sup = null, sub = null;
        while (true) {
            skipSpaces();
            char c = peek();
            if (c == '^' && sup == null) {
                pos++;
                sup = parseArg(scriptSize(s));
            } else if (c == '_' && sub == null) {
                pos++;
                sub = parseArg(scriptSize(s));
            } else if (c == '\'' && sup == null && sub == null) {
                // f' : the prime right after the letter, at its top.
                pos++;
                Box p = glyph(0x2032, s);
                Box nb = copy(a.box);
                append(nb, p, 0.03f * s);
                a.box = nb;
            } else {
                break;
            }
        }
        if (sup == null && sub == null) return;
        Box base = a.box;
        Box out = new Box();
        if (a.limits) {
            float w = Math.max(base.w, Math.max(sup != null ? sup.w : 0, sub != null ? sub.w : 0));
            if (sup != null) {
                out.put(sup, (w - sup.w) / 2, base.h + 0.15f * s + sup.d);
                out.h = base.h + 0.15f * s + sup.d + sup.h;
            }
            out.put(base, (w - base.w) / 2, 0);
            if (sub != null) {
                out.put(sub, (w - sub.w) / 2, -(base.d + 0.15f * s + sub.h));
                out.d = base.d + 0.15f * s + sub.h + sub.d;
            }
            out.w = w;
            out.h = Math.max(out.h, base.h);
            out.d = Math.max(out.d, base.d);
            a.box = out;
            return;
        }
        out.put(base, 0, 0);
        out.w = base.w;
        out.h = base.h;
        out.d = base.d;
        float x = base.w + 0.04f * s;
        float supShift = Math.max(0.5f * s, base.h - 0.35f * s);
        float subShift = Math.max(0.22f * s, base.d + 0.12f * s);
        if (sup != null && sub != null) {
            // Apart enough that they do not touch.
            float clash = (supShift - sup.d) - (sub.h - subShift);
            if (clash < 0.2f * s) subShift += 0.2f * s - clash;
        }
        float w = 0;
        if (sup != null) {
            out.put(sup, x, supShift);
            out.h = Math.max(out.h, supShift + sup.h);
            w = sup.w;
        }
        if (sub != null) {
            out.put(sub, x, -subShift);
            out.d = Math.max(out.d, subShift + sub.d);
            w = Math.max(w, sub.w);
        }
        out.w = x + w + 0.04f * s;
        a.box = out;
    }

    private static float scriptSize(float s) {
        return Math.max(0.42f, s * 0.68f);
    }

    /** One argument: a {…} group, a command, or a single character. */
    private Box parseArg(float s) {
        skipSpaces();
        if (atEnd()) return new Box();
        if (peek() == '{') {
            pos++;
            Box b = parseList(s, false);
            if (peek() == '}') pos++;
            return b;
        }
        Atom a = parseAtom(s);
        return a != null ? a.box : new Box();
    }

    /** The raw text of a {…} argument (\text, \mathrm, environment names). */
    private String rawArg() {
        skipSpaces();
        if (atEnd()) return "";
        if (peek() != '{') {
            int cp = src.codePointAt(pos);
            pos += Character.charCount(cp);
            return new String(Character.toChars(cp));
        }
        int depth = 0;
        int start = pos + 1;
        for (int i = pos; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) {
                pos = i + 1;
                return src.substring(start, i);
            }
        }
        pos = src.length();
        return src.substring(Math.min(start, src.length()));
    }

    private Atom parseAtom(float s) {
        skipSpaces();
        if (atEnd()) return null;
        char c = peek();
        if (c == '{') {
            pos++;
            Box b = parseList(s, false);
            if (peek() == '}') pos++;
            return new Atom(b, ORD);
        }
        if (c == '\\') return command(s);
        int cp = src.codePointAt(pos);
        pos += Character.charCount(cp);
        if (cp == '~') return space(0.3f * s);
        return symbolAtom(cp, s);
    }

    private Atom symbolAtom(int cp, float s) {
        int kind = ORD;
        switch (cp) {
            case '-':
                cp = 0x2212;
                kind = BIN;
                break;
            case '+': case '*': case 0xB1: case 0x2213: case 0xD7: case 0x22C5: case 0x2297: case 0x2295:
            case 0x2218: case 0x222A: case 0x2229: case 0x2227: case 0x2228:
                kind = BIN;
                if (cp == '*') cp = 0x22C5;
                break;
            case '=': case '<': case '>': case ':': case 0x2264: case 0x2265: case 0x2260: case 0x2261:
            case 0x2248: case 0x223C: case 0x221D: case 0x2192: case 0x2190: case 0x21D2: case 0x21D4:
            case 0x2194: case 0x21A6: case 0x2208: case 0x2209: case 0x2282: case 0x2283: case 0x2286:
            case 0x22A5:
                kind = REL;
                break;
            case ',': case ';':
                kind = PUNCT;
                break;
            case '(': case '[':
                kind = OPEN;
                break;
            case ')': case ']': case '!': case '?':
                kind = CLOSE;
                break;
            default:
                break;
        }
        return new Atom(charBox(cp, s), kind);
    }

    private Atom space(float w) {
        Box b = new Box();
        b.w = w;
        return new Atom(b, SPACE);
    }

    // ---- commands -------------------------------------------------------------------------

    private static final Map<String, Integer> SYMBOLS = new HashMap<>();
    private static final Map<String, Integer> KINDS = new HashMap<>();

    private static void sym(int kind, int cp, String... names) {
        for (String n : names) {
            SYMBOLS.put(n, cp);
            KINDS.put(n, kind);
        }
    }

    static {
        String[] lower = {"alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa",
                "lambda", "mu", "nu", "xi", "omicron", "pi", "rho", "sigma", "tau", "upsilon", "phi", "chi", "psi", "omega"};
        int[] lowerCp = {0x3B1, 0x3B2, 0x3B3, 0x3B4, 0x3B5, 0x3B6, 0x3B7, 0x3B8, 0x3B9, 0x3BA, 0x3BB, 0x3BC, 0x3BD,
                0x3BE, 0x3BF, 0x3C0, 0x3C1, 0x3C3, 0x3C4, 0x3C5, 0x3C6, 0x3C7, 0x3C8, 0x3C9};
        for (int i = 0; i < lower.length; i++) {
            sym(ORD, lowerCp[i], lower[i]);
            String up = Character.toUpperCase(lower[i].charAt(0)) + lower[i].substring(1);
            sym(ORD, lowerCp[i] - 0x20, up);
        }
        sym(ORD, 0x3B5, "varepsilon");
        sym(ORD, 0x3C6, "varphi");
        sym(ORD, 0x3B8, "vartheta");
        sym(ORD, 0x3C1, "varrho");
        sym(ORD, 0x3C3, "varsigma");
        sym(ORD, 0x3C0, "varpi");
        sym(BIN, 0x22C5, "cdot", "bullet");
        sym(BIN, 0xD7, "times");
        sym(BIN, 0xB1, "pm");
        sym(BIN, 0x2213, "mp");
        sym(BIN, 0x2297, "otimes");
        sym(BIN, 0x2295, "oplus");
        sym(BIN, 0x2218, "circ");
        sym(BIN, 0x222A, "cup");
        sym(BIN, 0x2229, "cap");
        sym(BIN, 0x2227, "land", "wedge");
        sym(BIN, 0x2228, "lor", "vee");
        sym(BIN, 0xF7, "div");
        sym(BIN, 0x2216, "setminus", "smallsetminus");
        sym(ORD, '\\', "backslash");
        sym(BIN, 0x2217, "ast");
        sym(BIN, 0x22C6, "star");
        sym(BIN, 0x2296, "ominus");
        sym(BIN, 0x2299, "odot");
        sym(BIN, 0x2298, "oslash");
        sym(BIN, 0x2293, "sqcap");
        sym(BIN, 0x2294, "sqcup");
        sym(BIN, 0x2210, "amalg");
        sym(BIN, 0x22BB, "veebar", "xor");
        sym(BIN, 0x2021, "ddagger");
        sym(BIN, 0x25CB, "bigcirc");
        sym(REL, 0x2287, "supseteq", "supseteqq");
        sym(REL, 0x228A, "subsetneq", "subsetneqq", "varsubsetneq");
        sym(REL, 0x228B, "supsetneq", "supsetneqq", "varsupsetneq");
        sym(REL, 0x2284, "nsubset");
        sym(REL, 0x2285, "nsupset");
        sym(REL, 0x2288, "nsubseteq");
        sym(REL, 0x220B, "ni", "owns");
        sym(REL, 0x227A, "prec");
        sym(REL, 0x227B, "succ");
        sym(REL, 0x227C, "preceq", "preccurlyeq", "preceqq");
        sym(REL, 0x227D, "succeq", "succcurlyeq", "succeqq");
        sym(REL, 0x226A, "ll");
        sym(REL, 0x226B, "gg");
        sym(REL, 0x2264, "leqq");
        sym(REL, 0x2265, "geqq");
        sym(REL, 0x2245, "cong");
        sym(REL, 0x2243, "simeq");
        sym(REL, 0x2254, "coloneqq", "coloneq", "defeq");
        sym(REL, 0x225C, "triangleq", "eqdef");
        sym(REL, 0x2225, "parallel");
        sym(REL, 0x2226, "nparallel");
        sym(REL, 0x2224, "nmid");
        sym(REL, 0x22A2, "vdash");
        sym(REL, 0x22A8, "models", "vDash");
        sym(REL, 0x21D0, "Leftarrow", "Longleftarrow", "impliedby");
        sym(REL, 0x21D1, "Uparrow");
        sym(REL, 0x21D3, "Downarrow");
        sym(REL, 0x2195, "updownarrow");
        sym(REL, 0x21AA, "hookrightarrow", "embeds");
        sym(REL, 0x21CC, "rightleftharpoons", "leftrightharpoons");
        sym(REL, 0x2197, "nearrow");
        sym(REL, 0x2198, "searrow");
        sym(REL, 0x21C0, "rightharpoonup");
        sym(REL, 0x21DD, "leadsto", "rightsquigarrow");
        sym(REL, 0x21A6, "longmapsto");
        sym(REL, 0x22A5, "bot");
        sym(ORD, 0x22A4, "top");
        sym(ORD, 0x2204, "nexists");
        sym(ORD, 0x2235, "because");
        sym(ORD, 0x25A1, "square", "Box");
        sym(ORD, 0x220E, "blacksquare", "qed", "QED");
        sym(ORD, 0x25B3, "triangle", "bigtriangleup", "vartriangle");
        sym(ORD, 0x22EE, "vdots");
        sym(ORD, 0x22F1, "ddots");
        sym(ORD, 0x2113, "ell");
        sym(ORD, 0x2713, "checkmark");
        sym(ORD, 0x2717, "crossmark", "xmark");
        sym(ORD, 0x2300, "diameter");
        sym(ORD, 0x2026, "dotsc", "dotso", "mathellipsis", "textellipsis");
        sym(ORD, 0x22EF, "dotsb", "dotsm", "dotsi");
        sym(BIN, 0x22C5, "cdotp");
        sym(OPEN, '[', "lbrack");
        sym(CLOSE, ']', "rbrack");
        sym(OPEN, '(', "lparen");
        sym(CLOSE, ')', "rparen");
        sym(PUNCT, ':', "colon");
        sym(ORD, 'i', "imath");
        sym(ORD, 'j', "jmath");
        sym(ORD, 0xA7, "S");
        sym(ORD, 0xB6, "P");
        sym(ORD, 0x20AC, "euro");
        sym(ORD, 0xB0, "textdegree");
        sym(REL, 0x2192, "to", "rightarrow", "longrightarrow");
        sym(REL, 0x2190, "leftarrow", "gets", "longleftarrow");
        sym(REL, 0x21D2, "Rightarrow", "implies", "Longrightarrow");
        sym(REL, 0x21D4, "Leftrightarrow", "iff", "Longleftrightarrow");
        sym(REL, 0x2194, "leftrightarrow");
        sym(REL, 0x21A6, "mapsto");
        sym(REL, 0x2191, "uparrow");
        sym(REL, 0x2193, "downarrow");
        sym(REL, 0x2264, "le", "leq", "leqslant");
        sym(REL, 0x2265, "ge", "geq", "geqslant");
        sym(REL, 0x2260, "ne", "neq");
        sym(REL, 0x2248, "approx");
        sym(REL, 0x223C, "sim");
        sym(REL, 0x2261, "equiv");
        sym(REL, 0x221D, "propto");
        sym(REL, 0x2208, "in");
        sym(REL, 0x2209, "notin");
        sym(REL, 0x2282, "subset");
        sym(REL, 0x2286, "subseteq");
        sym(REL, 0x2283, "supset");
        sym(REL, 0x22A5, "perp");
        sym(REL, 0x2223, "mid");
        sym(ORD, 0x221E, "infty");
        sym(ORD, 0x2202, "partial");
        sym(ORD, 0x2207, "nabla");
        sym(ORD, 0x2200, "forall");
        sym(ORD, 0x2203, "exists");
        sym(ORD, 0x2205, "emptyset", "varnothing");
        sym(ORD, 0x2020, "dagger");
        sym(ORD, 0x210F, "hbar");
        sym(ORD, 0x2026, "ldots", "dots");
        sym(ORD, 0x22EF, "cdots");
        sym(ORD, 0x2220, "angle");
        sym(ORD, 0x2234, "therefore");
        sym(ORD, 0xAC, "neg", "lnot");
        sym(ORD, 0x2032, "prime");
        sym(ORD, 0x2135, "aleph");
        sym(ORD, '|', "vert", "lvert", "rvert");
        sym(ORD, 0x2016, "Vert", "lVert", "rVert", "|");
        sym(OPEN, 0x27E8, "langle");
        sym(CLOSE, 0x27E9, "rangle");
        sym(OPEN, '{', "{", "lbrace");
        sym(CLOSE, '}', "}", "rbrace");
        sym(ORD, '$', "$");
        sym(ORD, '%', "%");
        sym(ORD, '&', "&");
        sym(ORD, '#', "#");
        sym(ORD, '_', "_");
        sym(ORD, 0xB0, "degree");
    }

    private static final java.util.Set<String> FUNCTIONS = new java.util.HashSet<>(java.util.Arrays.asList(
            "sin", "cos", "tan", "cot", "sec", "csc", "arcsin", "arccos", "arctan", "sinh", "cosh", "tanh",
            "log", "ln", "lg", "exp", "det", "dim", "ker", "deg", "arg", "gcd", "Pr", "Re", "Im", "tr", "Tr", "rank",
            "sgn", "mod"));
    private static final java.util.Set<String> LIMIT_FUNCTIONS = new java.util.HashSet<>(java.util.Arrays.asList(
            "lim", "max", "min", "sup", "inf", "limsup", "liminf", "argmax", "argmin"));

    private Atom command(float s) {
        pos++; // the backslash
        if (atEnd()) return null;
        String name;
        if (Character.isLetter(peek())) {
            int st = pos;
            while (pos < src.length() && Character.isLetter(src.charAt(pos))) pos++;
            name = src.substring(st, pos);
        } else {
            name = String.valueOf(peek());
            pos++;
        }
        switch (name) {
            case ",": return space(0.17f * s);
            case ":": case ">": return space(0.22f * s);
            case ";": return space(0.28f * s);
            case "!": return space(-0.12f * s);
            case " ": return space(0.3f * s);
            case "quad": return space(1f * s);
            case "qquad": return space(2f * s);
            case "frac": case "dfrac": case "tfrac": case "cfrac":
                return new Atom(fraction(parseArg(fracSize(s)), parseArg(fracSize(s)), s, true), ORD);
            case "binom": case "dbinom": case "tbinom": {
                Box f = fraction(parseArg(fracSize(s)), parseArg(fracSize(s)), s, false);
                return new Atom(fenced("(", f, ")", s), ORD);
            }
            case "sqrt":
                return new Atom(sqrt(s), ORD);
            case "left":
                return new Atom(leftRight(s), ORD);
            case "big": case "Big": case "bigg": case "Bigg":
            case "bigl": case "Bigl": case "biggl": case "Biggl":
            case "bigr": case "Bigr": case "biggr": case "Biggr":
            case "bigm": case "Bigm": {
                float k = name.startsWith("Bigg") ? 2.4f : name.startsWith("bigg") ? 2f : name.startsWith("Big") ? 1.6f : 1.25f;
                String d = delimiterToken();
                Box sized = delimiter(d, (0.5f + AXIS) * k * s, (0.5f - AXIS + 0.2f) * k * s, s);
                return new Atom(sized, name.endsWith("l") ? OPEN : name.endsWith("r") ? CLOSE : ORD);
            }
            case "text": case "textrm": case "textit": case "textbf": case "textsf": case "texttt": case "mbox":
            case "mathrm": case "mathit": case "mathsf": case "mathtt": case "mathbf": case "boldsymbol":
            case "bm": case "operatorname": case "mathcal": case "mathscr": case "mathfrak": case "textup": {
                String raw = rawArg();
                if (name.startsWith("text") || name.equals("mbox")) return new Atom(textWithMath(raw, s), ORD);
                return new Atom(subFormula(raw, s), name.equals("operatorname") ? OP : ORD);
            }
            case "mathbb": case "Bbb": case "mathds":
                return new Atom(blackboard(subFormula(rawArg(), s), s), ORD);
            case "sum": return bigOp(0x2211, s, true);
            case "prod": return bigOp(0x220F, s, true);
            case "coprod": return bigOp(0x2210, s, true);
            case "bigcup": return bigOp(0x222A, s, true);
            case "bigcap": return bigOp(0x2229, s, true);
            case "bigoplus": return bigOp(0x2295, s, true);
            case "bigotimes": return bigOp(0x2297, s, true);
            case "int": return integral(s, 1);
            case "iint": return integral(s, 2);
            case "iiint": return integral(s, 3);
            case "oint": {
                Atom a = integral(s, 1);
                Box ring = ellipse(a.box.w / 2, AXIS * s, 0.16f * s, 0.16f * s);
                a.box.put(ring, 0, 0);
                return a;
            }
            case "vec": case "overrightarrow": return new Atom(accent(parseArg(s), "vec", s), ORD);
            case "hat": case "widehat": return new Atom(accent(parseArg(s), "hat", s), ORD);
            case "bar": case "overline": return new Atom(accent(parseArg(s), "bar", s), ORD);
            case "underline": return new Atom(accent(parseArg(s), "under", s), ORD);
            case "dot": return new Atom(accent(parseArg(s), "dot", s), ORD);
            case "ddot": return new Atom(accent(parseArg(s), "ddot", s), ORD);
            case "tilde": case "widetilde": return new Atom(accent(parseArg(s), "tilde", s), ORD);
            case "boxed": case "fbox": {
                Box b = parseArg(s);
                return new Atom(boxed(b, s), ORD);
            }
            case "cancel": case "bcancel": case "xcancel": {
                Box b = parseArg(s);
                Box out = copy(b);
                out.strokes.add(new float[]{0, -b.d, b.w, b.h});
                return new Atom(out, ORD);
            }
            case "overbrace": case "underbrace": {
                Box b = parseArg(s);
                Atom a = new Atom(brace(b, name.equals("overbrace"), s), ORD);
                a.limits = true;
                return a;
            }
            case "overset": case "stackrel": case "underset": {
                Box over = parseArg(scriptSize(s));
                Box base = parseArg(s);
                boolean under = name.equals("underset");
                Box out = new Box();
                float w = Math.max(over.w, base.w);
                out.put(base, (w - base.w) / 2, 0);
                if (under) out.put(over, (w - over.w) / 2, -(base.d + 0.12f * s + over.h));
                else out.put(over, (w - over.w) / 2, base.h + 0.12f * s + over.d);
                out.w = w;
                out.h = under ? base.h : base.h + 0.12f * s + over.d + over.h;
                out.d = under ? base.d + 0.12f * s + over.h + over.d : base.d;
                return new Atom(out, name.equals("stackrel") || name.equals("overset") ? REL : ORD);
            }
            case "ket": return new Atom(fenced("|", parseArg(s), "⟩", s), ORD);
            case "bra": return new Atom(fenced("⟨", parseArg(s), "|", s), ORD);
            case "braket": {
                String raw = rawArg();
                return new Atom(fenced("⟨", subFormula(raw.replace("|", "\\,|\\,"), s), "⟩", s), ORD);
            }
            case "begin":
                return new Atom(environment(rawArg(), s), ORD);
            case "color": case "textcolor": {
                if (name.equals("color")) {
                    rawArg();
                    return null;
                }
                rawArg();
                return new Atom(parseArg(s), ORD);
            }
            case "displaystyle": case "textstyle": case "limits": case "nolimits": case "mathstrut": case "strut":
            case "nonumber": case "notag": case "label": case "hline": case "middle": case "phantom":
                if (name.equals("label") || name.equals("phantom")) rawArg();
                return null;
            case "bmod": return new Atom(plainText("mod", s), BIN);
            case "pmod": case "mod": {
                if (name.equals("mod")) {
                    Box out = new Box();
                    append(out, space(0.6f * s).box, 0f);
                    append(out, plainText("mod", s), 0f);
                    out.w += 0.3f * s;
                    return new Atom(out, ORD);
                }
                Box inner = new Box();
                append(inner, plainText("mod", s), 0f);
                append(inner, parseArg(s), 0.3f * s);
                Box out = new Box();
                out.w = 0.4f * s;
                append(out, fenced("(", inner, ")", s), 0f);
                return new Atom(out, ORD);
            }
            case "xrightarrow": case "xleftarrow": case "xRightarrow": case "xLeftarrow":
            case "xleftrightarrow": case "xLeftrightarrow": case "xmapsto": {
                if (peek() == '[') skipBracket();
                Box label = parseArg(scriptSize(s));
                int cp = name.equals("xrightarrow") ? 0x2192 : name.equals("xleftarrow") ? 0x2190
                        : name.equals("xRightarrow") ? 0x21D2 : name.equals("xLeftarrow") ? 0x21D0
                        : name.equals("xmapsto") ? 0x21A6 : name.equals("xLeftrightarrow") ? 0x21D4 : 0x2194;
                Box arrow = glyph(cp, s);
                float w = Math.max(arrow.w, label.w + 0.3f * s);
                Box out = new Box();
                out.put(arrow, (w - arrow.w) / 2, 0);
                float base = arrow.h + 0.08f * s + label.d;
                out.put(label, (w - label.w) / 2, base);
                out.w = w;
                out.h = base + label.h;
                out.d = arrow.d;
                return new Atom(out, REL);
            }
            case "hspace": case "hskip": case "kern": case "mkern": case "hphantom": {
                if (name.startsWith("h") && peek() == '*') pos++;
                rawArg();
                return space(0.5f * s);
            }
            case "vspace": case "vphantom": case "smallskip": case "medskip": case "bigskip": case "newline":
            case "noindent": case "centering": case "allowbreak": case "nobreak": case "par":
                if (name.startsWith("v")) {
                    if (peek() == '*') pos++;
                    rawArg();
                }
                return null;
            case "enspace": return space(0.5f * s);
            case "thinspace": return space(0.17f * s);
            case "medspace": return space(0.22f * s);
            case "thickspace": return space(0.28f * s);
            case "negthinspace": case "negmedspace": case "negthickspace": return space(-0.12f * s);
            case "ensuremath": case "mathord": case "mathnormal": case "mathop": case "mathbin": case "mathrel":
            case "mathopen": case "mathclose": case "mathpunct": case "mathinner": case "unicode": {
                Box b = parseArg(s);
                int kind = name.equals("mathbin") ? BIN : name.equals("mathrel") ? REL : name.equals("mathop") ? OP
                        : name.equals("mathopen") ? OPEN : name.equals("mathclose") ? CLOSE
                        : name.equals("mathpunct") ? PUNCT : ORD;
                return new Atom(b, kind);
            }
            case "tag": {
                Box t = textWithMath(rawArg(), s);
                Box out = new Box();
                out.w = 1f * s;
                append(out, fenced("(", t, ")", s), 0f);
                return new Atom(out, ORD);
            }
            case "check": case "breve": case "acute": case "grave": case "mathring":
                return new Atom(accent(parseArg(s), name.equals("mathring") ? "dot" : "hat", s), ORD);
            case "overleftarrow": case "overleftrightarrow":
                return new Atom(accent(parseArg(s), "bar", s), ORD);
            case "not": {
                Atom a = parseAtom(s);
                if (a == null) return null;
                Box out = copy(a.box);
                out.strokes.add(new float[]{a.box.w * 0.25f, -0.15f * s, a.box.w * 0.75f, 0.85f * s});
                a.box = out;
                return a;
            }
            default:
                break;
        }
        if (SYMBOLS.containsKey(name)) {
            Integer kind = KINDS.get(name);
            return new Atom(glyph(SYMBOLS.get(name), s), kind != null ? kind : ORD);
        }
        if (FUNCTIONS.contains(name)) return new Atom(plainText(name, s), OP);
        if (LIMIT_FUNCTIONS.contains(name)) {
            Atom a = new Atom(plainText(name, s), OP);
            a.limits = true;
            return a;
        }
        // \nleq, \ngeq, \nequiv, \nsim, \ncong …: the relation, struck through.
        if (name.length() > 2 && name.charAt(0) == 'n' && SYMBOLS.containsKey(name.substring(1))) {
            Box b = glyph(SYMBOLS.get(name.substring(1)), s);
            Box out = copy(b);
            out.strokes.add(new float[]{b.w * 0.25f, -0.15f * s, b.w * 0.75f, 0.85f * s});
            Integer kind = KINDS.get(name.substring(1));
            return new Atom(out, kind != null ? kind : REL);
        }
        if (name.equals("nless") || name.equals("ngtr")) {
            Box b = glyph(name.equals("nless") ? '<' : '>', s);
            Box out = copy(b);
            out.strokes.add(new float[]{b.w * 0.25f, -0.15f * s, b.w * 0.75f, 0.85f * s});
            return new Atom(out, REL);
        }
        // Not known: written out as its name, so nothing silently goes missing.
        unknown.add(name);
        return new Atom(plainText(name, s), ORD);
    }

    /** A second line beside the first stroke: the blackboard look (\mathbb, ℝ ℕ ℤ ℚ ℂ). */
    private Box blackboard(Box b, float s) {
        Box out = new Box();
        out.put(b, 0, 0);
        if (!b.strokes.isEmpty()) {
            float[] t = b.strokes.get(0).clone();
            for (int i = 0; i < t.length; i += 2) t[i] += 0.09f * s;
            out.strokes.add(t);
        }
        out.w = b.w + 0.09f * s;
        out.h = b.h;
        out.d = b.d;
        return out;
    }

    /** The letter of a double-struck sign (ℝ → R), or 0. */
    private static int doubleStruck(int cp) {
        switch (cp) {
            case 0x2115: return 'N';
            case 0x2124: return 'Z';
            case 0x211A: return 'Q';
            case 0x211D: return 'R';
            case 0x2102: return 'C';
            case 0x2119: return 'P';
            case 0x210D: return 'H';
            default:
                if (cp >= 0x1D538 && cp <= 0x1D551) return 'A' + (cp - 0x1D538);
                return 0;
        }
    }

    /** One character: its glyph, or for ℝ ℕ … a blackboard letter. */
    private Box charBox(int cp, float s) {
        int bb = doubleStruck(cp);
        return bb != 0 ? blackboard(glyph(bb, s), s) : glyph(cp, s);
    }

    /** Skips a [...] option (\xrightarrow[below]{above}). */
    private void skipBracket() {
        int depth = 0;
        for (; pos < src.length(); pos++) {
            char c = src.charAt(pos);
            if (c == '[') depth++;
            else if (c == ']' && --depth == 0) {
                pos++;
                return;
            }
        }
    }

    private static float fracSize(float s) {
        return s >= 0.95f ? s * 0.82f : Math.max(0.42f, s * 0.75f);
    }

    /** A formula inside a formula (the argument of \mathrm, \braket…), at size s. */
    private Box subFormula(String tex, float s) {
        String saveSrc = src;
        int savePos = pos;
        src = tex;
        pos = 0;
        Box b = parseList(s, false);
        src = saveSrc;
        pos = savePos;
        return b;
    }

    /** \text{…}: upright words, with $…$ maths inside. */
    private Box textWithMath(String raw, float s) {
        Box out = new Box();
        int i = 0;
        while (i < raw.length()) {
            int d = raw.indexOf('$', i);
            if (d < 0) d = raw.length();
            append(out, plainText(raw.substring(i, d), s), 0f);
            if (d >= raw.length()) break;
            int e = raw.indexOf('$', d + 1);
            if (e < 0) e = raw.length();
            append(out, subFormula(raw.substring(d + 1, e), s), 0.05f * s);
            i = e + 1;
        }
        return out;
    }

    private Box fraction(Box num, Box den, float s, boolean bar) {
        Box out = new Box();
        float pad = 0.1f * s;
        float w = Math.max(num.w, den.w) + 2 * pad;
        float axis = AXIS * s;
        float gap = 0.13f * s;
        float numBase = axis + gap + num.d;
        float denBase = axis - gap - den.h;
        out.put(num, (w - num.w) / 2, numBase);
        if (bar) out.strokes.add(wobbleLine(0.02f * s, axis, w - 0.02f * s, axis + (rng.nextFloat() - 0.5f) * 0.03f * s));
        out.put(den, (w - den.w) / 2, denBase);
        out.w = w + 0.04f * s;
        out.h = numBase + num.h;
        out.d = Math.max(0, -(denBase - den.d));
        return out;
    }

    private Box sqrt(float s) {
        Box index = null;
        skipSpaces();
        if (peek() == '[') {
            int close = src.indexOf(']', pos);
            if (close > pos) {
                index = subFormula(src.substring(pos + 1, close), scriptSize(scriptSize(s)));
                pos = close + 1;
            }
        }
        Box body = parseArg(s);
        float top = Math.max(body.h, 0.75f * s) + 0.16f * s;
        float bottom = -Math.max(body.d, 0.05f * s);
        float hook = 0.55f * s;
        Box out = new Box();
        float ix = 0;
        if (index != null) {
            out.put(index, 0, (top + bottom) / 2 + 0.05f * s + index.d);
            ix = Math.max(0, index.w - 0.25f * s);
        }
        // Root sign: a small tick, down to the bottom, up to the top, then the bar over the body.
        float x0 = ix;
        float[] sign = {
                x0, (top + bottom) * 0.45f,
                x0 + 0.12f * s, (top + bottom) * 0.5f,
                x0 + 0.3f * s, bottom,
                x0 + hook, top,
                x0 + hook + body.w + 0.12f * s, top,
        };
        out.strokes.add(sign);
        out.put(body, x0 + hook + 0.06f * s, 0);
        out.w = x0 + hook + body.w + 0.2f * s;
        out.h = Math.max(top, index != null ? (top + bottom) / 2 + 0.05f * s + index.d + index.h : 0);
        out.d = -bottom;
        return out;
    }

    /** \left( … \right): the brackets as tall as what they hold. */
    private Box leftRight(float s) {
        String open = delimiterToken();
        Box inner = parseList(s, false);
        String close = ".";
        if (src.startsWith("\\right", pos)) {
            pos += 6;
            close = delimiterToken();
        }
        return fenced(open, inner, close, s);
    }

    /** The delimiter after \left, \right, \big…: "(", "[", "⟨", "|", "‖", "{", "." … */
    private String delimiterToken() {
        skipSpaces();
        if (atEnd()) return ".";
        char c = peek();
        if (c == '\\') {
            int st = ++pos;
            if (pos < src.length() && Character.isLetter(src.charAt(pos))) {
                while (pos < src.length() && Character.isLetter(src.charAt(pos))) pos++;
            } else if (pos < src.length()) {
                pos++;
            }
            String n = src.substring(st, pos);
            switch (n) {
                case "langle": return "⟨";
                case "rangle": return "⟩";
                case "{": case "lbrace": return "{";
                case "}": case "rbrace": return "}";
                case "|": case "Vert": case "lVert": case "rVert": return "‖";
                case "vert": case "lvert": case "rvert": return "|";
                case "lfloor": return "⌊";
                case "rfloor": return "⌋";
                case "lceil": return "⌈";
                case "rceil": return "⌉";
                default: return ".";
            }
        }
        int cp = src.codePointAt(pos);
        pos += Character.charCount(cp);
        return new String(Character.toChars(cp));
    }

    private Box fenced(String open, Box inner, String close, float s) {
        float h = Math.max(inner.h, 0.8f * s) + 0.1f * s;
        float d = Math.max(inner.d, 0.12f * s) + 0.1f * s;
        Box out = new Box();
        Box l = delimiter(open, h, d, s);
        out.put(l, 0, 0);
        float x = l.w;
        out.put(inner, x, 0);
        x += inner.w;
        Box r = delimiter(close, h, d, s);
        out.put(r, x, 0);
        out.w = x + r.w;
        out.h = Math.max(h, inner.h);
        out.d = Math.max(d, inner.d);
        return out;
    }

    /** A bracket drawn to reach from depth {@code d} below the baseline to height {@code h}. */
    private Box delimiter(String which, float h, float d, float s) {
        Box b = new Box();
        float span = h + d;
        if (span <= 0) span = 1e-3f;
        float w = Math.min(0.5f * s, 0.22f * s + 0.06f * span);
        float top = h, bot = -d, mid = (top + bot) / 2;
        float pad = 0.06f * s;
        int n = 14;
        switch (which) {
            case "(": case ")": {
                boolean right = which.equals(")");
                float[] p = new float[(n + 1) * 2];
                for (int i = 0; i <= n; i++) {
                    float t = i / (float) n;
                    float bulge = (float) Math.sin(Math.PI * t);
                    float x = right ? pad + bulge * (w - 2 * pad) : w - pad - bulge * (w - 2 * pad);
                    p[2 * i] = x;
                    p[2 * i + 1] = top - t * span;
                }
                b.strokes.add(p);
                break;
            }
            case "[": case "]": case "⌊": case "⌋": case "⌈": case "⌉": {
                boolean right = which.equals("]") || which.equals("⌋") || which.equals("⌉");
                float in = right ? w - pad : pad, out = right ? pad : w - pad;
                boolean topBar = !which.equals("⌊") && !which.equals("⌋");
                boolean botBar = !which.equals("⌈") && !which.equals("⌉");
                b.strokes.add(new float[]{topBar ? out : in, top, in, top, in, bot, botBar ? out : in, bot});
                break;
            }
            case "{": case "}": {
                boolean right = which.equals("}");
                int m = 28;
                float[] p = new float[(m + 1) * 2];
                float half = w / 2 - pad;
                for (int i = 0; i <= m; i++) {
                    float t = i / (float) m;
                    // u: 0 in the middle, 1 at the ends; a point at the middle, curls at the ends.
                    float u = Math.abs(t - 0.5f) * 2f;
                    float spike = Math.max(0f, 1f - u * 7f);
                    float curl = Math.max(0f, (u - 0.82f) / 0.18f);
                    float x = w / 2 - half * spike * spike + half * curl * curl;
                    p[2 * i] = right ? w - x : x;
                    p[2 * i + 1] = top - t * span;
                }
                b.strokes.add(p);
                break;
            }
            case "|": case "∣":
                w = Math.max(0.25f * s, w * 0.6f);
                b.strokes.add(new float[]{w / 2, top, w / 2, bot});
                break;
            case "‖":
                b.strokes.add(new float[]{w * 0.35f, top, w * 0.35f, bot});
                b.strokes.add(new float[]{w * 0.7f, top, w * 0.7f, bot});
                break;
            case "⟨": case "<":
                b.strokes.add(new float[]{w - pad, top, pad, mid, w - pad, bot});
                break;
            case "⟩": case ">":
                b.strokes.add(new float[]{pad, top, w - pad, mid, pad, bot});
                break;
            default:
                // "." and anything else: no bracket, a little room.
                b.w = 0.05f * s;
                return b;
        }
        b.w = w;
        b.h = Math.max(top, 0);
        b.d = Math.max(-bot, 0);
        return b;
    }

    private Atom bigOp(int cp, float s, boolean limits) {
        float size = s >= 0.95f ? 1.45f : 1.1f;
        float axis = AXIS * s;
        Box b = glyphSpanning(cp, axis - 0.75f * size * s, axis + 0.75f * size * s, 1f);
        Atom a = new Atom(b, OP);
        a.limits = limits && s >= 0.95f;
        return a;
    }

    private Atom integral(float s, int count) {
        float axis = AXIS * s;
        float half = (s >= 0.95f ? 1.05f : 0.8f) * s;
        Box out = new Box();
        for (int i = 0; i < count; i++) {
            Box one = glyphSpanning(0x222B, axis - half, axis + half, 0.55f);
            out.put(one, out.w, 0);
            out.w += one.w * (i < count - 1 ? 0.6f : 1f);
            out.h = Math.max(out.h, one.h);
            out.d = Math.max(out.d, one.d);
        }
        return new Atom(out, OP);
    }

    private Box accent(Box b, String kind, float s) {
        Box out = copy(b);
        float top = Math.max(b.h, 0.72f * s) + 0.14f * s;
        float w = Math.max(b.w, 0.45f * s);
        float x0 = 0.05f * s, x1 = w - 0.02f * s;
        // Over the letter, which leans: a little to the right.
        float lean = top * SLANT * 0.8f;
        switch (kind) {
            case "vec": {
                float ah = 0.12f * s;
                out.strokes.add(new float[]{x0 + lean, top, x1 + lean, top});
                out.strokes.add(new float[]{x1 + lean - ah, top + ah * 0.8f, x1 + lean, top, x1 + lean - ah, top - ah * 0.8f});
                out.h = top + 0.12f * s;
                break;
            }
            case "hat": {
                float mid = (x0 + x1) / 2 + lean;
                out.strokes.add(new float[]{mid - 0.18f * s, top, mid, top + 0.16f * s, mid + 0.18f * s, top});
                out.h = top + 0.18f * s;
                break;
            }
            case "bar":
                out.strokes.add(wobbleLine(x0 + lean, top, x1 + lean, top));
                out.h = top + 0.05f * s;
                break;
            case "under": {
                float y = -Math.max(b.d, 0.08f * s) - 0.1f * s;
                out.strokes.add(wobbleLine(x0, y, x1, y));
                out.d = -y + 0.05f * s;
                break;
            }
            case "dot":
                out.strokes.add(dot((x0 + x1) / 2 + lean, top + 0.03f * s, s));
                out.h = top + 0.08f * s;
                break;
            case "ddot":
                out.strokes.add(dot((x0 + x1) / 2 + lean - 0.1f * s, top + 0.03f * s, s));
                out.strokes.add(dot((x0 + x1) / 2 + lean + 0.1f * s, top + 0.03f * s, s));
                out.h = top + 0.08f * s;
                break;
            case "tilde": {
                float m = (x0 + x1) / 2 + lean;
                float hw = Math.max(0.2f * s, (x1 - x0) / 2);
                out.strokes.add(new float[]{m - hw, top, m - hw / 2, top + 0.09f * s, m, top + 0.03f * s,
                        m + hw / 2, top - 0.03f * s, m + hw, top + 0.06f * s});
                out.h = top + 0.12f * s;
                break;
            }
            default:
                break;
        }
        out.w = Math.max(b.w, w);
        return out;
    }

    private static float[] dot(float x, float y, float s) {
        float r = 0.025f * s;
        return new float[]{x - r, y, x, y + r, x + r, y, x, y - r, x - r, y};
    }

    private Box boxed(Box b, float s) {
        float p = 0.15f * s;
        Box out = new Box();
        out.put(b, p, 0);
        float l = 0, r = b.w + 2 * p, t = b.h + p, bo = -b.d - p;
        out.strokes.add(new float[]{l, t, r, t, r, bo, l, bo, l, t});
        out.w = r;
        out.h = t;
        out.d = -bo;
        return out;
    }

    private Box brace(Box b, boolean over, float s) {
        Box out = copy(b);
        float y = over ? Math.max(b.h, 0.75f * s) + 0.12f * s : -Math.max(b.d, 0.1f * s) - 0.12f * s;
        float k = over ? 1 : -1;
        float w = b.w, t = 0.14f * s;
        out.strokes.add(new float[]{0, y, 0.08f * w, y + k * t, 0.45f * w, y + k * t, 0.5f * w, y + k * 2 * t,
                0.55f * w, y + k * t, 0.92f * w, y + k * t, w, y});
        if (over) out.h = y + 2 * t;
        else out.d = -(y - 2 * t);
        return out;
    }

    private static Box ellipse(float cx, float cy, float rx, float ry) {
        Box b = new Box();
        int n = 20;
        float[] p = new float[(n + 1) * 2];
        for (int i = 0; i <= n; i++) {
            double a = 2 * Math.PI * i / n;
            p[2 * i] = cx + rx * (float) Math.cos(a);
            p[2 * i + 1] = cy + ry * (float) Math.sin(a);
        }
        b.strokes.add(p);
        return b;
    }

    private float[] wobbleLine(float x0, float y0, float x1, float y1) {
        float mx = (x0 + x1) / 2, my = (y0 + y1) / 2 + (rng.nextFloat() - 0.5f) * 0.02f * Math.abs(x1 - x0);
        return new float[]{x0, y0, mx, my, x1, y1};
    }

    private static Box copy(Box b) {
        Box out = new Box();
        out.put(b, 0, 0);
        out.w = b.w;
        out.h = b.h;
        out.d = b.d;
        return out;
    }

    // ---- environments: matrices, cases, aligned -------------------------------------------

    private Box environment(String env, float s) {
        String name = env.replace("*", "");
        if (name.equals("array")) rawArg(); // column spec
        float cs = name.equals("smallmatrix") ? scriptSize(s) : s;
        List<List<Box>> rows = new ArrayList<>();
        List<Box> row = new ArrayList<>();
        while (true) {
            Box cell = parseList(cs, false);
            row.add(cell);
            if (atEnd()) break;
            if (peek() == '&') {
                pos++;
                continue;
            }
            if (src.startsWith("\\\\", pos)) {
                pos += 2;
                rows.add(row);
                row = new ArrayList<>();
                continue;
            }
            if (src.startsWith("\\end", pos)) {
                pos += 4;
                rawArg();
                break;
            }
            // A stray '}': skip it.
            pos++;
        }
        if (!(row.size() == 1 && row.get(0).strokes.isEmpty() && row.get(0).w == 0)) rows.add(row);
        boolean leftAlign = name.equals("cases") || name.equals("aligned") || name.equals("align")
                || name.equals("gathered") || name.equals("split");
        boolean aligned = name.equals("aligned") || name.equals("align") || name.equals("split");
        float colGap = aligned ? 0.1f * s : name.equals("cases") ? 1.0f * s : 0.75f * s;
        int cols = 0;
        for (List<Box> r : rows) cols = Math.max(cols, r.size());
        float[] colW = new float[cols];
        for (List<Box> r : rows) for (int c = 0; c < r.size(); c++) colW[c] = Math.max(colW[c], r.get(c).w);
        float rowGap = 0.35f * cs;
        float[] rh = new float[rows.size()], rd = new float[rows.size()];
        float total = 0;
        for (int i = 0; i < rows.size(); i++) {
            for (Box b : rows.get(i)) {
                rh[i] = Math.max(rh[i], Math.max(b.h, 0.75f * cs));
                rd[i] = Math.max(rd[i], Math.max(b.d, 0.15f * cs));
            }
            total += rh[i] + rd[i] + (i > 0 ? rowGap : 0);
        }
        Box grid = new Box();
        float width = 0;
        for (int c = 0; c < cols; c++) width += colW[c] + (c > 0 ? colGap : 0);
        // Centred on the maths axis.
        float y = AXIS * s + total / 2;
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) y -= rowGap;
            y -= rh[i];
            float x = 0;
            List<Box> r = rows.get(i);
            for (int c = 0; c < cols; c++) {
                if (c < r.size()) {
                    Box b = r.get(c);
                    float bx;
                    if (aligned) bx = c % 2 == 0 ? x + colW[c] - b.w : x;
                    else if (leftAlign) bx = x;
                    else bx = x + (colW[c] - b.w) / 2;
                    grid.put(b, bx, y);
                }
                x += colW[c] + colGap;
            }
            y -= rd[i];
        }
        grid.w = width;
        grid.h = AXIS * s + total / 2;
        grid.d = Math.max(0, total / 2 - AXIS * s);
        Box pad = new Box();
        pad.put(grid, 0.08f * s, 0);
        pad.w = width + 0.16f * s;
        pad.h = grid.h;
        pad.d = grid.d;
        switch (name) {
            case "pmatrix": return fenced("(", pad, ")", s);
            case "bmatrix": return fenced("[", pad, "]", s);
            case "Bmatrix": return fenced("{", pad, "}", s);
            case "vmatrix": return fenced("|", pad, "|", s);
            case "Vmatrix": return fenced("‖", pad, "‖", s);
            case "cases": return fenced("{", pad, ".", s);
            default: return pad;
        }
    }
}
