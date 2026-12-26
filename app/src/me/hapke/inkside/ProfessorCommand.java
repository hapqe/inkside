package me.hapke.inkside;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One drawing command of Professor mode, read from what the agent wrote ({@link ProfessorScript}).
 * Coordinates are on the board: the part of the page on screen when the question was asked,
 * x from 0 (left) to 1000 (right), y from 0 (top) down to the board's height.
 * <pre>
 *   write X Y [size=S] [color=C] [id=N] TEXT    handwriting, top left at (X, Y); $…$ is maths, \\ a new line
 *   math  X Y [size=S] [color=C] [id=N] LATEX   a formula, top left at (X, Y)
 *   line  X1 Y1 X2 Y2 [opts]                    arrow: the same with a head at the end
 *   circle CX CY R [opts]    ellipse CX CY RX RY [opts]    rect X Y W H [opts]
 *   arc CX CY R FROM TO [opts]      degrees, 0 = right, 90 = up, drawn from FROM to TO
 *   curve X1 Y1 X2 Y2 …  [opts]     smooth through the points;  poly …: straight from point to point
 *   dot X Y [opts]
 *   point X Y   |   point ID        the pointer goes there and shows it
 *   erase ID                        takes away what was drawn with id=ID (only the professor's own)
 *   erase all [color=C]             all the professor's own ink on the page(s) of the board ("page" too)
 *   erase X Y W H [color=C]         the professor's own ink in that part of the board
 *   erase color=C                   all the professor's own ink of that colour on the page(s)
 *   newboard                        moves on to free space further down
 * </pre>
 * Options are {@code key=value} and may stand anywhere among the numbers; {@code size} is the
 * height of a capital letter in board units (default 20), {@code color} one of
 * {@link #COLORS}, {@code id} a name for erase and point, {@code width} the line's thickness.
 * <p>
 * Plain Java (no Android), unit-tested: see ProfessorScriptTest.
 */
final class ProfessorCommand {
    static final String[] COLORS = {"blue", "red", "green", "orange", "purple", "black", "gray"};
    static final float DEFAULT_SIZE = 20f;
    static final int MAX_POINTS = 400;

    final String word;
    /** The numbers in order (coordinates, radii, angles). */
    final float[] nums;
    /** write / math: the text; point / erase: the id pointed at or erased. */
    final String text;
    final float size;
    /** A name from {@link #COLORS}, or null for the professor's own colour. */
    final String color;
    /** The name this drawing is known by (for erase and point), or null. */
    final String id;
    /** Line thickness factor (1 = normal). */
    final float width;

    private ProfessorCommand(String word, float[] nums, String text, float size, String color, String id, float width) {
        this.word = word;
        this.nums = nums;
        this.text = text;
        this.size = size;
        this.color = color;
        this.id = id;
        this.width = width;
    }

    /** Thrown with what is wrong, in words the agent understands. */
    static final class Bad extends Exception {
        Bad(String why) {
            super(why);
        }
    }

    /** {@link #text} of an erase that takes away everything of the professor's on the board's pages. */
    static final String ERASE_ALL = "*all";

    static ProfessorCommand parse(String word, String args) throws Bad {
        if (word == null) throw new Bad("no command");
        String w = word.toLowerCase(Locale.ROOT);
        String rest = args == null ? "" : args.trim();
        if (w.equals("erase")) return parseErase(rest);
        float size = DEFAULT_SIZE;
        String color = null, id = null;
        float width = 1f;
        List<Float> nums = new ArrayList<>();
        boolean textual = w.equals("write") || w.equals("math");
        int need = needs(w);
        // Numbers and options first; for write/math the text starts at the first word that is neither.
        int i = 0;
        int n = rest.length();
        while (i < n) {
            while (i < n && (rest.charAt(i) == ' ' || rest.charAt(i) == ',' || rest.charAt(i) == '\t')) i++;
            if (i >= n) break;
            int j = i;
            while (j < n && !Character.isWhitespace(rest.charAt(j))) j++;
            String tok = rest.substring(i, j);
            // "120,80" written together.
            if (!textual || nums.size() < 2) {
                String[] parts = tok.split(",");
                boolean allNums = parts.length > 0;
                for (String p : parts) if (!p.isEmpty() && !isNumber(p)) allNums = false;
                if (allNums && !tok.isEmpty() && !(textual && nums.size() + parts.length > 2)) {
                    for (String p : parts) if (!p.isEmpty()) nums.add(Float.parseFloat(p));
                    i = j;
                    continue;
                }
            }
            int eq = tok.indexOf('=');
            if (eq > 0 && eq < tok.length() - 1 && isKey(tok.substring(0, eq))) {
                String key = tok.substring(0, eq).toLowerCase(Locale.ROOT), val = tok.substring(eq + 1);
                switch (key) {
                    case "size":
                        if (!isNumber(val)) throw new Bad("size must be a number");
                        size = Float.parseFloat(val);
                        break;
                    case "color":
                    case "colour":
                        color = colorName(val);
                        break;
                    case "id":
                        id = val;
                        break;
                    case "width":
                        if (!isNumber(val)) throw new Bad("width must be a number");
                        width = Math.max(0.3f, Math.min(4f, Float.parseFloat(val)));
                        break;
                    default:
                        break;
                }
                i = j;
                continue;
            }
            if (textual && nums.size() >= 2) {
                String text = rest.substring(i).trim();
                // Options written after the text ("… Grover size=50") are options too.
                while (true) {
                    int sp = text.lastIndexOf(' ');
                    String last = sp < 0 ? text : text.substring(sp + 1);
                    int e = last.indexOf('=');
                    if (sp < 0 || e <= 0 || e >= last.length() - 1 || !isKey(last.substring(0, e))) break;
                    String key = last.substring(0, e).toLowerCase(Locale.ROOT), val = last.substring(e + 1);
                    if (key.equals("size") && isNumber(val)) size = Float.parseFloat(val);
                    else if (key.equals("color") || key.equals("colour")) color = colorName(val);
                    else if (key.equals("id")) id = val;
                    else if (key.equals("width") && isNumber(val)) width = Math.max(0.3f, Math.min(4f, Float.parseFloat(val)));
                    else break;
                    text = text.substring(0, sp).trim();
                }
                if (text.isEmpty()) throw new Bad(w + " needs text after X Y");
                return new ProfessorCommand(w, toArray(nums, 2), text, clampSize(size), color, id, width);
            }
            if (w.equals("point") || w.equals("erase")) {
                if (nums.isEmpty()) return new ProfessorCommand(w, new float[0], tok, size, null, null, width);
            }
            throw new Bad("could not read \"" + tok + "\" in " + w);
        }
        if (textual) throw new Bad(w + " needs X Y and then the text");
        if (w.equals("erase")) {
            if (id != null) return new ProfessorCommand(w, new float[0], id, size, null, null, width);
            throw new Bad("erase needs the id of something you drew");
        }
        if (w.equals("point") && nums.isEmpty() && id != null) {
            return new ProfessorCommand(w, new float[0], id, size, null, null, width);
        }
        if (w.equals("curve") || w.equals("poly")) {
            if (nums.size() < 4 || nums.size() % 2 != 0) throw new Bad(w + " needs pairs of X Y, at least two points");
            if (nums.size() > MAX_POINTS * 2) throw new Bad(w + " has more than " + MAX_POINTS + " points");
            return new ProfessorCommand(w, toArray(nums, nums.size()), null, clampSize(size), color, id, width);
        }
        if (nums.size() < need) throw new Bad(w + " needs " + need + " numbers, got " + nums.size());
        if (w.equals("circle") && nums.get(2) <= 0) throw new Bad("circle radius must be more than 0");
        return new ProfessorCommand(w, toArray(nums, need), null, clampSize(size), color, id, width);
    }

    /**
     * erase ID | erase id=ID | erase all/page/everything | erase X Y W H | erase color=C, each
     * with an optional color= that keeps to ink of that colour.
     */
    private static ProfessorCommand parseErase(String rest) throws Bad {
        String target = null, color = null;
        boolean colorGiven = false;
        List<Float> nums = new ArrayList<>();
        for (String tok : rest.split("[\\s,]+")) {
            if (tok.isEmpty()) continue;
            int eq = tok.indexOf('=');
            if (eq > 0 && eq < tok.length() - 1 && isKey(tok.substring(0, eq))) {
                String key = tok.substring(0, eq).toLowerCase(Locale.ROOT), val = tok.substring(eq + 1);
                if (key.equals("id")) {
                    target = val;
                } else if (key.equals("color") || key.equals("colour")) {
                    colorGiven = true;
                    color = colorName(val);
                    if (color == null) throw new Bad("erase: unknown colour " + val);
                }
                continue;
            }
            if (isNumber(tok)) {
                nums.add(Float.parseFloat(tok));
                continue;
            }
            switch (tok.toLowerCase(Locale.ROOT)) {
                case "all": case "page": case "everything": case "board": case "alles": case "seite":
                    target = ERASE_ALL;
                    break;
                default:
                    if (target != null) throw new Bad("erase takes one id, got \"" + target + "\" and \"" + tok + "\"");
                    target = tok;
                    break;
            }
        }
        if (!nums.isEmpty()) {
            if (nums.size() != 4) throw new Bad("erase X Y W H needs 4 numbers, got " + nums.size());
            if (nums.get(2) <= 0 || nums.get(3) <= 0) throw new Bad("erase X Y W H: width and height must be more than 0");
            return new ProfessorCommand("erase", toArray(nums, 4), null, DEFAULT_SIZE, color, null, 1f);
        }
        if (target == null && colorGiven) target = ERASE_ALL;
        if (target == null) throw new Bad("erase needs an id, \"all\", X Y W H or color=");
        return new ProfessorCommand("erase", new float[0], target, DEFAULT_SIZE, color, null, 1f);
    }

    private static int needs(String w) throws Bad {
        switch (w) {
            case "write": case "math": case "dot": case "point": return 2;
            case "line": case "arrow": case "ellipse": case "rect": return 4;
            case "circle": return 3;
            case "arc": return 5;
            case "curve": case "poly": return 4;
            case "erase": case "newboard": return 0;
            default: throw new Bad("unknown command " + w);
        }
    }

    private static float clampSize(float s) {
        if (!Float.isFinite(s)) return DEFAULT_SIZE;
        return Math.max(8f, Math.min(160f, s));
    }

    private static boolean isKey(String k) {
        switch (k.toLowerCase(Locale.ROOT)) {
            case "size": case "color": case "colour": case "id": case "width":
                return true;
            default:
                return false;
        }
    }

    static boolean isNumber(String s) {
        return s.matches("[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?");
    }

    /** A colour word as one of {@link #COLORS} (German and a few others too); unknown ones are dropped. */
    static String colorName(String v) {
        String c = v.toLowerCase(Locale.ROOT).replace("\"", "").replace("'", "");
        switch (c) {
            case "blau": case "blue": return "blue";
            case "rot": case "red": return "red";
            case "grün": case "gruen": case "green": return "green";
            case "orange": case "yellow": case "gelb": return "orange";
            case "lila": case "violett": case "violet": case "purple": return "purple";
            case "schwarz": case "black": return "black";
            case "grau": case "gray": case "grey": return "gray";
            default: return null;
        }
    }

    private static float[] toArray(List<Float> l, int n) throws Bad {
        float[] a = new float[n];
        for (int i = 0; i < n; i++) {
            float v = l.get(i);
            if (!Float.isFinite(v)) throw new Bad("numbers must be finite");
            a[i] = v;
        }
        return a;
    }
}
