package me.hapke.inkside;

/**
 * The canvas's two top pills never touch: for every strip width, nav pill width (or none) and
 * tool pill width, the tool pill keeps the gap from the nav pill, stays inside the strip, or
 * the two merge into one bar (which keeps the gap structurally, as a margin).
 * Run: run_top_bar_placement_test.sh
 */
public class TopBarPlacementTest {
    static int failed;
    static int cases;

    static void fail(String what) {
        failed++;
        if (failed <= 20) System.out.println("FAIL " + what);
    }

    public static void main(String[] args) {
        int gap = 20;        // 8 dp at 2.5 px per dp
        int minW = 240;
        for (int freeLeft = 20; freeLeft <= 1220; freeLeft += 75) {
            for (int stripW = -200; stripW <= 3000; stripW += 13) {
                int freeRight = freeLeft + stripW;
                for (int navW = 0; navW <= 700; navW += navW == 0 ? 150 : 37) {
                    for (int contentW = 1; contentW <= 2600; contentW += 29) {
                        cases++;
                        TopBarPlacement p = TopBarPlacement.place(freeLeft, freeRight, minW, navW, contentW, gap);
                        String at = "strip " + freeLeft + ".." + freeRight + " nav " + navW + " tools " + contentW
                                + " → merged " + p.merged + " left " + p.left + " width " + p.width;
                        if (p.merged) {
                            if (navW == 0) fail("merged without a nav pill: " + at);
                            if (p.left != freeLeft) fail("merged bar not at the strip start: " + at);
                            continue;
                        }
                        if (navW > 0) {
                            int navRight = freeLeft + navW;
                            if (p.left - navRight < gap) fail("gap " + (p.left - navRight) + " < " + gap + ": " + at);
                            int shown = Math.min(contentW, p.width);
                            if (p.left + shown > Math.max(freeRight, freeLeft + minW)) {
                                fail("tool pill past the strip: " + at);
                            }
                        } else if (p.left < freeLeft) {
                            fail("tool pill before the strip: " + at);
                        }
                        if (p.width <= 0) fail("no width: " + at);
                    }
                }
            }
        }
        // Side by side whenever both fit with the gap (merging is only for want of room).
        TopBarPlacement wide = TopBarPlacement.place(20, 2000, 240, 300, 900, 20);
        if (wide.merged) fail("merged although both fit");
        // Exactly fitting: still side by side, gap exactly kept.
        TopBarPlacement tight = TopBarPlacement.place(0, 1000, 240, 300, 680, 20);
        if (tight.merged || tight.left != 320) fail("exact fit: merged " + tight.merged + " left " + tight.left);
        TopBarPlacement over = TopBarPlacement.place(0, 1000, 240, 300, 681, 20);
        if (!over.merged) fail("one pixel short of the gap but not merged");

        // The pre-draw check: how far to move a tool pill that sits too close.
        if (TopBarPlacement.deficit(100f, 120f, 20) != 0) fail("deficit at exact gap");
        if (TopBarPlacement.deficit(100f, 100f, 20) != 20) fail("deficit when touching");
        if (TopBarPlacement.deficit(100f, 90f, 20) != 30) fail("deficit when overlapping");
        if (TopBarPlacement.deficit(100f, 119.7f, 20) != 0) fail("deficit under half a pixel");

        System.out.println(failed == 0 ? "ok   " + cases + " placements keep the gap" : failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
