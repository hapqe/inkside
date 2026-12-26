package me.hapke.inkside;

/**
 * Where the canvas's two top pills go: the nav pill (projects, recents, pages, search, finger
 * mode) at the start of the free strip, the tool pill (undo/redo first) centred in the strip
 * or beside the nav pill. Kept apart from the views so the one rule that matters can be tested
 * for every width: <b>the two never come closer than {@code gap}</b>. When they don't fit side by
 * side with that gap, they merge into one scrolling bar (nav pill first, {@code gap} between).
 *
 * All values are pixels in the pane's coordinates; the pills' own widths, no shadow padding.
 */
final class TopBarPlacement {
    /** One bar that scrolls as a whole: nav pill, gap, tool pill. */
    final boolean merged;
    /** Width the tool pill (or the merged bar) gets; it scrolls inside when narrower than its content. */
    final int width;
    /** Left edge of the tool pill (or of the merged bar). */
    final int left;

    private TopBarPlacement(boolean merged, int width, int left) {
        this.merged = merged;
        this.width = width;
        this.left = left;
    }

    /**
     * @param freeLeft  start of the strip the panels leave free (already inset by the edge gap)
     * @param freeRight end of that strip
     * @param minWidth  narrowest the bar is ever made, however little room there is
     * @param navW      the nav pill's width, or 0 when it is hidden
     * @param contentW  the tool pill's full width
     * @param gap       the fixed space between the two pills
     */
    static TopBarPlacement place(int freeLeft, int freeRight, int minWidth, int navW, int contentW, int gap) {
        int freeW = Math.max(minWidth, freeRight - freeLeft);
        contentW = Math.max(1, contentW);
        boolean navVisible = navW > 0;
        int navRight = navVisible ? freeLeft + navW + gap : freeLeft;
        int besideW = freeRight - navRight;
        if (navVisible && (navW + gap + contentW > freeW || contentW > besideW)) {
            return new TopBarPlacement(true, freeW, freeLeft);
        }
        if (contentW <= besideW) {
            // Centred in the whole strip when that clears the nav pill, else right beside it.
            int left = Math.max(navRight, freeLeft + (freeW - contentW) / 2);
            left = Math.max(navRight, Math.min(left, freeRight - contentW));
            return new TopBarPlacement(false, contentW, left);
        }
        // No nav pill and still too narrow: the tool pill scrolls in what there is.
        return new TopBarPlacement(false, Math.max(minWidth, besideW), navRight);
    }

    /**
     * How far the tool pill must move right so it keeps {@code gap} from the nav pill, given where
     * both actually are on screen; 0 when the gap is there already.
     */
    static int deficit(float navRight, float toolLeft, int gap) {
        float missing = gap - (toolLeft - navRight);
        return missing > 0.5f ? (int) Math.ceil(missing) : 0;
    }
}
