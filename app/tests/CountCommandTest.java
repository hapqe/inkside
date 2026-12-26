package me.hapke.inkside;

import java.io.File;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** CountCommand: which messages are "count a…", and what they do to counters.md. */
public class CountCommandTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL " + what);
        }
    }

    private static void parses(String msg, CountCommand.Op op, String letter, String value) {
        CountCommand.Parsed p = CountCommand.parse(msg);
        boolean ok = p != null && p.op == op
                && (letter == null ? p.letter == null : letter.equals(p.letter))
                && (value == null ? p.value == null : p.value != null && p.value.compareTo(new BigDecimal(value)) == 0);
        check(ok, "\"" + msg + "\" → " + (p == null ? "null" : p.op + " " + p.letter + " " + p.value));
    }

    private static void ordinary(String msg) {
        check(CountCommand.parse(msg) == null, "ordinary: \"" + msg + "\"");
    }

    private static CountCommand.Result run(File f, File lock, String msg) throws Exception {
        CountCommand.Parsed p = CountCommand.parse(msg);
        check(p != null, "command: " + msg);
        return CountCommand.run(f, p, lock);
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        CountCommand.Op SHOW = CountCommand.Op.SHOW, SET = CountCommand.Op.SET, ADD = CountCommand.Op.ADD;
        parses("count a", SHOW, "a", null);
        parses("Count A.", SHOW, "a", null);
        parses("  count b?  ", SHOW, "b", null);
        parses("count a = 5", SET, "a", "5");
        parses("count a=5", SET, "a", "5");
        parses("count a = -3", SET, "a", "-3");
        parses("Count A equals 12.", SET, "a", "12");
        parses("count a is 7", SET, "a", "7");
        parses("count a = 2.5", SET, "a", "2.5");
        parses("count a = 2,5", SET, "a", "2.5");
        parses("count a++", ADD, "a", "1");
        parses("count a ++", ADD, "a", "1");
        parses("Count A plus plus.", ADD, "a", "1");
        parses("count a += 3", ADD, "a", "3");
        parses("count a+=3", ADD, "a", "3");
        parses("Count A plus equals 3.", ADD, "a", "3");
        parses("count a plus 3", ADD, "a", "3");
        parses("count a--", ADD, "a", "-1");
        parses("count a -= 2", ADD, "a", "-2");
        parses("count ä++", ADD, "ä", "1");
        parses("count", CountCommand.Op.SHOW_ALL, null, null);
        parses("Counters.", CountCommand.Op.SHOW_ALL, null, null);

        ordinary("count all the apples");
        ordinary("count ab");
        ordinary("count a few things for me");
        ordinary("count 5");
        ordinary("count a = five");
        ordinary("count a and b");
        ordinary("Can you count a list?");
        ordinary("account a");
        ordinary("");
        ordinary(null);

        check(CountCommand.format(new BigDecimal("5.00")).equals("5"), "format 5.00");
        check(CountCommand.format(new BigDecimal("10")).equals("10"), "format 10 (not 1E+1)");
        check(CountCommand.format(new BigDecimal("2.50")).equals("2.5"), "format 2.50");

        File dir = Files.createTempDirectory("count-test").toFile();
        File f = new File(dir, CountCommand.FILE_NAME);
        File lock = new File(dir, "lock/count.lock");

        // Reading never makes the file.
        check(run(f, lock, "count a").value.signum() == 0, "unset counts 0");
        check(!f.exists(), "show does not create counters.md");
        check(run(f, lock, "count").all.isEmpty(), "no counters yet");

        check(run(f, lock, "count a++").value.intValue() == 1, "a++ → 1");
        check(run(f, lock, "count a++").value.intValue() == 2, "a++ → 2");
        check(run(f, lock, "count a += 10").value.intValue() == 12, "a += 10 → 12");
        check(run(f, lock, "count b = 4").value.intValue() == 4, "b = 4");
        check(run(f, lock, "count B--").value.intValue() == 3, "B-- → 3 (same as b)");
        check(run(f, lock, "Count A.").value.intValue() == 12, "show a → 12");
        check(read(f).equals("# Counters\n\na = 12\nb = 3\n"), "file: " + read(f));
        check(run(f, lock, "count").all.equals("a = 12, b = 3"), "all");

        // Edited by hand: notes kept, a bullet kept, the counter changed in place.
        Files.write(f.toPath(), "# Counters\n\nPushups this week:\n- a = 12\nb: 3\n".getBytes(StandardCharsets.UTF_8));
        check(run(f, lock, "count a++").value.intValue() == 13, "a++ on edited file");
        check(read(f).equals("# Counters\n\nPushups this week:\n- a = 13\nb: 3\n"), "edited file kept: " + read(f));
        check(run(f, lock, "count b").value.intValue() == 3, "b: 3 read");
        run(f, lock, "count c = 1.5");
        check(read(f).endsWith("b: 3\nc = 1.5\n"), "new counter at the end: " + read(f));

        CountCommand.Parsed p = CountCommand.parse("count a += 2");
        check(CountCommand.message(p, new CountCommand.Result(new BigDecimal(15), null)).equals("a = 15  (+2)"),
                "message add");
        check(CountCommand.message(CountCommand.parse("count a--"), new CountCommand.Result(new BigDecimal(14), null))
                .equals("a = 14  (−1)"), "message sub");

        if (failures > 0) {
            System.out.println(failures + " failed");
            System.exit(1);
        }
        System.out.println("CountCommand: all passed");
    }
}
