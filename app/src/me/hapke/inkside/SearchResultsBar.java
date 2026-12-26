package me.hapke.inkside;

import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The pill at the bottom of the canvas after opening a search result: which result this is, the
 * way to the previous and next one, and the way back to the list. Navigation is
 * {@link PdfSearchDialog}'s; this is only the view.
 */
final class SearchResultsBar {
    private final MainActivity act;
    private final LinearLayout pill;
    private final GradientDrawable pillBg = new GradientDrawable();
    private final TextView label;
    private final ImageView prev, next, close;

    SearchResultsBar(MainActivity act) {
        this.act = act;
        pill = new LinearLayout(act);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_XS),
                act.dp(MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_XS));
        pill.setVisibility(View.GONE);
        pillBg.setCornerRadius(act.dp(999));
        pill.setBackground(pillBg);
        SketchStyle.elevate(pill, 6);
        // Taps on the pill are the pill's, never the canvas's below it.
        pill.setClickable(true);

        prev = act.iconBtn(R.drawable.ic_expand_less, () -> act.pdfSearch.jump(-1));
        prev.setContentDescription("Previous result");
        pill.addView(prev, act.iconLp());

        label = new TextView(act);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        label.setMaxWidth(act.dp(220));
        label.setMinHeight(act.dp(44));
        label.setPadding(act.dp(MainActivity.SPACE_MD), 0, act.dp(MainActivity.SPACE_MD), 0);
        label.setContentDescription("Back to the search results");
        label.setOnClickListener(v -> act.pdfSearch.showPdfSearch());
        pill.addView(label, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        next = act.iconBtn(R.drawable.ic_expand_more, () -> act.pdfSearch.jump(1));
        next.setContentDescription("Next result");
        pill.addView(next, act.iconLp());

        close = act.iconBtn(R.drawable.ic_close, () -> act.pdfSearch.endResults());
        close.setContentDescription("Close search results");
        pill.addView(close, act.iconLp());

        applyTheme();
    }

    View view() {
        return pill;
    }

    FrameLayout.LayoutParams layoutParams() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = act.dp(24);
        return lp;
    }

    void show(int position, int count, String query) {
        label.setText(position + " / " + count + "  ·  " + query);
        // One result has nowhere to go; the pill stays for its way back to the list.
        boolean many = count > 1;
        prev.setEnabled(many);
        next.setEnabled(many);
        prev.setAlpha(many ? 1f : 0.38f);
        next.setAlpha(many ? 1f : 0.38f);
        pill.setVisibility(View.VISIBLE);
    }

    void hide() {
        pill.setVisibility(View.GONE);
    }

    void applyTheme() {
        pillBg.setColor(act.M3_SURFACE_CONTAINER_HIGHEST | 0xFF000000);
        label.setTextColor(act.M3_ON_SURFACE);
        act.applyIconSelected(prev, false);
        act.applyIconSelected(next, false);
        act.applyIconSelected(close, false);
    }
}
