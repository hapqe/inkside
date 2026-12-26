package me.hapke.inkside;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A visualization's controls, drawn natively: the page only declares them (Ink.sliders in
 * host/assets/artifact.js) and the app shows them with its own slider, switch and dropdown,
 * so they look and feel like the rest of the app instead of like a web form. A change goes
 * back to the page through {@link Sink}; the page draws the figure.
 *
 * Used under a visualization open as a file (CodeEditor). In the chat a figure draws its own
 * controls under it (host/assets/artifact.js); only a dropdown's menu is the app's
 * ({@link #showChatMenu}).
 */
final class VizControls {
    /** A control changed by the user: a slider gives a Double, a toggle a Boolean, a select a String. */
    interface Sink {
        void changed(String id, Object value);
    }

    private final MainActivity act;
    private final Sink sink;
    final LinearLayout view;
    private final Map<String, Runnable> setters = new HashMap<>();
    private final Map<String, Object> values = new HashMap<>();
    private final Map<String, java.util.function.Consumer<Object>> appliers = new HashMap<>();
    private String specKey = "";

    VizControls(MainActivity act, Sink sink) {
        this.act = act;
        // What is shown no longer matches any spec once a value moved: the next spec, even the
        // same one again (a reloaded page, back at its defaults), is shown as it is.
        this.sink = (id, value) -> {
            specKey = "";
            sink.changed(id, value);
        };
        final int maxW = act.dp(640);
        // Full width on a phone; on a tablet a readable column, like the figure above it.
        view = new LinearLayout(act) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                if (View.MeasureSpec.getSize(widthSpec) > maxW) {
                    widthSpec = View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.EXACTLY);
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        view.setOrientation(LinearLayout.VERTICAL);
        view.setPadding(act.dp(MainActivity.SPACE_XL + MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_SM),
                act.dp(MainActivity.SPACE_XL + MainActivity.SPACE_SM), act.dp(MainActivity.SPACE_LG));
        view.setVisibility(View.GONE);
    }

    boolean isEmpty() {
        return view.getChildCount() == 0;
    }

    /** Clears the controls (the visualization closed or has none). */
    void clear() {
        specKey = "";
        view.removeAllViews();
        setters.clear();
        appliers.clear();
        values.clear();
        view.setVisibility(View.GONE);
    }

    /**
     * Shows the controls {@code json} describes (a JSON array, see artifact.js). The same spec
     * again keeps what is shown, so a page that re-declares its controls on every reload does
     * not make them flicker.
     */
    void setSpec(String json) {
        String key = json == null ? "" : json;
        if (!key.isEmpty() && key.equals(specKey) && !isEmpty()) return;
        clear();
        specKey = key;
        JSONArray arr;
        try {
            arr = new JSONArray(key.isEmpty() ? "[]" : key);
        } catch (Exception e) {
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c == null || c.optString("id", "").isEmpty()) continue;
            String type = c.optString("type", "range");
            View row;
            if ("toggle".equals(type)) row = toggleRow(c);
            else if ("select".equals(type)) row = selectRow(c);
            else row = sliderRow(c);
            view.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        view.setVisibility(isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** The page set a value itself (ui.set): the control follows, without calling back. */
    void setValue(String id, Object v) {
        java.util.function.Consumer<Object> a = appliers.get(id);
        if (a != null) {
            specKey = "";
            a.accept(v);
        }
    }

    // ---- Rows ------------------------------------------------------------------------------

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(act);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(act.dp(48));
        return r;
    }

    private TextView label(String raw) {
        TextView t = new TextView(act);
        t.setText(mathLabel(raw));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ThemeGuard.bind(t, theme -> t.setTextColor(theme.onSurface));
        return t;
    }

    private View sliderRow(JSONObject c) {
        final String id = c.optString("id");
        final double min = c.optDouble("min", 0);
        double maxRaw = c.optDouble("max", 1);
        final double max = maxRaw > min ? maxRaw : min + 1;
        double stepRaw = c.optDouble("step", Double.NaN);
        if (!(stepRaw > 0)) stepRaw = (max - min) / 100.0;
        // A SeekBar counts in whole steps; a very fine step is coarsened to a thousand of them.
        int steps = (int) Math.max(1, Math.min(1000, Math.round((max - min) / stepRaw)));
        final double step = (max - min) / steps;
        double v0 = c.optDouble("value", min);
        if (Double.isNaN(v0)) v0 = min;

        LinearLayout r = row();
        TextView name = label(c.optString("label", id));
        name.setMinWidth(act.dp(28));
        name.setMaxWidth(act.dp(120));
        r.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Material3Slider slider = new Material3Slider(act);
        slider.setMax(steps);
        slider.setContentDescription(plain(c.optString("label", id)));
        ThemeGuard.bind(slider, theme -> slider.applyColors(theme.primary, theme.surfaceContainerHighest));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, act.dp(44), 1f);
        slp.leftMargin = act.dp(MainActivity.SPACE_LG);
        slp.rightMargin = act.dp(MainActivity.SPACE_LG);
        r.addView(slider, slp);

        TextView out = new TextView(act);
        out.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        out.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        out.setMinWidth(act.dp(44));
        out.setFontFeatureSettings("tnum");
        ThemeGuard.bind(out, theme -> out.setTextColor(theme.onSurfaceVariant));
        r.addView(out, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        java.util.function.Consumer<Object> apply = v -> {
            double d = v instanceof Number ? ((Number) v).doubleValue() : parse(String.valueOf(v), min);
            d = Math.max(min, Math.min(max, d));
            values.put(id, d);
            slider.setProgress((int) Math.round((d - min) / step));
            out.setText(fmt(d));
        };
        appliers.put(id, apply);
        apply.accept(v0);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                double d = clean(min + progress * step, step);
                values.put(id, d);
                out.setText(fmt(d));
                sink.changed(id, d);
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        return r;
    }

    private View toggleRow(JSONObject c) {
        final String id = c.optString("id");
        LinearLayout r = row();
        r.addView(label(c.optString("label", id)), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Material3Switch sw = new Material3Switch(act);
        sw.setContentDescription(plain(c.optString("label", id)));
        ThemeGuard.bind(sw, theme -> sw.applyColors(theme.primary, theme.primaryContainer,
                theme.surfaceContainerHighest, theme.outlineVariant, theme.onSurface));
        java.util.function.Consumer<Object> apply = v -> {
            boolean b = v instanceof Boolean ? (Boolean) v : "true".equals(String.valueOf(v));
            values.put(id, b);
            sw.setChecked(b, false);
        };
        appliers.put(id, apply);
        apply.accept(c.optBoolean("value", false));
        sw.setOnCheckedChangeListener((v, checked) -> {
            values.put(id, checked);
            sink.changed(id, checked);
        });
        r.addView(sw);
        // The whole row is the target, like a settings row.
        r.setOnClickListener(v -> sw.toggle());
        return r;
    }

    private View selectRow(JSONObject c) {
        final String id = c.optString("id");
        JSONArray opts = c.optJSONArray("options");
        final java.util.List<String> optValues = new java.util.ArrayList<>();
        final java.util.List<String> optLabels = new java.util.ArrayList<>();
        if (opts != null) {
            for (int i = 0; i < opts.length(); i++) {
                JSONObject o = opts.optJSONObject(i);
                if (o != null) {
                    String val = o.optString("value", o.optString("label", ""));
                    optValues.add(val);
                    optLabels.add(o.optString("label", val));
                } else {
                    optValues.add(opts.optString(i, ""));
                    optLabels.add(opts.optString(i, ""));
                }
            }
        }
        LinearLayout r = row();
        r.addView(label(c.optString("label", id)), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // A tonal pill with the choice and a chevron: the app's dropdown (M3Menu) opens under it.
        TextView pill = act.m3Button("", MainActivity.M3_BUTTON_TONAL, 0, null);
        pill.setMaxWidth(act.dp(220));
        pill.setSingleLine(true);
        pill.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ThemeGuard.bind(pill, theme -> {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(act.dp(999));
            bg.setColor(theme.surfaceContainerHighest);
            pill.setBackground(act.withHoverRipple(bg, false));
            pill.setTextColor(theme.onSurface);
            android.graphics.drawable.Drawable d = act.getDrawable(R.drawable.ic_expand_more).mutate();
            d.setTint(theme.onSurfaceVariant);
            d.setBounds(0, 0, act.dp(18), act.dp(18));
            pill.setCompoundDrawablesRelative(null, null, d, null);
            pill.setCompoundDrawablePadding(act.dp(MainActivity.SPACE_SM));
        });
        pill.setPadding(act.dp(MainActivity.SPACE_XL + MainActivity.SPACE_SM), 0, act.dp(MainActivity.SPACE_LG + MainActivity.SPACE_SM), 0);
        java.util.function.Consumer<Object> apply = v -> {
            String s = String.valueOf(v);
            int at = optValues.indexOf(s);
            if (at < 0 && !optValues.isEmpty()) at = 0;
            values.put(id, at >= 0 ? optValues.get(at) : s);
            pill.setText(at >= 0 ? mathLabel(optLabels.get(at)) : s);
        };
        appliers.put(id, apply);
        apply.accept(c.has("value") ? c.optString("value") : (optValues.isEmpty() ? "" : optValues.get(0)));
        pill.setOnClickListener(v -> {
            M3Menu menu = new M3Menu(act);
            Object cur = values.get(id);
            for (int i = 0; i < optValues.size(); i++) {
                final String val = optValues.get(i);
                boolean on = val.equals(cur);
                menu.add(on ? R.drawable.ic_check : 0, plain(optLabels.get(i)), () -> {
                    apply.accept(val);
                    sink.changed(id, val);
                });
            }
            menu.showUnder(pill);
        });
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, act.dp(40));
        plp.leftMargin = act.dp(MainActivity.SPACE_LG);
        r.addView(pill, plp);
        return r;
    }

    // ---- Values ----------------------------------------------------------------------------

    private static double parse(String s, double fallback) {
        try {
            return Double.parseDouble(s);
        } catch (Exception e) {
            return fallback;
        }
    }

    /** {@code v} without the float noise a step leaves (0.30000000000000004). */
    private static double clean(double v, double step) {
        int decimals = Math.max(0, Math.min(10, (int) Math.ceil(-Math.log10(step)) + 1));
        double f = Math.pow(10, decimals);
        return Math.round(v * f) / f;
    }

    /** Like the page's Ink.fmt: at most four significant digits. */
    static String fmt(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return String.valueOf(v);
        if (v == 0) return "0";
        double a = Math.abs(v);
        if (a >= 1e5 || a < 1e-3) return String.format(Locale.ROOT, "%.1e", v).replace("e+0", "e").replace("e+", "e");
        String s = new java.math.BigDecimal(v).round(new java.math.MathContext(4)).stripTrailingZeros().toPlainString();
        return s.startsWith("-") ? "−" + s.substring(1) : s;
    }

    // ---- Labels: the little TeX a control label holds, as text ------------------------------

    private static final Map<String, String> TEX = new HashMap<>();

    static {
        String[][] pairs = {
                {"alpha", "α"}, {"beta", "β"}, {"gamma", "γ"}, {"delta", "δ"}, {"epsilon", "ε"},
                {"varepsilon", "ε"}, {"zeta", "ζ"}, {"eta", "η"}, {"theta", "θ"}, {"vartheta", "ϑ"},
                {"iota", "ι"}, {"kappa", "κ"}, {"lambda", "λ"}, {"mu", "μ"}, {"nu", "ν"}, {"xi", "ξ"},
                {"pi", "π"}, {"rho", "ρ"}, {"sigma", "σ"}, {"tau", "τ"}, {"upsilon", "υ"}, {"phi", "φ"},
                {"varphi", "φ"}, {"chi", "χ"}, {"psi", "ψ"}, {"omega", "ω"},
                {"Gamma", "Γ"}, {"Delta", "Δ"}, {"Theta", "Θ"}, {"Lambda", "Λ"}, {"Xi", "Ξ"},
                {"Pi", "Π"}, {"Sigma", "Σ"}, {"Phi", "Φ"}, {"Psi", "Ψ"}, {"Omega", "Ω"},
                {"cdot", "·"}, {"times", "×"}, {"pm", "±"}, {"infty", "∞"}, {"le", "≤"},
                {"leq", "≤"}, {"ge", "≥"}, {"geq", "≥"}, {"neq", "≠"}, {"approx", "≈"},
                {"to", "→"}, {"partial", "∂"}, {"nabla", "∇"}, {"hbar", "ħ"}, {"ell", "ℓ"},
                {"degree", "°"}, {"circ", "°"},
        };
        for (String[] p : pairs) TEX.put(p[0], p[1]);
    }

    private static final String SUP_FROM = "0123456789+-=()niax";
    private static final String SUP_TO = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ⁿⁱᵃˣ";
    private static final String SUB_FROM = "0123456789+-=()aeioxnmkt";
    private static final String SUB_TO = "₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑᵢₒₓₙₘₖₜ";

    /** "$\\mu_0$ (N)" → "μ₀ (N)", letters in the maths set in italic serif, the way TeX sets them. */
    static CharSequence mathLabel(String raw) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        if (raw == null) return sb;
        boolean math = false;
        int i = 0;
        while (i < raw.length()) {
            char ch = raw.charAt(i);
            if (ch == '$') {
                math = !math;
                i++;
                continue;
            }
            if (!math) {
                sb.append(ch);
                i++;
                continue;
            }
            if (ch == '\\') {
                int j = i + 1;
                while (j < raw.length() && Character.isLetter(raw.charAt(j))) j++;
                String name = raw.substring(i + 1, j);
                String sym = TEX.get(name);
                if (name.isEmpty() && j < raw.length()) {
                    sb.append(raw.charAt(j));   // \, \{ …
                    j++;
                } else if (sym != null) {
                    appendMath(sb, sym, Character.isLowerCase(name.charAt(0)) && sym.length() == 1
                            && Character.isLetter(sym.charAt(0)));
                } else if (!"mathrm".equals(name) && !"text".equals(name) && !"operatorname".equals(name)
                        && !"mathbf".equals(name) && !"left".equals(name) && !"right".equals(name)) {
                    sb.append(name);
                }
                i = j;
                continue;
            }
            if (ch == '^' || ch == '_') {
                boolean sup = ch == '^';
                int j = i + 1;
                String part;
                if (j < raw.length() && raw.charAt(j) == '{') {
                    int close = raw.indexOf('}', j);
                    if (close < 0) close = raw.length();
                    part = raw.substring(j + 1, close);
                    j = Math.min(raw.length(), close + 1);
                } else {
                    part = j < raw.length() ? raw.substring(j, j + 1) : "";
                    j = Math.min(raw.length(), j + 1);
                }
                String mapped = script(part, sup);
                if (mapped != null) sb.append(mapped);
                else sb.append(sup ? "^" : "_").append(part);
                i = j;
                continue;
            }
            if (ch == '{' || ch == '}') {
                i++;
                continue;
            }
            appendMath(sb, String.valueOf(ch), Character.isLetter(ch));
            i++;
        }
        return sb;
    }

    private static String script(String s, boolean sup) {
        String from = sup ? SUP_FROM : SUB_FROM;
        String to = sup ? SUP_TO : SUB_TO;
        StringBuilder out = new StringBuilder();
        for (char c : s.toCharArray()) {
            int k = from.indexOf(c);
            if (k < 0) return null;
            out.append(to.charAt(k));
        }
        return out.toString();
    }

    private static void appendMath(SpannableStringBuilder sb, String s, boolean italic) {
        int start = sb.length();
        sb.append(s);
        if (!italic) return;
        sb.setSpan(new TypefaceSpan("serif"), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new StyleSpan(Typeface.ITALIC), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** The label as plain text, for content descriptions and menu rows. */
    static String plain(String raw) {
        return mathLabel(raw).toString();
    }

    /**
     * The menu of a dropdown in a visualization in a chat web view (the figure draws its own
     * controls there): the app's M3Menu at (x, y), the web view's pixels; the choice goes back
     * to the page's inkVizMenuPick. False when there was nothing to show it on.
     */
    static boolean showChatMenu(android.content.Context ctx, android.webkit.WebView web, String json, float x, float y) {
        if (web == null || web.getWindowToken() == null) return false;
        final String id;
        final JSONArray opts;
        final String cur;
        try {
            JSONObject o = new JSONObject(json);
            id = o.optString("id");
            opts = o.optJSONArray("options");
            cur = o.optString("value");
        } catch (Exception e) {
            return false;
        }
        if (opts == null || opts.length() == 0) return false;
        M3Menu menu = new M3Menu(ctx);
        for (int i = 0; i < opts.length(); i++) {
            JSONObject opt = opts.optJSONObject(i);
            final String val = opt != null ? opt.optString("value") : opts.optString(i);
            String label = opt != null ? opt.optString("label", val) : val;
            menu.add(val.equals(cur) ? R.drawable.ic_check : 0, plain(label), () -> {
                if (web.getWindowToken() == null) return;
                web.evaluateJavascript("window.inkVizMenuPick&&inkVizMenuPick(" + JSONObject.quote(id)
                        + "," + JSONObject.quote(val) + ")", null);
            });
        }
        int[] wl = new int[2];
        web.getLocationOnScreen(wl);
        menu.showAt(web, wl[0] + Math.min(Math.max(0f, x), web.getWidth()),
                wl[1] + Math.min(Math.max(0f, y), web.getHeight()));
        return true;
    }
}
