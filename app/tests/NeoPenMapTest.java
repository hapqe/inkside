package me.hapke.inkside;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Run: run_neopen_map_test.sh. */
public class NeoPenMapTest {
    static int failed;
    static final NeoPenMap.Look PLAIN = NeoPenMap.Look.of(new JSONObject());

    static void check(String name, boolean ok) {
        System.out.println((ok ? "ok    " : "FAIL  ") + name);
        if (!ok) failed++;
    }

    static List<NeoPenMap.Place> pages(int n) {
        List<NeoPenMap.Place> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(new NeoPenMap.Place());
        return out;
    }

    static float[] samples(JSONObject stroke) {
        byte[] raw = android.util.Base64.decode(stroke.optString("packed"), android.util.Base64.NO_WRAP);
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[raw.length / 4];
        for (int i = 0; i < out.length; i++) out[i] = b.getFloat();
        return out;
    }

    static JSONArray pts(double... xy) throws Exception {
        JSONArray a = new JSONArray();
        for (int i = 0; i + 1 < xy.length; i += 2) a.put(new JSONArray().put(xy[i]).put(xy[i + 1]));
        return a;
    }

    public static void main(String[] args) throws Exception {
        JSONArray slots = new JSONArray();

        NeoPenMap.Binding a = NeoPenMap.allocate(slots, "A.pdf", pages(3), 1000);
        check("new document: patterns A1..A3", a.slots[0] == 0 && a.slots[1] == 1 && a.slots[2] == 2);
        NeoPenMap.Binding b = NeoPenMap.allocate(slots, "B.pdf", pages(2), 2000);
        check("next document: the next free ones", b.slots[0] == 3 && b.slots[1] == 4 && b.displaced.isEmpty());
        NeoPenMap.Binding again = NeoPenMap.allocate(slots, "A.pdf", pages(4), 3000);
        check("printed again: same patterns, one more page", again.slots[0] == 0 && again.slots[1] == 1
                && again.slots[2] == 2 && again.slots[3] == 5);

        NeoPenMap.Binding big = NeoPenMap.allocate(slots, "C.pdf", pages(44), 4000);
        check("the rest fills up", big.slots[0] == 6 && big.slots[43] == 49 && big.displaced.isEmpty());
        NeoPenMap.Binding d = NeoPenMap.allocate(slots, "D.pdf", pages(1), 5000);
        check("all taken: the oldest (B, given out at 2000) is reused", d.slots[0] == 3 && d.displaced.contains("B.pdf"));
        check("too many pages refused", throwsOn(() -> NeoPenMap.allocate(slots, "E.pdf", pages(51), 6000)));

        // A stroke on an A4 page of a new document: mm on the sheet → page points, page 2 below page 1.
        NeoPenMap.Place p = NeoPenMap.Place.of(slots.getJSONObject(1)); // A.pdf, page 2
        JSONObject rec = NeoPenMap.record(p, pts(10, 20, 30, 20), 0, 0, 0xFF000000, "black", PLAIN);
        float[] s = samples(rec);
        float k = 72f / 25.4f;
        check("x: mm on paper = mm on the page", Math.abs(s[0] - 10 * k) < 0.01 && Math.abs(s[3] - 30 * k) < 0.01);
        check("y: on the second page", Math.abs(s[1] - (842 + 28 + 20 * k)) < 0.01);
        check("pen width and colour", s[2] == NeoPenMap.PEN_WIDTH && rec.getInt("color") == 0xFF000000);
        rec = NeoPenMap.record(p, pts(10, 20), 2, -1, 0xFF000000, "black", PLAIN);
        s = samples(rec);
        check("the lined-up offset is taken off", Math.abs(s[0] - 8 * k) < 0.01 && Math.abs(s[1] - (870 + 21 * k)) < 0.01);

        // Pressure and thickness.
        JSONArray hard = new JSONArray(), soft = new JSONArray(), growing = new JSONArray();
        for (int i = 0; i < 20; i++) {
            hard.put(new JSONArray().put(10 + i).put(20).put(1.0));
            soft.put(new JSONArray().put(10 + i).put(20).put(0.1));
            growing.put(new JSONArray().put(10 + i).put(20).put(i == 0 ? 1.0 : i / 20.0));
        }
        float h = samples(NeoPenMap.record(p, hard, 0, 0, 0, "x", PLAIN))[2], l = samples(NeoPenMap.record(p, soft, 0, 0, 0, "x", PLAIN))[2];
        check("pressed hard: thicker; softly: thinner", Math.abs(h - 2.2 * 1.2) < 0.001 && Math.abs(l - 2.2 * 0.48) < 0.001);
        s = samples(NeoPenMap.record(p, growing, 0, 0, 0, "x", PLAIN));
        check("the width follows the pen along the stroke", s[59] > s[29] && s[29] > s[14]);
        check("no blob where the pen touches down", s[2] == s[11] && s[2] < 2.2 * 0.6);
        NeoPenMap.Look thick = NeoPenMap.Look.of(new JSONObject().put("thickness", "4.4").put("pressure", "0"));
        check("thickness set, pressure off: evenly that thick", samples(NeoPenMap.record(p, soft, 0, 0, 0, "x", thick))[2] == 4.4f
                && samples(NeoPenMap.record(p, hard, 0, 0, 0, "x", thick))[59] == 4.4f);
        NeoPenMap.Look odd = NeoPenMap.Look.of(new JSONObject().put("thickness", "abc").put("pressure", ""));
        check("settings that are no numbers: the defaults", odd.width == NeoPenMap.PEN_WIDTH && odd.sensitivity == 1f);
        check("half the pressure setting: half the difference",
                Math.abs(NeoPenMap.Look.of(new JSONObject().put("pressure", "50")).at(1f) - 2.2 * 1.1) < 0.001);

        // A letter-size page fitted onto A4 (scaled, centred).
        NeoPenMap.Place q = new NeoPenMap.Place();
        q.pw = 612;
        q.ph = 792;
        float scale = Math.min(595.28f / 612, 841.89f / 792);
        q.fit = 1f / scale;
        q.ox = (595.28f - 612 * scale) / 2;
        q.oy = (841.89f - 792 * scale) / 2;
        q.doc = "L.pdf";
        float atX = q.ox / k, atY = q.oy / k; // the content's top left, in mm on the sheet
        s = samples(NeoPenMap.record(q, pts(atX, atY), 0, 0, 0, "x", PLAIN));
        check("fitted page: its corner on the sheet is its corner", Math.abs(s[0]) < 0.01 && Math.abs(s[1]) < 0.01);

        // Lining up: a tap near the circle on the first page of a printout.
        JSONObject cal = new JSONObject().put("done", false).put("pageOffset", 0).put("dx", 0).put("dy", 0);
        check("a line is not a tap", !NeoPenMap.lineUp(cal, slots, "3.27.1", 1, pts(16, 34, 30, 34)));
        check("a dot on page 2 of a printout is not the tap", !NeoPenMap.lineUp(cal, slots, "3.27.1", 2, pts(16, 34, 16.3, 34.2)));
        check("a dot far from the circle is not the tap", !NeoPenMap.lineUp(cal, slots, "3.27.1", 1, pts(100, 200, 100.2, 200)));
        check("the tap on A1", NeoPenMap.lineUp(cal, slots, "3.27.1", 1, pts(17, 35.5, 17.2, 35.5)));
        check("… keeps the numbering and the offset", cal.getBoolean("done") && cal.getInt("pageOffset") == 0
                && Math.abs(cal.getDouble("dx") - 1.1) < 0.01 && Math.abs(cal.getDouble("dy") - 1.5) < 0.01
                && cal.getString("note").equals("3.27.1"));
        JSONObject cal2 = new JSONObject().put("done", false).put("pageOffset", 0);
        check("patterns numbered differently: the tap on the newest printout's first page",
                NeoPenMap.lineUp(cal2, slots, "3.27.9", 77, pts(16, 34)) && cal2.getInt("pageOffset") == 77 - 1 - 3);

        if (failed > 0) {
            System.out.println(failed + " failed");
            System.exit(1);
        }
        System.out.println("all passed");
    }

    interface Run {
        void run() throws Exception;
    }

    static boolean throwsOn(Run r) {
        try {
            r.run();
            return false;
        } catch (Exception e) {
            return true;
        }
    }
}
