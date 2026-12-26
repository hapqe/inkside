package me.hapke.inkside;

/**
 * Voice mode reads a reply while it is still being written: this cuts the reply (Markdown, as
 * it streams in, each time the whole text so far) into pieces that are finished and can be
 * spoken on their own. The computer turns each piece into speech ({@code POST /tts}), so a
 * piece must never end inside something that only makes sense whole: a code block, a
 * displayed formula, inline math or code, emphasis, a link.
 * <p>
 * A piece ends at the end of a line (a paragraph, a list item, a heading) or, when nothing
 * else is ready, at the end of a sentence, so the first sentence is heard as soon as it is
 * written. Whatever is ready when the next piece is asked for goes as one (up to
 * {@link #MAX_PIECE} characters): fewer seams, the speech sounds of a piece.
 * <p>
 * Drawing commands written into a reply (Professor mode, {@link ProfessorScript}) are never
 * read: the text handed out is the reply without them, a piece never runs past one, and
 * {@link #marksUpTo} gives each command when the piece it stands before is reached.
 * <p>
 * Plain Java (no Android), unit-tested on its own: see SpeechChunkerTest.
 */
final class SpeechChunker {
    /** Longest piece asked for at once (the computer reads up to 6000 characters). */
    static final int MAX_PIECE = 1500;
    /** Shortest sentence cut off a line that is still being written. */
    static final int MIN_SENTENCE = 12;

    private String text = "";
    /** How much of {@link #text} has gone out in pieces. */
    private int pos;
    /** The reply as written (commands and all); {@link #text} is it without them. */
    private String raw = "";
    /** The commands in it, at their places in {@link #text}. */
    private java.util.List<ProfessorScript.Mark> marks = new java.util.ArrayList<>();
    /** How many of {@link #marks} have been handed out. */
    private int marksOut;
    /** Where the last piece handed out starts in {@link #text}; -1 for a cue line. */
    private int lastStart = -1;
    /** The reply is complete: what is left goes too, finished or not. */
    private boolean closed;
    /**
     * Lines said while the reply keeps us waiting ("Okay, I'm thinking."): they go before
     * the reply's next piece, and only while none is ready (then they are stale and dropped).
     */
    private final java.util.ArrayDeque<String> cues = new java.util.ArrayDeque<>();

    /** A line to say while nothing of the reply is ready ({@link VoiceCues}). */
    synchronized void cue(String line) {
        if (closed || line == null || line.trim().isEmpty()) return;
        cues.add(line.trim());
    }

    /** The reply so far (cumulative). */
    synchronized void update(String now) {
        if (now == null || closed) return;
        // A reply only grows. One that does not continue what was read (written again) keeps
        // the place: what was spoken is not spoken twice.
        setRaw(now, false);
    }

    private void setRaw(String now, boolean complete) {
        raw = now;
        if (now.indexOf("[[") < 0 && !now.endsWith("[")) {
            text = now;
            if (!marks.isEmpty()) marks = new java.util.ArrayList<>();
            return;
        }
        ProfessorScript.Parsed p = ProfessorScript.parse(now, complete);
        text = p.clean;
        marks = p.marks;
        if (marksOut > marks.size()) marksOut = marks.size();
    }

    /** The reply is complete ({@code finalText}, may be null to keep what came). */
    synchronized void close(String finalText) {
        if (!closed) setRaw(finalText != null ? finalText : raw, true);
        closed = true;
        cues.clear(); // the answer is all there: nothing left to wait for
    }

    synchronized boolean isClosed() {
        return closed;
    }

    /** True when nothing more will come: closed and all handed out. */
    synchronized boolean exhausted() {
        return closed && pos >= text.length();
    }

    /** All the text so far, for comparing with a reply that turns up again. */
    synchronized String text() {
        return text;
    }

    /**
     * The next finished piece, or null when none is ready yet (or none is left). Pieces with
     * nothing to say (only spaces) are skipped.
     */
    synchronized String next() {
        String piece = replyPiece();
        if (piece != null) {
            cues.clear(); // the reply itself is there to hear
            return piece;
        }
        lastStart = -1;
        return cues.poll();
    }

    /** Where in the reply's spoken text the piece {@link #next} gave starts; -1 for a cue line. */
    synchronized int lastPieceStart() {
        return lastStart;
    }

    /**
     * The commands not handed out yet that stand at or before {@code offset} of the spoken
     * text (in order); with {@code offset} &lt; 0, all that are left (the reply is over).
     */
    synchronized java.util.List<ProfessorScript.Mark> marksUpTo(int offset) {
        java.util.List<ProfessorScript.Mark> out = new java.util.ArrayList<>();
        while (marksOut < marks.size()) {
            ProfessorScript.Mark m = marks.get(marksOut);
            if (offset >= 0 && m.at > offset) break;
            out.add(m);
            marksOut++;
        }
        return out;
    }

    /** The first command's place after {@code from}, or -1. */
    private int nextMarkAfter(int from) {
        for (int i = marksOut; i < marks.size(); i++) {
            int at = marks.get(i).at;
            if (at > from) return at;
        }
        return -1;
    }

    private String replyPiece() {
        while (true) {
            if (pos >= text.length()) return null;
            int end = closed ? closedCut(text, pos) : cut(text, pos);
            // A command ends the piece: what comes before it is final, said, then it runs.
            int hard = nextMarkAfter(pos);
            if (hard > pos && hard <= text.length() && (end <= pos || end > hard)) end = hard;
            if (end <= pos) return null;
            String piece = text.substring(pos, end);
            int start = pos;
            pos = end;
            if (!piece.trim().isEmpty()) {
                lastStart = start;
                return piece;
            }
        }
    }

    /** Where the piece starting at {@code from} ends when the text is complete. */
    private static int closedCut(String t, int from) {
        if (t.length() - from <= MAX_PIECE) return t.length();
        int c = cut(t, from);
        return c > from ? c : Math.min(t.length(), from + MAX_PIECE);
    }

    /**
     * Where the finished piece starting at {@code from} ends ({@code from} when none is):
     * after the last line end that closes no open block and keeps the piece within
     * {@link #MAX_PIECE}; else after a sentence on the line being written.
     */
    static int cut(String t, int from) {
        int n = t.length();
        boolean fence = false;     // inside ``` or ~~~
        String fenceMark = null;
        boolean display = false;   // inside $$ … $$
        boolean bracket = false;   // inside \[ … \]
        boolean paren = false;     // inside \( … \)
        int envs = 0;              // inside \begin{…} … \end{…}
        int best = from;
        int lineStart = from;
        int i = from;
        while (i < n) {
            int nl = t.indexOf('\n', i);
            if (nl < 0) break; // the line being written
            String line = t.substring(i, nl);
            String trimmed = line.trim();
            if (fence) {
                if (trimmed.startsWith(fenceMark)) fence = false;
            } else if (!display && !bracket && (trimmed.startsWith("```") || trimmed.startsWith("~~~"))) {
                fence = true;
                fenceMark = trimmed.substring(0, 3);
            } else {
                // Display math and \( \) may run over lines.
                for (int k = 0; k < line.length(); k++) {
                    char ch = line.charAt(k);
                    if (ch == '\\' && k + 1 < line.length()) {
                        char nx = line.charAt(k + 1);
                        if (line.startsWith("begin{", k + 1)) envs++;
                        else if (line.startsWith("end{", k + 1)) envs = Math.max(0, envs - 1);
                        if (!display) {
                            if (nx == '[') bracket = true;
                            else if (nx == ']') bracket = false;
                            else if (nx == '(') paren = true;
                            else if (nx == ')') paren = false;
                        }
                        k++;
                    } else if (ch == '$' && k + 1 < line.length() && line.charAt(k + 1) == '$' && !bracket) {
                        display = !display;
                        k++;
                    }
                }
            }
            lineStart = nl + 1;
            i = nl + 1;
            if (!fence && !display && !bracket && !paren && envs == 0) {
                if (lineStart - from > MAX_PIECE && best > from) return best;
                best = lineStart;
            }
        }
        if (best > from) return best;
        // No finished line: a finished sentence of the line being written, if it is plain.
        if (fence || display || bracket || paren || envs > 0) return from;
        return sentenceCut(t, lineStart, n, from);
    }

    /** After the last sentence end in t[lineStart, end) that splits nothing; {@code from} if none. */
    private static int sentenceCut(String t, int lineStart, int end, int from) {
        String line = t.substring(lineStart, end);
        String trimmed = line.trim();
        // A table row or the start of a code block: wait for the whole line.
        if (trimmed.startsWith("|") || trimmed.startsWith("```") || trimmed.startsWith("~~~")) return from;
        int found = -1;
        int dollars = 0, ticks = 0, stars = 0, bolds = 0, unders = 0, square = 0, round = 0;
        for (int k = 0; k < line.length(); k++) {
            char ch = line.charAt(k);
            if (ch == '\\') {
                k++;
                continue;
            }
            if (ch == '$') dollars++;
            else if (ch == '`') ticks++;
            else if (ch == '*') {
                // "**" is one mark (bold), a single one another (italic).
                if (k + 1 < line.length() && line.charAt(k + 1) == '*') {
                    bolds++;
                    k++;
                } else {
                    stars++;
                }
                continue;
            }
            else if (ch == '_') unders++;
            else if (ch == '[') square++;
            else if (ch == ']') square--;
            else if (ch == '(') round++;
            else if (ch == ')') round--;
            if (ch != '.' && ch != '!' && ch != '?') continue;
            // The sentence's end is the mark (and any closing marks right after it), then a
            // space, then more text: the next sentence has begun, so this one is done.
            int j = k + 1;
            while (j < line.length() && "\"'»“”)*".indexOf(line.charAt(j)) >= 0) j++;
            if (j >= line.length() || line.charAt(j) != ' ') continue;
            int s = j;
            while (s < line.length() && line.charAt(s) == ' ') s++;
            if (s >= line.length()) continue;
            if ((dollars & 1) != 0 || (ticks & 1) != 0 || square != 0 || round != 0) continue;
            // Emphasis must be closed where the piece ends (marks right after the mark count).
            int st = stars, bo = bolds;
            for (int q = k + 1; q < j; q++) {
                if (line.charAt(q) != '*') continue;
                if (q + 1 < j && line.charAt(q + 1) == '*') {
                    bo++;
                    q++;
                } else {
                    st++;
                }
            }
            if ((st & 1) != 0 || (bo & 1) != 0 || (unders & 1) != 0) continue;
            if (ch == '.' && !sentenceDot(line, k, s)) continue;
            if (lineStart + s - from < MIN_SENTENCE) continue;
            found = s;
        }
        return found < 0 ? from : lineStart + found;
    }

    /**
     * A full stop at {@code k} ends a sentence, not an abbreviation or a number ("z. B.",
     * "Dr. Müller", "ca. 5", "3.5", "1. Punkt"): the word before has three letters or more
     * and what follows at {@code next} starts with a capital or a digit.
     */
    private static boolean sentenceDot(String line, int k, int next) {
        int w = k;
        while (w > 0 && Character.isLetter(line.charAt(w - 1))) w--;
        if (k - w < 3) {
            // "…fertig)." or a formula's end are fine; a short word or a number is not.
            char before = k > 0 ? line.charAt(k - 1) : ' ';
            if (Character.isLetterOrDigit(before) || before == ' ') return false;
        }
        char c = line.charAt(next);
        return Character.isUpperCase(c) || Character.isDigit(c) || c == '"' || c == '„' || c == '*';
    }
}
