package me.hapke.inkside;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Plans how two devices' copies of one document's pages come together (a three-way merge, page by
 * page, like diff3 does with lines). Each page is reduced to a signature of what is on it (its
 * background and every stroke, image and text box, relative to the page's top), so a page that
 * only moved because a page was added above it still matches.
 *
 * <p>With the copy both devices last agreed on as the base: a page only one side changed is taken
 * from that side, a page both left alone stays, and a page both changed differently (or a new page
 * at the same place on both) is a conflict, for the person to settle. Without a base nothing tells
 * an edit from what was there, so every page that differs is a conflict.
 *
 * <p>A page with nothing on it never conflicts with one that has something: pulling past the end
 * adds a blank page, and one added on the phone while the tablet filled a new page there made the
 * person pick between their writing and nothing.
 */
final class InkMerge {
    private InkMerge() {}

    /** One page of the result. */
    static final class Out {
        /** The page's index in this device's copy, or -1. */
        final int mine;
        /** The page's index in the other copy, or -1. */
        final int theirs;
        /** Both changed it: {@link #mine} is shown, {@link #theirs} beside it, until one is chosen. */
        final boolean conflict;

        Out(int mine, int theirs, boolean conflict) {
            this.mine = mine;
            this.theirs = theirs;
            this.conflict = conflict;
        }

        /** Not a conflict: the page from this device's copy, else the other's. */
        boolean fromMine() {
            return mine >= 0;
        }

        @Override
        public String toString() {
            return conflict ? "C(" + mine + "," + theirs + ")" : mine >= 0 ? "M" + mine : "T" + theirs;
        }
    }

    /**
     * @param base the pages both last agreed on, or null when unknown
     * @return the result's pages in order
     */
    static List<Out> plan(String[] base, String[] mine, String[] theirs) {
        return plan(base, mine, theirs, null);
    }

    /** @param blank the signature of a page with nothing on it, or null when unknown */
    static List<Out> plan(String[] base, String[] mine, String[] theirs, String blank) {
        List<Out> out = new ArrayList<>();
        if (base == null) {
            settle(new String[0], mine, 0, mine.length, theirs, 0, theirs.length, out, false, blank);
            return out;
        }
        int[] bm = match(base, mine);
        int[] bt = match(base, theirs);
        int b = 0, m = 0, t = 0;
        for (int s = 0; s <= base.length; s++) {
            boolean end = s == base.length;
            if (!end && (bm[s] < 0 || bt[s] < 0 || bm[s] < m || bt[s] < t)) continue;
            int mEnd = end ? mine.length : bm[s];
            int tEnd = end ? theirs.length : bt[s];
            resolve(Arrays.copyOfRange(base, b, s), mine, m, mEnd, theirs, t, tEnd, out, blank);
            if (end) break;
            // Unchanged on both sides.
            out.add(new Out(bm[s], bt[s], false));
            b = s + 1;
            m = mEnd + 1;
            t = tEnd + 1;
        }
        return out;
    }

    /** A stretch between pages both kept: base[..] became mine[m0, m1) here and theirs[t0, t1) there. */
    private static void resolve(String[] base, String[] mine, int m0, int m1, String[] theirs, int t0, int t1,
                                List<Out> out, String blank) {
        boolean mineSame = same(base, mine, m0, m1);
        boolean theirsSame = same(base, theirs, t0, t1);
        if (mineSame) {
            for (int i = t0; i < t1; i++) out.add(new Out(-1, i, false));
        } else if (theirsSame || same(Arrays.copyOfRange(theirs, t0, t1), mine, m0, m1)) {
            for (int i = m0; i < m1; i++) out.add(new Out(i, -1, false));
        } else {
            settle(base, mine, m0, m1, theirs, t0, t1, out, true, blank);
        }
    }

    /**
     * Both changed this stretch. Pages that came out the same on both are taken once; between them
     * pages pair up in order: a pair where one side still has the base page takes the other side's
     * (only that side changed it), or a pair where one side's page is blank takes the other's (nothing
     * is lost), else it is a conflict. A page left over on one side is new there and is taken, unless
     * it is a base page (the other side deleted it); a pair of two different base pages is two
     * deletions, and neither is taken.
     */
    private static void settle(String[] base, String[] mine, int m0, int m1, String[] theirs, int t0, int t1,
                               List<Out> out, boolean haveBase, String blank) {
        String[] ms = Arrays.copyOfRange(mine, m0, m1);
        String[] ts = Arrays.copyOfRange(theirs, t0, t1);
        int[] mt = match(ms, ts);
        int m = 0, t = 0;
        for (int s = 0; s <= ms.length; s++) {
            boolean end = s == ms.length;
            if (!end && (mt[s] < 0 || mt[s] < t)) continue;
            int mEnd = end ? ms.length : s;
            int tEnd = end ? ts.length : mt[s];
            int k = 0;
            for (; m + k < mEnd && t + k < tEnd; k++) {
                int mi = m + k, ti = t + k;
                boolean mineIsBase = haveBase && contains(base, ms[mi]);
                boolean theirsIsBase = haveBase && contains(base, ts[ti]);
                boolean mineBlank = ms[mi].equals(blank), theirsBlank = ts[ti].equals(blank);
                // Each side still has a base page the other deleted here: both deletions stand
                // (as for a base page left over on one side, below), neither comes back.
                if (mineIsBase && theirsIsBase && !ms[mi].equals(ts[ti])) continue;
                if (mineIsBase && !theirsIsBase) out.add(new Out(-1, t0 + ti, false));
                else if (theirsIsBase && !mineIsBase) out.add(new Out(m0 + mi, -1, false));
                else if (mineBlank && !theirsBlank) out.add(new Out(-1, t0 + ti, false));
                else if (theirsBlank && !mineBlank) out.add(new Out(m0 + mi, -1, false));
                else out.add(new Out(m0 + mi, t0 + ti, true));
            }
            for (int mi = m + k; mi < mEnd; mi++) {
                if (!(haveBase && contains(base, ms[mi]))) out.add(new Out(m0 + mi, -1, false));
            }
            for (int ti = t + k; ti < tEnd; ti++) {
                if (!(haveBase && contains(base, ts[ti]))) out.add(new Out(-1, t0 + ti, false));
            }
            if (end) break;
            out.add(new Out(m0 + s, t0 + mt[s], false));
            m = s + 1;
            t = mt[s] + 1;
        }
    }

    private static boolean same(String[] a, String[] b, int b0, int b1) {
        if (a.length != b1 - b0) return false;
        for (int i = 0; i < a.length; i++) if (!a[i].equals(b[b0 + i])) return false;
        return true;
    }

    private static boolean contains(String[] a, String s) {
        for (String x : a) if (x.equals(s)) return true;
        return false;
    }

    /**
     * Longest common subsequence of {@code a} and {@code b}: for each index of {@code a}, the
     * index in {@code b} it is matched with, or -1. Matches only ever increase.
     */
    static int[] match(String[] a, String[] b) {
        int n = a.length, k = b.length;
        int[][] len = new int[n + 1][k + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = k - 1; j >= 0; j--) {
                len[i][j] = a[i].equals(b[j]) ? len[i + 1][j + 1] + 1 : Math.max(len[i + 1][j], len[i][j + 1]);
            }
        }
        int[] at = new int[n];
        Arrays.fill(at, -1);
        int i = 0, j = 0;
        while (i < n && j < k) {
            if (a[i].equals(b[j])) {
                at[i++] = j++;
            } else if (len[i + 1][j] >= len[i][j + 1]) {
                i++;
            } else {
                j++;
            }
        }
        return at;
    }
}
