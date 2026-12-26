package me.hapke.inkside;
import java.nio.charset.StandardCharsets;
public class WholeJsonTest {
    static int fails = 0;
    static void check(String s, boolean want) {
        boolean got = RemoteSync.wholeJson(s.getBytes(StandardCharsets.UTF_8));
        if (got != want) { fails++; System.out.println("FAIL " + want + " <- " + s); }
    }
    public static void main(String[] a) {
        check("{\"strokes\":[],\"images\":[]}", true);
        check("  {\"a\":\"}{][\\\"\",\"b\":[1,2,{\"c\":3}]}\n", true);
        check("[1,2]", true);
        check("{\"a\":[1,2", false);
        check("{\"a\":\"unterminated}", false);
        check("", false);
        check("{} {}", false);
        check("{\"a\":1}x", false);
        check("{\"a\":[}", false);
        check("null", false);
        StringBuilder big = new StringBuilder("{\"strokes\":[");
        for (int i = 0; i < 200000; i++) big.append(i == 0 ? "" : ",").append("{\"p\":\"AAAA\\\\\"}");
        big.append("]}");
        check(big.toString(), true);
        check(big.substring(0, big.length() - 1), false);
        System.out.println(fails == 0 ? "wholeJson: all ok" : fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
