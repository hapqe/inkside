package me.hapke.inkside;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The stopwatch tool's options panel: elapsed time, a tonal Reset button, a filled
 * Start / Pause / Resume button and the Auto switch (see {@link AutoTracker}), sized to
 * sit in the tool pill's option row. With Auto on, the manual controls go away: the time
 * shown is today's tracked time, next to what is being tracked.
 *
 * <p>The host calls {@link #pauseForLeaving()} from onPause so time spent outside the
 * app never counts.
 */
final class StopwatchPanel extends LinearLayout {
    /** Whole seconds are shown, so tick once a second — and only while on screen. */
    private static final long TICK_MS = 1000L;

    private final TextView time;
    private final LinearLayout resetButton;
    private final ImageView resetIcon;
    private final TextView resetLabel;
    private final LinearLayout startButton;
    private final ImageView startIcon;
    private final TextView startLabel;
    private final int buttonHeight;
    private final ImageView weekButton;
    private Runnable onWeek;
    private final TextView autoStatus;
    private final LinearLayout autoToggle;
    private final TextView autoLabel;
    private final Material3Switch autoSwitch;
    private java.util.function.Consumer<Boolean> onAutoChanged;
    private java.util.function.LongSupplier todayTrackedMs;
    private AutoTracker auto;

    private long accumulatedMs;
    private long runningSinceMs = -1L;
    private Runnable onChanged;

    private int onSurface = 0xFFE6E1E9;
    private int primaryContainer = 0xFF3F51B5;
    private int onPrimaryContainer = 0xFFE8EAF6;
    private int secondaryContainer = 0xFF47464F;
    private int primary = 0xFFD0BCFF;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            renderTime();
            scheduleTick();
        }
    };

    StopwatchPanel(Context ctx, int buttonHeightPx) {
        super(ctx);
        buttonHeight = buttonHeightPx;
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);

        time = new TextView(ctx);
        time.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        time.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        time.setFontFeatureSettings("tnum");
        time.setSingleLine(true);
        time.setIncludeFontPadding(false);
        LayoutParams tlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(12);
        tlp.rightMargin = dp(20);
        addView(time, tlp);

        resetButton = pillButton(ctx);
        resetIcon = pillIcon(ctx, R.drawable.ic_restart);
        resetLabel = pillLabel(ctx, "Reset");
        resetButton.addView(resetIcon, new LayoutParams(dp(18), dp(18)));
        resetButton.addView(resetLabel);
        resetButton.setOnClickListener(v -> reset());
        addView(resetButton, new LayoutParams(LayoutParams.WRAP_CONTENT, buttonHeightPx));

        startButton = pillButton(ctx);
        startIcon = pillIcon(ctx, R.drawable.ic_play);
        startLabel = pillLabel(ctx, "Start");
        startButton.addView(startIcon, new LayoutParams(dp(18), dp(18)));
        startButton.addView(startLabel);
        startButton.setOnClickListener(v -> toggle());
        LayoutParams slp = new LayoutParams(LayoutParams.WRAP_CONTENT, buttonHeightPx);
        slp.leftMargin = dp(8);
        addView(startButton, slp);

        // With Auto on: what is being tracked right now, in place of the buttons.
        autoStatus = new TextView(ctx);
        autoStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        autoStatus.setSingleLine(true);
        autoStatus.setVisibility(GONE);
        addView(autoStatus, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        // The study schedule: what the stopwatch has recorded, week by week.
        weekButton = new ImageView(ctx);
        weekButton.setImageResource(R.drawable.ic_calendar);
        weekButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        weekButton.setPadding(dp(11), dp(11), dp(11), dp(11));
        weekButton.setContentDescription("Study week");
        weekButton.setClickable(true);
        weekButton.setFocusable(true);
        weekButton.setOnClickListener(v -> {
            if (onWeek != null) onWeek.run();
        });
        LayoutParams wlp = new LayoutParams(buttonHeightPx, buttonHeightPx);
        wlp.leftMargin = dp(8);
        addView(weekButton, wlp);

        // Auto: the stopwatch follows the work on the open document by itself.
        autoToggle = new LinearLayout(ctx);
        autoToggle.setOrientation(HORIZONTAL);
        autoToggle.setGravity(Gravity.CENTER_VERTICAL);
        autoToggle.setPadding(dp(12), 0, dp(4), 0);
        autoLabel = pillLabel(ctx, "Auto");
        autoLabel.setPadding(0, 0, dp(8), 0);
        autoToggle.addView(autoLabel);
        autoSwitch = new Material3Switch(ctx);
        autoSwitch.setContentDescription("Track time automatically");
        autoSwitch.setOnCheckedChangeListener((v, on) -> {
            if (onAutoChanged != null) onAutoChanged.accept(on);
        });
        autoToggle.addView(autoSwitch, new LayoutParams(dp(52), dp(32)));
        // The label toggles too: the switch alone is a small target.
        autoToggle.setOnClickListener(v -> {
            autoSwitch.setChecked(!autoSwitch.isChecked(), true);
            if (onAutoChanged != null) onAutoChanged.accept(autoSwitch.isChecked());
        });
        LayoutParams aulp = new LayoutParams(LayoutParams.WRAP_CONTENT, buttonHeightPx);
        aulp.leftMargin = dp(12);
        addView(autoToggle, aulp);

        render();
    }

    void setOnChanged(Runnable r) {
        onChanged = r;
    }

    void setOnWeek(Runnable r) {
        onWeek = r;
    }

    void setOnAutoChanged(java.util.function.Consumer<Boolean> r) {
        onAutoChanged = r;
    }

    void setAutoTracker(AutoTracker tracker, java.util.function.LongSupplier todayMs) {
        auto = tracker;
        todayTrackedMs = todayMs;
        render();
    }

    private boolean autoOn() {
        return auto != null && auto.isEnabled();
    }

    /** Auto tracking switched on or off. */
    void setAuto(boolean on) {
        render();
    }

    /** What auto tracking saw the user doing changed. */
    void refreshAutoStatus() {
        renderAuto();
    }

    void setColors(int primary, int onSurface, int primaryContainer, int onPrimaryContainer,
                   int secondaryContainer) {
        this.primary = primary;
        this.onSurface = onSurface;
        this.primaryContainer = primaryContainer;
        this.onPrimaryContainer = onPrimaryContainer;
        this.secondaryContainer = secondaryContainer;
        render();
    }

    boolean isRunning() {
        return runningSinceMs >= 0;
    }

    long elapsedMs() {
        long ms = accumulatedMs;
        if (isRunning()) ms += SystemClock.elapsedRealtime() - runningSinceMs;
        return ms;
    }

    void toggle() {
        if (isRunning()) pause();
        else start();
    }

    void start() {
        if (isRunning()) return;
        runningSinceMs = SystemClock.elapsedRealtime();
        render();
        scheduleTick();
        changed();
    }

    void pause() {
        if (!isRunning()) return;
        accumulatedMs += SystemClock.elapsedRealtime() - runningSinceMs;
        runningSinceMs = -1L;
        removeCallbacks(tick);
        render();
        changed();
    }

    /**
     * Stops the clock as of {@code atElapsedRealtime}, which may lie in the past: auto
     * tracking leaves out the idle minutes it waited through before stopping.
     */
    void pauseAt(long atElapsedRealtime) {
        if (!isRunning()) return;
        long end = Math.min(SystemClock.elapsedRealtime(), Math.max(runningSinceMs, atElapsedRealtime));
        accumulatedMs += end - runningSinceMs;
        runningSinceMs = -1L;
        removeCallbacks(tick);
        render();
        changed();
    }

    /** App left the foreground. */
    void pauseForLeaving() {
        pause();
    }

    void reset() {
        removeCallbacks(tick);
        accumulatedMs = 0L;
        if (isRunning()) runningSinceMs = SystemClock.elapsedRealtime();
        render();
        scheduleTick();
        changed();
    }

    /** Keeps counting while hidden; only the redraws stop. */
    private void scheduleTick() {
        removeCallbacks(tick);
        if (isRunning() && isShown()) postDelayed(tick, TICK_MS - (elapsedMs() % TICK_MS));
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        renderTime();
        scheduleTick();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        scheduleTick();
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    private void changed() {
        if (onChanged != null) onChanged.run();
    }

    private void renderTime() {
        long ms = autoOn() && todayTrackedMs != null ? todayTrackedMs.getAsLong() : elapsedMs();
        long h = ms / 3_600_000L;
        long m = (ms / 60_000L) % 60L;
        long s = (ms / 1000L) % 60L;
        time.setText(h > 0
                ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s)
                : String.format(java.util.Locale.ROOT, "%02d:%02d", m, s));
    }

    private void render() {
        renderTime();
        boolean running = isRunning();
        long elapsed = elapsedMs();
        startIcon.setImageResource(running ? R.drawable.ic_pause : R.drawable.ic_play);
        startLabel.setText(running ? "Pause" : elapsed > 0 ? "Resume" : "Start");
        boolean canReset = elapsed > 0;
        resetButton.setEnabled(canReset);
        resetButton.setAlpha(canReset ? 1f : 0.38f);

        time.setTextColor(onSurface);
        resetButton.setBackground(pillBg(secondaryContainer, onSurface));
        resetIcon.setColorFilter(new PorterDuffColorFilter(onSurface, PorterDuff.Mode.SRC_IN));
        resetLabel.setTextColor(onSurface);
        startButton.setBackground(pillBg(primaryContainer, onPrimaryContainer));
        startIcon.setColorFilter(new PorterDuffColorFilter(onPrimaryContainer, PorterDuff.Mode.SRC_IN));
        startLabel.setTextColor(onPrimaryContainer);
        weekButton.setBackground(pillBg(secondaryContainer, onSurface));
        weekButton.setColorFilter(new PorterDuffColorFilter(onSurface, PorterDuff.Mode.SRC_IN));
        renderAuto();
    }

    /** Auto on: only the time, what is being tracked and the switch. Off: the stopwatch. */
    private void renderAuto() {
        boolean on = autoOn();
        int manual = on ? GONE : VISIBLE;
        resetButton.setVisibility(manual);
        startButton.setVisibility(manual);
        weekButton.setVisibility(manual);
        autoStatus.setVisibility(on ? VISIBLE : GONE);
        if (on) {
            String status = "Paused";
            if (isRunning()) {
                switch (auto.lastKind()) {
                    case WRITING: status = "Writing"; break;
                    case NAVIGATING: status = "Browsing"; break;
                    case CHATTING: status = "Chatting"; break;
                    case TYPING: status = "Typing"; break;
                }
            }
            autoStatus.setText(status);
            autoStatus.setTextColor(isRunning() ? primary : (onSurface & 0x00FFFFFF) | 0x99000000);
        }
        if (autoSwitch.isChecked() != on) autoSwitch.setChecked(on);
        autoSwitch.applyColors(primary, primaryContainer, secondaryContainer, onSurface, onSurface);
        autoLabel.setTextColor(onSurface);
        autoToggle.setBackground(pillBg(0x00000000, onSurface));
    }

    private LinearLayout pillButton(Context ctx) {
        LinearLayout b = new LinearLayout(ctx);
        b.setOrientation(HORIZONTAL);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), 0, dp(16), 0);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private ImageView pillIcon(Context ctx, int res) {
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(res);
        return iv;
    }

    private TextView pillLabel(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setLetterSpacing(0.01f);
        tv.setPadding(dp(8), 0, 0, 0);
        return tv;
    }

    private RippleDrawable pillBg(int fill, int onColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(buttonHeight / 2f);
        bg.setColor(fill);
        return new RippleDrawable(
                ColorStateList.valueOf((onColor & 0x00FFFFFF) | 0x29000000), bg, null);
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
