package me.hapke.inkside;

import java.util.ArrayList;
import java.util.List;

/**
 * Professor mode: the agent's reply is spoken text with drawing commands written in it, where
 * they should happen ({@code [[write 120 80 Grover]]}, {@code [[circle 500 400 200]]},
 * {@code [[math 100 300 \frac{1}{\sqrt N}]]}, {@code [[point 640 220]]}; see
 * {@link ProfessorCommand}). This takes them out: what is left is read aloud, and each
 * command keeps its place in that text ({@link Mark#at}), so it runs when the speech gets
 * there.
 * <p>
 * A reply arrives as it is written, each time the whole text so far: a command not finished
 * yet holds the text back from where it starts, so the text handed on only ever grows.
 * <p>
 * Plain Java (no Android, no org.json), unit-tested on its own: see ProfessorScriptTest.
 */
final class ProfessorScript {
    static final String[] WORDS = {"write", "math", "line", "arrow", "circle", "ellipse", "rect", "arc",
            "curve", "poly", "dot", "point", "erase", "newboard"};

    /** A command and where in the spoken text it goes. */
    static final class Mark {
        /** Offset in {@link Parsed#clean}: it runs when the speech reaches it. */
        final int at;
        /** The command's word ({@link #WORDS}). */
        final String word;
        /** What follows the word, trimmed. */
        final String args;
        /** As the agent wrote it. */
        final String source;

        Mark(int at, String word, String args, String source) {
            this.at = at;
            this.word = word;
            this.args = args;
            this.source = source;
        }
    }

    static final class Parsed {
        /** The reply without its commands: what is read aloud. */
        final String clean;
        final List<Mark> marks;

        Parsed(String clean, List<Mark> marks) {
            this.clean = clean;
            this.marks = marks;
        }
    }

    private ProfessorScript() {
    }

    /**
     * The reply {@code raw} so far, its commands taken out. {@code closed}: it is complete, so
     * a command left open is dropped (it is never read out either).
     */
    static Parsed parse(String raw, boolean closed) {
        StringBuilder clean = new StringBuilder();
        List<Mark> marks = new ArrayList<>();
        if (raw == null) return new Parsed("", marks);
        int n = raw.length();
        int i = 0;
        boolean afterMark = false;
        while (i < n) {
            int open = raw.indexOf("[[", i);
            if (open < 0) {
                // A lone '[' at the very end may become a command's start: wait for it.
                int stop = !closed && raw.endsWith("[") ? n - 1 : n;
                append(clean, raw, i, stop, afterMark);
                return new Parsed(clean.toString(), marks);
            }
            append(clean, raw, i, open, afterMark);
            if (open > i) afterMark = false;
            int kind = kindAt(raw, open + 2);
            if (kind == KIND_NONE) {
                append(clean, raw, open, open + 2, afterMark);
                afterMark = false;
                i = open + 2;
                continue;
            }
            if (kind == KIND_MAYBE) {
                // "[[se" at the end: a command, or not; wait for more.
                if (closed) {
                    append(clean, raw, open, n, afterMark);
                    return new Parsed(clean.toString(), marks);
                }
                return new Parsed(clean.toString(), marks);
            }
            int end = shortEnd(raw, open + 2);
            if (end < 0 && closed) {
                // Complete, and still open by the brackets (an interval [0, 1)): the first "]]".
                int c = raw.indexOf("]]", open + 2);
                int nl = raw.indexOf('\n', open + 2);
                if (c >= 0 && (nl < 0 || c < nl)) end = c + 2;
            }
            if (end < 0) {
                // Not finished: hold the text back from here (a complete reply drops it).
                return new Parsed(clean.toString(), marks);
            }
            String source = raw.substring(open, end);
            String inner = raw.substring(open + 2, end - 2).trim();
            int sp = inner.indexOf(' ');
            String word = sp < 0 ? inner : inner.substring(0, sp);
            String args = sp < 0 ? "" : inner.substring(sp + 1).trim();
            marks.add(new Mark(clean.length(), word, args, source));
            afterMark = true;
            i = end;
        }
        return new Parsed(clean.toString(), marks);
    }

    /** Text after a command that runs straight on from the word before it gets a space. */
    private static void append(StringBuilder out, String raw, int from, int to, boolean afterMark) {
        if (to <= from) return;
        if (afterMark && out.length() > 0 && !Character.isWhitespace(out.charAt(out.length() - 1))
                && !Character.isWhitespace(raw.charAt(from)) && ".,;:!?)".indexOf(raw.charAt(from)) < 0) {
            out.append(' ');
        }
        out.append(raw, from, to);
    }

    private static final int KIND_NONE = 0, KIND_MAYBE = 1, KIND_SHORT = 3;

    /** What follows "[[" at {@code at}: a command, not one, or too little to tell yet. */
    private static int kindAt(String raw, int at) {
        String rest = raw.substring(at, Math.min(raw.length(), at + 12));
        for (String w : WORDS) {
            if (rest.startsWith(w)) {
                if (rest.length() == w.length()) return KIND_MAYBE;
                char c = rest.charAt(w.length());
                if (c == ' ' || c == ']') return KIND_SHORT;
            } else if (w.startsWith(rest)) {
                return KIND_MAYBE;
            }
        }
        if (rest.isEmpty()) return KIND_MAYBE;
        return KIND_NONE;
    }

    /**
     * End (after "]]") of a short command starting at {@code from}. Brackets inside it (a
     * commutator [A,[B,C]] in a formula) are counted; one left open (an interval [0, 1))
     * falls back to the first "]]" on the line.
     */
    private static int shortEnd(String raw, int from) {
        int n = raw.length();
        int depth = 0;
        int firstClose = -1;
        for (int i = from; i < n; i++) {
            char c = raw.charAt(i);
            if (c == '\n') return firstClose;
            if (c == '\\' && i + 1 < n) {
                i++;
                continue;
            }
            if (c == '[') depth++;
            else if (c == ']') {
                if (i + 1 < n && raw.charAt(i + 1) == ']' && firstClose < 0) firstClose = i + 2;
                if (depth == 0) {
                    if (i + 1 < n && raw.charAt(i + 1) == ']') return i + 2;
                    if (i + 1 >= n) return -1;
                } else {
                    depth--;
                }
            }
        }
        return -1;
    }
}
