package me.hapke.inkside;

import android.content.Context;
import android.text.Layout;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

/**
 * The inside of the chat's message box: a button at the left, the text, more buttons at the right.
 * A text that needs a second line gets the full width above the buttons, and comes back between
 * them when it is short again.
 * <p>
 * The text field stays the same child all the while and only its place changes. It used to be
 * taken out of one row and put into another at that moment: it lost the focus, the keyboard
 * flickered and a letter typed just then could go missing.
 */
final class ComposerLayout extends ViewGroup {
    private final View left;
    private final EditText input;
    private final View right;
    /** Always fills the gap between the buttons: the room of the voice wave. */
    final View gap;
    private final int space;
    private boolean above;

    ComposerLayout(Context ctx, View left, EditText input, View right, int space) {
        super(ctx);
        this.left = left;
        this.input = input;
        this.right = right;
        this.space = space;
        gap = new View(ctx);
        addView(left);
        addView(gap);
        addView(input);
        addView(right);
    }

    /** Whether the text would not fit in one line of {@code width}. */
    private boolean needsMore(int width) {
        CharSequence s = input.getText();
        if (s == null || s.length() == 0) return false;
        if (s.length() > 400) return true;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') return true;
        int room = width - input.getCompoundPaddingLeft() - input.getCompoundPaddingRight();
        return Layout.getDesiredWidth(s, input.getPaint()) > room;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int inner = Math.max(0, w - getPaddingLeft() - getPaddingRight());
        int free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        measureChild(left, MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), free);
        measureChild(right, MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), free);
        int between = Math.max(0, inner - left.getMeasuredWidth() - right.getMeasuredWidth() - 2 * space);
        int row = Math.max(left.getMeasuredHeight(), right.getMeasuredHeight());
        above = needsMore(between);
        input.measure(MeasureSpec.makeMeasureSpec(above ? inner : between, MeasureSpec.EXACTLY), free);
        gap.measure(MeasureSpec.makeMeasureSpec(between, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(row, MeasureSpec.EXACTLY));
        int h = above ? input.getMeasuredHeight() + space + row : Math.max(input.getMeasuredHeight(), row);
        h = Math.max(h + getPaddingTop() + getPaddingBottom(), getSuggestedMinimumHeight());
        setMeasuredDimension(w, resolveSize(h, heightSpec));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int x0 = getPaddingLeft(), x1 = r - l - getPaddingRight();
        int bottom = b - t - getPaddingBottom();
        int row = Math.max(left.getMeasuredHeight(), right.getMeasuredHeight());
        int rowTop = above ? bottom - row
                : getPaddingTop() + (bottom - getPaddingTop() - row) / 2;
        place(left, x0, rowTop + (row - left.getMeasuredHeight()) / 2);
        place(right, x1 - right.getMeasuredWidth(), rowTop + (row - right.getMeasuredHeight()) / 2);
        int between = x0 + left.getMeasuredWidth() + space;
        place(gap, between, rowTop);
        if (above) place(input, x0, getPaddingTop());
        else place(input, between, rowTop + (row - input.getMeasuredHeight()) / 2);
    }

    private static void place(View v, int x, int y) {
        v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
    }
}
