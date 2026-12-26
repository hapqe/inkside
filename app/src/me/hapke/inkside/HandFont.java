package me.hapke.inkside;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.HashMap;
import java.util.Map;

/**
 * The single-stroke glyphs Professor mode writes with ({@code assets/professor/handfont.txt},
 * made by {@code app/tools/make_handfont.py}): Latin letters (EMS Readability), Greek and maths
 * symbols (Hershey). Every glyph has its baseline at y = 0, y up, cap height 1, and is a list of
 * strokes, each a polyline {@code x0, y0, x1, y1, …}.
 * <p>
 * Plain Java (no Android), unit-tested with {@link TexInk}: see TexInkTest.
 */
final class HandFont {
    static final class Glyph {
        final float advance;
        final float[][] strokes;

        Glyph(float advance, float[][] strokes) {
            this.advance = advance;
            this.strokes = strokes;
        }
    }

    private final Map<Integer, Glyph> glyphs = new HashMap<>();

    static HandFont parse(Reader in) throws IOException {
        HandFont f = new HandFont();
        BufferedReader r = in instanceof BufferedReader ? (BufferedReader) in : new BufferedReader(in);
        String line;
        while ((line = r.readLine()) != null) {
            if (line.isEmpty() || line.charAt(0) == '#') continue;
            String[] head = line.split(" ", 3);
            if (head.length < 2) continue;
            int cp = Integer.parseInt(head[0], 16);
            float adv = Float.parseFloat(head[1]);
            float[][] strokes;
            if (head.length < 3 || head[2].trim().isEmpty()) {
                strokes = new float[0][];
            } else {
                String[] parts = head[2].split(";");
                strokes = new float[parts.length][];
                for (int i = 0; i < parts.length; i++) {
                    String[] pts = parts[i].trim().split(" ");
                    float[] s = new float[pts.length * 2];
                    for (int j = 0; j < pts.length; j++) {
                        int comma = pts[j].indexOf(',');
                        s[2 * j] = Float.parseFloat(pts[j].substring(0, comma));
                        s[2 * j + 1] = Float.parseFloat(pts[j].substring(comma + 1));
                    }
                    strokes[i] = s;
                }
            }
            f.glyphs.put(cp, new Glyph(adv, strokes));
        }
        return f;
    }

    boolean has(int cp) {
        return glyphs.containsKey(cp);
    }

    /**
     * The glyph for {@code cp}; a letter with an accent the font lacks falls back to the bare
     * letter, anything else unknown to "?".
     */
    Glyph glyph(int cp) {
        Glyph g = glyphs.get(cp);
        if (g != null) return g;
        String base = java.text.Normalizer.normalize(new String(Character.toChars(cp)), java.text.Normalizer.Form.NFD);
        if (!base.isEmpty()) {
            g = glyphs.get(base.codePointAt(0));
            if (g != null) return g;
        }
        if (Character.isWhitespace(cp)) return glyphs.get(0x20);
        return glyphs.get((int) '?');
    }
}
