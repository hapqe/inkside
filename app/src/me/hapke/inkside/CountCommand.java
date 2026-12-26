package me.hapke.inkside;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Counters under a letter, kept by chat messages that never reach the chat (like
 * {@link AppendCommand}):
 *
 * <pre>
 * count a          → tells a's count
 * count a = 5      → sets it
 * count a++        → one more
 * count a += 3     → three more
 * count a--, count a -= 3   → fewer
 * count            → all counters
 * </pre>
 *
 * Dictation works too: "Count A.", "count a plus plus", "count a plus equals 3", "count a
 * equals 5", "count a is 5". The whole message must be the command, so "count a few things"
 * stays a chat message. Letters are the same in either case ("A" is {@code a}), as dictation
 * capitalises at will. A counter never set counts 0.
 * <p>
 * The counters live in {@code counters.md} at the top of the workspace, one {@code a = 5} line
 * each, so they sync to every device and can be read or edited by hand.
 * <p>
 * Free of Android classes, so it can be tested on the computer (tests/CountCommandTest.java).
 */
final class CountCommand {
    static final String FILE_NAME = "counters.md";

    enum Op { SHOW, SHOW_ALL, SET, ADD }

    /** What a message asked for. */
    static final class Parsed {
        final Op op;
        /** The counter's letter, lower case; null for {@link Op#SHOW_ALL}. */
        final String letter;
        /** The value to set or add (negative to take away); null for the SHOW ops. */
        final BigDecimal value;

        Parsed(Op op, String letter, BigDecimal value) {
            this.op = op;
            this.letter = letter;
            this.value = value;
        }
    }

    private static final String NUM = "([-+−]?\\s*\\d+(?:[.,]\\d+)?)";
    private static final Pattern ALL = Pattern.compile(
            "^\\s*(?:show\\s+)?(?:the\\s+|all\\s+)?count(?:s|ers)?\\s*[.!?]*\\s*$",
            Pattern.CASE_INSENSITIVE);
    /** "count a" and what follows the letter; the letter stands alone (not "count all"). */
    private static final Pattern HEAD = Pattern.compile(
            "^\\s*count\\s+(\\p{L})(?![\\p{L}\\p{N}_])\\s*(.*?)\\s*[.!?]*\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern INC = Pattern.compile(
            "^(?:\\+\\s*\\+|plus\\s*plus)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DEC = Pattern.compile(
            "^(?:-\\s*-|−\\s*−|minus\\s*minus)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern ADD = Pattern.compile(
            "^(?:\\+\\s*=|plus\\s*equals?|plus)\\s*" + NUM + "$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SUB = Pattern.compile(
            "^(?:[-−]\\s*=|minus\\s*equals?|minus)\\s*" + NUM + "$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SET = Pattern.compile(
            "^(?:=|:=|:|equals?|is|to)\\s*" + NUM + "$", Pattern.CASE_INSENSITIVE);
    /** A counter's line in the file: "a = 5" (a list dash or "**" around it are fine). */
    private static final Pattern LINE = Pattern.compile(
            "^\\s*(?:[-*+]\\s+)?\\**\\s*(\\p{L})\\s*\\**\\s*[=:]\\s*\\**\\s*" + NUM + "\\s*\\**\\s*$");

    /** Saves in one process go one at a time ({@link FileLock} is per process, not per thread). */
    private static final ReentrantLock LOCK = new ReentrantLock();

    private CountCommand() {}

    /** The command in {@code message}, or null when it is an ordinary message. */
    static Parsed parse(String message) {
        if (message == null) return null;
        String m = message.trim();
        if (m.isEmpty()) return null;
        if (ALL.matcher(m).matches()) return new Parsed(Op.SHOW_ALL, null, null);
        Matcher h = HEAD.matcher(m);
        if (!h.matches()) return null;
        String letter = h.group(1).toLowerCase(Locale.ROOT);
        String rest = h.group(2).trim();
        if (rest.isEmpty()) return new Parsed(Op.SHOW, letter, null);
        if (INC.matcher(rest).matches()) return new Parsed(Op.ADD, letter, BigDecimal.ONE);
        if (DEC.matcher(rest).matches()) return new Parsed(Op.ADD, letter, BigDecimal.ONE.negate());
        Matcher x;
        if ((x = ADD.matcher(rest)).matches()) return new Parsed(Op.ADD, letter, number(x.group(1)));
        if ((x = SUB.matcher(rest)).matches()) return new Parsed(Op.ADD, letter, number(x.group(1)).negate());
        if ((x = SET.matcher(rest)).matches()) return new Parsed(Op.SET, letter, number(x.group(1)));
        return null;
    }

    private static BigDecimal number(String s) {
        String n = s.replace('−', '-').replace(',', '.').replaceAll("\\s+", "");
        if (n.startsWith("+")) n = n.substring(1);
        return new BigDecimal(n);
    }

    /** {@code v} as written back: "5", "2.5", never "5.0" or "1E+1". */
    static String format(BigDecimal v) {
        if (v.signum() == 0) return "0";
        return v.stripTrailingZeros().toPlainString();
    }

    /** What {@link #run} found or did, for the note shown. */
    static final class Result {
        /** The counter's value after the command; null for {@link Op#SHOW_ALL}. */
        final BigDecimal value;
        /** For {@link Op#SHOW_ALL}: "a = 5, b = 2"; "" when there are none. */
        final String all;

        Result(BigDecimal value, String all) {
            this.value = value;
            this.all = all;
        }
    }

    /** One line of the note shown for {@code p} once {@code r} is in. */
    static String message(Parsed p, Result r) {
        switch (p.op) {
            case SHOW_ALL:
                return r.all.isEmpty() ? "No counters yet — \"count a++\" starts one" : r.all;
            case SHOW:
                return p.letter + " = " + format(r.value);
            case SET:
                return p.letter + " set to " + format(r.value);
            default:
                String step = (p.value.signum() < 0 ? "−" : "+") + format(p.value.abs());
                return p.letter + " = " + format(r.value) + "  (" + step + ")";
        }
    }

    /** The counters in {@code text} (a counters.md), in order; a letter twice counts once, the first. */
    static List<String[]> read(String text) {
        List<String[]> out = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            Matcher m = LINE.matcher(line);
            if (!m.matches()) continue;
            String l = m.group(1).toLowerCase(Locale.ROOT);
            boolean seen = false;
            for (String[] e : out) if (e[0].equals(l)) seen = true;
            if (!seen) out.add(new String[] {l, format(number(m.group(2)))});
        }
        return out;
    }

    /** {@code letter}'s count in {@code text}, 0 when it has none. */
    static BigDecimal valueOf(String text, String letter) {
        for (String[] e : read(text)) if (e[0].equals(letter)) return new BigDecimal(e[1]);
        return BigDecimal.ZERO;
    }

    /**
     * {@code text} with {@code letter} at {@code value}: its line changed in place, everything
     * else (headings, notes the user wrote) kept; a new counter goes at the end.
     */
    static String with(String text, String letter, BigDecimal value) {
        String entry = letter + " = " + format(value);
        if (text.trim().isEmpty()) return "# Counters\n\n" + entry + "\n";
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            Matcher m = LINE.matcher(lines[i]);
            if (m.matches() && m.group(1).toLowerCase(Locale.ROOT).equals(letter)) {
                String body = lines[i].replaceFirst("^\\s+", "");
                String indent = lines[i].substring(0, lines[i].length() - body.length());
                String bullet = body.matches("^[-*+]\\s.*") ? body.substring(0, 2) : "";
                lines[i] = indent + bullet + entry;
                return String.join("\n", lines);
            }
        }
        String t = text;
        if (!t.endsWith("\n")) t += "\n";
        return t + entry + "\n";
    }

    /**
     * Carries out {@code p} on {@code file} (counters.md, made when missing and only when a
     * counter changes), under a lock in this process and a file lock on {@code lockFile}
     * across processes (the Quick chat popup runs apart from the app). Returns what it found.
     */
    static Result run(File file, Parsed p, File lockFile) throws IOException {
        LOCK.lock();
        try {
            File ld = lockFile.getParentFile();
            if (ld != null && !ld.isDirectory() && !ld.mkdirs()) throw new IOException("cannot create " + ld);
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                String text = file.isFile()
                        ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).replace("\r\n", "\n")
                        : "";
                if (p.op == Op.SHOW_ALL) {
                    StringBuilder sb = new StringBuilder();
                    for (String[] e : read(text)) {
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(e[0]).append(" = ").append(e[1]);
                    }
                    return new Result(null, sb.toString());
                }
                BigDecimal now = valueOf(text, p.letter);
                if (p.op == Op.SHOW) return new Result(now, null);
                BigDecimal next = p.op == Op.SET ? p.value : now.add(p.value);
                write(file, with(text, p.letter, next));
                return new Result(next, null);
            }
        } finally {
            LOCK.unlock();
        }
    }

    /** Whole or not at all: a half-written counters.md would lose the other counters. */
    private static void write(File file, String text) throws IOException {
        File dir = file.getAbsoluteFile().getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File tmp = new File(dir, "." + file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Told on {@link #WORKER}'s thread how {@link #runLater} went. */
    interface Done {
        void done(Result result, Exception error);
    }

    private static final java.util.concurrent.ExecutorService WORKER =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** {@link #run} on {@code root}'s counters.md, off the main thread; {@code done} hears back there. */
    static void runLater(File root, Parsed p, File lockFile, Done done) {
        WORKER.execute(() -> {
            try {
                done.done(run(new File(root, FILE_NAME), p, lockFile), null);
            } catch (Exception e) {
                done.done(null, e);
            }
        });
    }
}
