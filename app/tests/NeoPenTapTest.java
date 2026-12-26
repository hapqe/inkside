package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Run: run_neopen_tap_test.sh. With a strokes.jsonl of the NeoPen app as argument: how often its writing has one. */
public class NeoPenTapTest {
    static int failed;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name);
        if (!ok) failed++;
    }

    static long seq;

    static JSONObject stroke(long s, String pg, double... xy) throws Exception {
        JSONArray p = new JSONArray();
        for (int i = 0; i + 1 < xy.length; i += 2) p.put(new JSONArray().put(xy[i]).put(xy[i + 1]));
        return new JSONObject().put("seq", ++seq).put("s", s).put("pg", pg).put("p", p);
    }

    static JSONObject dot(long s, double x, double y) throws Exception {
        return stroke(s, "3.27.551.4", x, y, x + 0.1, y + 0.1);
    }

    static JSONObject line(long s, double x, double y) throws Exception {
        return stroke(s, "3.27.551.4", x, y, x + 5, y + 3);
    }

    static NeoPenTap.Scan scan(boolean settled, JSONObject... st) throws Exception {
        for (int i = 0; i < st.length; i++) st[i].put("seq", i + 1);
        return NeoPenTap.scan(new JSONArray(Arrays.asList(st)), 0, 0, null, settled);
    }

    public static void main(String[] args) throws Exception {
        NeoPenTap.Scan r = scan(true, line(1000, 20, 20), dot(2200, 22, 21), dot(2450, 22.6, 21.3));
        check("two dots at one spot after a pause: a double tap", r.taps.size() == 1 && r.taps.get(0).dots.size() == 2 && r.upTo == 3);
        check("where and on which page", Math.abs(r.taps.get(0).x - 22.05) < 0.01 && r.taps.get(0).page.equals("3.27.551.4"));

        r = scan(false, line(1000, 20, 20), dot(2200, 22, 21), dot(2450, 22.6, 21.3));
        check("just now: waits for quiet, the line before is let through", r.held && r.taps.isEmpty() && r.upTo == 1);
        NeoPenTap.Scan r2 = NeoPenTap.scan(new JSONArray().put(dot(2200, 22, 21)).put(dot(2450, 22.6, 21.3)), r.upTo, r.lastStart, r.lastPage, true);
        check("then it is one", r2.taps.size() == 1 && !r2.held);

        r = scan(false, line(1000, 20, 20), dot(2200, 22, 21));
        check("a single dot after a pause waits too", r.held && r.upTo == 1);
        r = scan(true, line(1000, 20, 20), dot(2200, 22, 21));
        check("and is writing when nothing follows", !r.held && r.taps.isEmpty() && r.upTo == 2);

        r = scan(false, line(1000, 20, 20), dot(1350, 22, 18), dot(1600, 23.5, 18));
        check("an ä in the flow: writing, not even waited for", !r.held && r.taps.isEmpty() && r.upTo == 3);
        r = scan(true, line(1000, 20, 20), dot(2200, 22, 18), dot(2450, 25, 18));
        check("two dots 3 mm apart: writing", r.taps.isEmpty() && r.upTo == 3);
        r = scan(true, line(1000, 20, 20), dot(2200, 22, 21), dot(2450, 22, 21), line(2800, 24, 20));
        check("writing goes on at once: no tap", r.taps.isEmpty() && r.upTo == 4);
        r = scan(true, line(1000, 20, 20), dot(2200, 22, 21), dot(2450, 22, 21), line(4000, 24, 20));
        check("writing goes on later: a tap", r.taps.size() == 1 && r.upTo == 4);
        r = scan(true, line(1000, 20, 20), dot(2200, 22, 21), dot(2450, 22, 21), dot(2700, 22.2, 21));
        check("a third hasty one belongs to it", r.taps.size() == 1 && r.taps.get(0).dots.size() == 3);
        r = scan(true, line(1000, 20, 20), dot(2200, 22, 21), dot(3400, 22, 21));
        check("two slow dots: writing", r.taps.isEmpty());
        r = scan(true, dot(2200, 22, 21), stroke(2450, "3.27.551.5", 22, 21, 22.1, 21));
        check("dots on two pages: writing", r.taps.isEmpty());
        r = scan(true, line(1000, 20, 20), dot(2200, 22, 21), dot(2450, 22, 21), dot(5000, 60, 90), dot(5250, 60, 90));
        check("two double taps", r.taps.size() == 2);

        // 3+4= on one line, a paragraph of two lines below, something far off.
        List<float[]> boxes = new ArrayList<>();
        boxes.add(new float[]{10, 10, 20, 20});
        boxes.add(new float[]{25, 14, 32, 17});
        boxes.add(new float[]{40, 10, 50, 21});
        boxes.add(new float[]{10, 60, 80, 70});
        boxes.add(new float[]{10, 76, 90, 86});
        boxes.add(new float[]{10, 300, 80, 310});
        check("line under the tap", Arrays.equals(NeoPenTap.line(boxes, 27, 15, 5, 12, 10), new float[]{10, 10, 50, 21}));
        check("block under the tap: both lines", Arrays.equals(NeoPenTap.block(boxes, 30, 62, 5, 12, 8), new float[]{10, 60, 90, 86}));
        check("nothing there", NeoPenTap.block(boxes, 150, 200, 5, 12, 8) == null && NeoPenTap.line(boxes, 150, 200, 5, 12, 10) == null);

        if (args.length > 0) {
            JSONArray all = new JSONArray();
            for (String l : java.nio.file.Files.readAllLines(java.nio.file.Paths.get(args[0]))) if (!l.isBlank()) all.put(new JSONObject(l));
            r = NeoPenTap.scan(all, 0, 0, null, true);
            System.out.println(all.length() + " strokes, double taps: " + r.taps.size());
            for (NeoPenTap.Tap t : r.taps) System.out.println("  " + t.page + " #" + t.dots.get(0).optLong("seq") + " (" + t.dots.size() + ")");
        }
        if (failed > 0) System.exit(1);
    }
}
