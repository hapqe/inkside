package me.hapke.inkside;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class SearchHitListTest {
    private static int failures;

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + name);
        if (!ok) failures++;
    }

    private static SearchHitList.Hit hit(String path, int page, float y) {
        return new SearchHitList.Hit(path, page, Collections.singletonList(new float[]{0.1f, y, 0.2f, 0.02f}));
    }

    public static void main(String[] args) {
        SearchHitList.Hit inkB2 = hit("b.pdf", 2, 0.5f);
        SearchHitList.Hit inkB0 = hit("b.pdf", 0, 0.9f);
        SearchHitList.Hit textA0 = hit("a.pdf", 0, 0.1f);
        SearchHitList.Hit textB0 = hit("b.pdf", 0, 0.2f);
        SearchHitList.Hit textB2 = hit("b.pdf", 2, 0.1f);
        List<SearchHitList.Hit> order = SearchHitList.readingOrder(
                Arrays.asList(inkB2, inkB0), Arrays.asList(textA0, textB0, textB2));
        check("documents as listed, reading order inside each",
                order.equals(Arrays.asList(textB0, inkB0, textB2, inkB2, textA0)));
        SearchHitList.Hit noRects = new SearchHitList.Hit("a.pdf", 0, Collections.emptyList());
        check("a hit without boxes still sorts",
                SearchHitList.readingOrder(Collections.emptyList(), Arrays.asList(textA0, noRects)).get(0) == noRects);

        check("next", SearchHitList.step(0, 1, 3) == 1);
        check("next goes round", SearchHitList.step(2, 1, 3) == 0);
        check("previous goes round", SearchHitList.step(0, -1, 3) == 2);
        check("empty list", SearchHitList.step(0, 1, 0) == 0);

        check("in the folder", SearchHitList.inFolder("Uni/Ana/a.pdf", "Uni/Ana"));
        check("nested", SearchHitList.inFolder("Uni/Ana/x/a.pdf", "Uni/Ana"));
        check("a sibling with the same start is not", !SearchHitList.inFolder("Uni/Analysis/a.pdf", "Uni/Ana"));
        check("root takes all", SearchHitList.inFolder("a.pdf", "."));
        check("no path", !SearchHitList.inFolder("", "Uni"));

        if (failures > 0) System.exit(1);
    }
}
