package me.hapke.inkside;

import java.util.List;

/** Run: javac -d /tmp/im ../src/me/hapke/inkside/InkMerge.java InkMergeTest.java && java -cp /tmp/im me.hapke.inkside.InkMergeTest */
public class InkMergeTest {
    static int failed;

    static void check(String name, String[] base, String[] mine, String[] theirs, String want) {
        check(name, base, mine, theirs, null, want);
    }

    static void check(String name, String[] base, String[] mine, String[] theirs, String blank, String want) {
        List<InkMerge.Out> got = InkMerge.plan(base, mine, theirs, blank);
        StringBuilder sb = new StringBuilder();
        for (InkMerge.Out o : got) sb.append(sb.length() > 0 ? " " : "").append(o);
        boolean ok = sb.toString().equals(want);
        System.out.println((ok ? "ok    " : "FAIL  ") + name + (ok ? "" : "\n      want " + want + "\n      got  " + sb));
        if (!ok) failed++;
    }

    static String[] p(String... s) {
        return s;
    }

    public static void main(String[] args) {
        check("nothing changed", p("a", "b", "c"), p("a", "b", "c"), p("a", "b", "c"), "M0 M1 M2");
        check("only the other side drew on page 2", p("a", "b", "c"), p("a", "b", "c"), p("a", "B", "c"), "M0 T1 M2");
        check("only this side drew on page 2", p("a", "b", "c"), p("a", "B", "c"), p("a", "b", "c"), "M0 M1 M2");
        check("each side drew on a different page", p("a", "b", "c"), p("A", "b", "c"), p("a", "b", "C"), "M0 M1 T2");
        check("both drew on the same page: conflict", p("a", "b", "c"), p("a", "B1", "c"), p("a", "B2", "c"), "M0 C(1,1) M2");
        check("both made the same change: no conflict", p("a", "b", "c"), p("a", "B", "c"), p("a", "B", "c"), "M0 M1 M2");
        check("a new page on both at the end: conflict", p("a", "b"), p("a", "b", "x"), p("a", "b", "y"), "M0 M1 C(2,2)");
        check("a new page on one side only", p("a", "b"), p("a", "b", "x"), p("a", "b"), "M0 M1 M2");
        check("a new page on the other side only", p("a", "b"), p("a", "b"), p("a", "b", "y"), "M0 M1 T2");
        check("a page added above on one side, ink below on the other",
                p("a", "b", "c"), p("n", "a", "b", "c"), p("a", "b", "C"), "M0 M1 M2 T2");
        check("a page deleted on one side, the rest untouched", p("a", "b", "c"), p("a", "c"), p("a", "b", "c"), "M0 M1");
        check("deleted on one side, edited on the other: the edit stays",
                p("a", "b", "c"), p("a", "c"), p("a", "B", "c"), "M0 T1 M1");
        check("two new pages here, one there", p("a"), p("a", "x1", "x2"), p("a", "y"), "M0 C(1,1) M2");
        check("both changed neighbouring pages and one also edited the other's",
                p("a", "b", "c"), p("A", "B", "c"), p("a", "B2", "c"), "M0 C(1,1) M2");
        check("no base: equal pages merge, different ones conflict",
                null, p("a", "b", "c"), p("a", "B", "c"), "M0 C(1,1) M2");
        check("no base: an extra page on one side is kept", null, p("a", "b"), p("a", "b", "y"), "M0 M1 T2");
        check("empty base (first sync): different pages conflict", p(), p("x"), p("y"), "C(0,0)");
        check("a blank page added here, a written one there: the written one, no conflict",
                p("a", "b"), p("a", "b", "_"), p("a", "b", "y", "z"), "_", "M0 M1 T2 T3");
        check("a written page added here, a blank one there: the written one",
                p("a", "b"), p("a", "b", "x"), p("a", "b", "_"), "_", "M0 M1 M2");
        check("a blank page added on both: once", p("a"), p("a", "_"), p("a", "_"), "_", "M0 M1");
        check("no base: a blank page against a written one is no conflict",
                null, p("a", "_"), p("a", "y"), "_", "M0 T1");
        check("written pages on both still conflict when a blank is known",
                p("a"), p("a", "x"), p("a", "y"), "_", "M0 C(1,1)");
        // ---- deletions ----
        check("the same page deleted on both: gone once", p("a", "b", "c"), p("a", "c"), p("a", "c"), "M0 M1");
        check("different pages deleted on each side: both gone", p("a", "b", "c", "d"), p("a", "c", "d"), p("a", "b", "d"), "M0 M2");
        check("everything deleted on one side, nothing changed on the other: all gone", p("a", "b"), p(), p("a", "b"), "");
        check("everything deleted here, a page edited there: the edit stays", p("a", "b"), p(), p("a", "B"), "T1");
        check("deleted on one side, edited on the other, neighbours untouched",
                p("a", "b", "c", "d"), p("a", "b", "d"), p("a", "b", "C", "d"), "M0 M1 T2 M2");
        // ---- repeated pages ----
        check("two identical pages, one edited there", p("x", "x", "x"), p("x", "x", "x"), p("x", "X", "x"), "M0 T1 M2");
        check("two identical blank pages added on both: kept twice, not four times",
                p("a"), p("a", "_", "_"), p("a", "_", "_"), "_", "M0 M1 M2");
        check("identical pages added on both at the end: once", p("a"), p("a", "n"), p("a", "n"), "M0 M1");
        // ---- moves and insertions ----
        check("pages added at both ends on different sides", p("a", "b"), p("x", "a", "b"), p("a", "b", "y"), "M0 M1 M2 T2");
        check("two pages swapped here, untouched there: the swap", p("a", "b"), p("b", "a"), p("a", "b"), "M0 M1");
        check("two pages swapped there, untouched here: the swap", p("a", "b"), p("a", "b"), p("b", "a"), "M1 T1");
        check("a page inserted in the middle on both, different: conflict",
                p("a", "b"), p("a", "x", "b"), p("a", "y", "b"), "M0 C(1,1) M2");
        check("pages inserted at different places on each side", p("a", "b", "c"), p("a", "x", "b", "c"), p("a", "b", "y", "c"), "M0 M1 M2 T2 M3");
        // ---- empty and lopsided ----
        check("everything empty", p(), p(), p(), "");
        check("no base and one side empty: the other's pages", null, p(), p("a", "b"), "T0 T1");
        check("no base, both empty", null, p(), p(), "");
        check("first sync, this side has pages, the other none: kept", p(), p("a", "b"), p(), "M0 M1");
        check("no base, blank on both: no conflict", null, p("_"), p("_"), "_", "M0");
        check("a blank page against a blank page plus a written one", p(), p("_"), p("_", "y"), "_", "M0 T1");

        // ---- every plan keeps each side's pages in order and never invents a page ----
        java.util.Random rnd = new java.util.Random(7);
        int bad = 0;
        String[] alpha = {"a", "b", "c", "d", "_", "x"};
        for (int n = 0; n < 3000; n++) {
            String[] base = rand(rnd, alpha, 6);
            String[] mine = mutate(rnd, base, alpha);
            String[] theirs = mutate(rnd, base, alpha);
            List<InkMerge.Out> got = InkMerge.plan(rnd.nextInt(5) == 0 ? null : base, mine, theirs, "_");
            int lastM = -1, lastT = -1;
            for (InkMerge.Out o : got) {
                if (o.mine < -1 || o.mine >= mine.length || o.theirs < -1 || o.theirs >= theirs.length
                        || (o.mine < 0 && o.theirs < 0) || (o.conflict && (o.mine < 0 || o.theirs < 0))) {
                    bad++;
                    break;
                }
                if (o.mine >= 0) {
                    if (o.mine <= lastM) {
                        bad++;
                        break;
                    }
                    lastM = o.mine;
                }
                if (o.theirs >= 0) {
                    if (o.theirs <= lastT) {
                        bad++;
                        break;
                    }
                    lastT = o.theirs;
                }
            }
            // A page only one side has, that the other never had, is never dropped.
            if (bad == 0) {
                java.util.Set<String> b = new java.util.HashSet<>(java.util.Arrays.asList(base));
                java.util.Set<String> out = new java.util.HashSet<>();
                for (InkMerge.Out o : got) {
                    if (o.mine >= 0) out.add(mine[o.mine]);
                    if (o.theirs >= 0) out.add(theirs[o.theirs]);
                }
                for (String[] side : new String[][]{mine, theirs}) {
                    for (String s : side) {
                        if (!b.contains(s) && !s.equals("_") && !out.contains(s)) {
                            bad++;
                            System.out.println("      lost " + s + " base=" + String.join("", base) + " mine=" + String.join("", mine)
                                    + " theirs=" + String.join("", theirs) + " got=" + got);
                        }
                    }
                }
            }
            if (bad > 0) break;
        }
        boolean fuzzOk = bad == 0;
        System.out.println((fuzzOk ? "ok    " : "FAIL  ") + "3000 random merges: pages in order, no page invented, no new writing lost");
        if (!fuzzOk) failed++;
        System.exit(failed == 0 ? 0 : 1);
    }

    static String[] rand(java.util.Random r, String[] alpha, int max) {
        String[] out = new String[r.nextInt(max + 1)];
        for (int i = 0; i < out.length; i++) out[i] = alpha[r.nextInt(alpha.length)];
        return out;
    }

    /** Some pages edited (a fresh, unique signature), deleted or added. */
    static int fresh;

    static String[] mutate(java.util.Random r, String[] base, String[] alpha) {
        List<String> out = new java.util.ArrayList<>(java.util.Arrays.asList(base));
        int edits = r.nextInt(3);
        for (int e = 0; e < edits; e++) {
            int k = r.nextInt(3);
            if (k == 0 && !out.isEmpty()) out.set(r.nextInt(out.size()), "n" + (fresh++));
            else if (k == 1 && !out.isEmpty()) out.remove(r.nextInt(out.size()));
            else out.add(r.nextInt(out.size() + 1), r.nextBoolean() ? "_" : "n" + (fresh++));
        }
        return out.toArray(new String[0]);
    }
}
