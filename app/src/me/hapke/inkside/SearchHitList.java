package me.hapke.inkside;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The order the search bar's previous/next walk the results in. */
final class SearchHitList {
    private SearchHitList() {}

    static final class Hit {
        final String path;
        /** The PDF's own page index. */
        final int page;
        /** {x, y, w, h} as fractions of the page as shown. */
        final List<float[]> rects;

        Hit(String path, int page, List<float[]> rects) {
            this.path = path;
            this.page = page;
            this.rects = rects;
        }

        float coord(int i) {
            return rects.isEmpty() ? 0f : rects.get(0)[i];
        }
    }

    /**
     * Handwriting and PDF text as one list. Documents stay in the order the results panel lists
     * them; inside a document the hits run in reading order, so "next" never jumps back up.
     */
    static List<Hit> readingOrder(List<Hit> ink, List<Hit> text) {
        List<Hit> all = new ArrayList<>(ink);
        all.addAll(text);
        Map<String, Integer> docRank = new HashMap<>();
        for (Hit h : all) docRank.putIfAbsent(h.path, docRank.size());
        Collections.sort(all, (a, b) -> {
            int c = Integer.compare(docRank.get(a.path), docRank.get(b.path));
            if (c == 0) c = Integer.compare(a.page, b.page);
            if (c == 0) c = Float.compare(a.coord(1), b.coord(1));
            if (c == 0) c = Float.compare(a.coord(0), b.coord(0));
            return c;
        });
        return all;
    }

    /** {@code index} moved by {@code delta}, going round at either end. */
    static int step(int index, int delta, int size) {
        return size <= 0 ? 0 : ((index + delta) % size + size) % size;
    }

    /** Whether a workspace path is {@code dir} or lies in it; {@code dir} "." is the whole workspace. */
    static boolean inFolder(String path, String dir) {
        if (path == null || path.isEmpty()) return false;
        return ".".equals(dir) || path.equals(dir) || path.startsWith(dir + "/");
    }
}
