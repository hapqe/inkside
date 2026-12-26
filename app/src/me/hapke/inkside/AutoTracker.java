package me.hapke.inkside;

import android.content.Context;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

/**
 * Automatic time tracking: while it is on, the stopwatch runs by itself only while the
 * open document is being worked on, and pauses a minute after that stops.
 *
 * <p>Working on it means doing something in the open project: writing or drawing with
 * the pen (hovering it too), panning and zooming the pages, typing, and using the chat.
 * Reading counts too: up to {@link #IDLE_MS} without any input still counts in full, and
 * then the clock pauses. Leaving the app (or switching to another app beside it) pauses
 * it at once, keeping at most that minute after the last action.
 */
final class AutoTracker {
    static final String PREF_AUTO_TRACK = "autoTrackTime";

    /** No input for this long and the stopwatch pauses. Was 10s: reading a page stopped it. */
    static final long IDLE_MS = 60_000L;
    /** Counted after the last action when it pauses: the whole idle minute (reading on). */
    private static final long TAIL_MS = IDLE_MS;
    private static final long CHECK_MS = 1_000L;

    /** What the user was last doing, for the stopwatch panel. */
    enum Kind { WRITING, NAVIGATING, CHATTING, TYPING }

    private final MainActivity act;
    private boolean enabled;
    /** elapsedRealtime of the last action; -1 when there was none since tracking began. */
    private long lastActivity = -1L;
    private Kind lastKind = Kind.WRITING;
    private boolean resumed;

    private final Runnable check = this::checkIdle;

    AutoTracker(MainActivity act) {
        this.act = act;
        enabled = act.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREF_AUTO_TRACK, false);
        if (act.studyLog != null) act.studyLog.setAutoTracking(enabled);
    }

    boolean isEnabled() {
        return enabled;
    }

    Kind lastKind() {
        return lastKind;
    }

    void setEnabled(boolean on) {
        if (enabled == on) return;
        enabled = on;
        act.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_AUTO_TRACK, on).apply();
        act.saveHandler.removeCallbacks(check);
        // Either way the clock starts from rest: auto runs it on the next action, and
        // the hand-run stopwatch waits for Start.
        if (act.stopwatch != null) act.stopwatch.pause();
        if (act.studyLog != null) act.studyLog.setAutoTracking(on);
        if (act.stopwatch != null) act.stopwatch.setAuto(on);
    }

    void onResume() {
        resumed = true;
    }

    /**
     * Leaving the app, or another app taking over beside it: the clock stops now, at most
     * {@link #TAIL_MS} after the last action. It restarts with the next action on return.
     */
    void onPause() {
        resumed = false;
        act.saveHandler.removeCallbacks(check);
        StopwatchPanel sw = act.stopwatch;
        if (enabled && sw != null && sw.isRunning()) stopAtLastActivity(sw, SystemClock.elapsedRealtime());
    }

    /** Every touch reaching the activity. Cheap: runs for each move event. */
    void onTouch(MotionEvent ev) {
        if (!enabled) return;
        int action = ev.getActionMasked();
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE
                && action != MotionEvent.ACTION_POINTER_DOWN) {
            return;
        }
        Kind kind;
        if (isOnChat(ev.getRawX(), ev.getRawY())) {
            kind = Kind.CHATTING;
        } else {
            int tool = ev.getToolType(0);
            kind = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
                    ? Kind.WRITING : Kind.NAVIGATING;
        }
        onActivity(kind);
    }

    /** Pen hovering over the page: about to write. */
    void onHover(MotionEvent ev) {
        if (!enabled) return;
        int tool = ev.getToolType(0);
        if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
            onActivity(Kind.WRITING);
        }
    }

    void onKey() {
        if (!enabled) return;
        onActivity(act.chatInput != null && act.chatInput.hasFocus() ? Kind.CHATTING : Kind.TYPING);
    }

    private void onActivity(Kind kind) {
        if (!enabled || !resumed || !documentOpen()) return;
        lastActivity = SystemClock.elapsedRealtime();
        if (kind != lastKind) {
            lastKind = kind;
            if (act.stopwatch != null) act.stopwatch.refreshAutoStatus();
        }
        StopwatchPanel sw = act.stopwatch;
        if (sw != null && !sw.isRunning()) {
            sw.start();
        }
        act.saveHandler.removeCallbacks(check);
        act.saveHandler.postDelayed(check, CHECK_MS);
    }

    private void checkIdle() {
        StopwatchPanel sw = act.stopwatch;
        if (!enabled || sw == null || !sw.isRunning()) return;
        long now = SystemClock.elapsedRealtime();
        if (lastActivity < 0 || !documentOpen() || now - lastActivity >= IDLE_MS) {
            stopAtLastActivity(sw, now);
            return;
        }
        act.saveHandler.postDelayed(check, CHECK_MS);
    }

    private void stopAtLastActivity(StopwatchPanel sw, long now) {
        long stopAt = lastActivity < 0 ? now : Math.min(now, lastActivity + TAIL_MS);
        // The log first, at the real end; then the stopwatch, whose own change
        // handler finds the session already closed.
        if (act.studyLog != null) {
            act.studyLog.endAt(System.currentTimeMillis() - (now - stopAt));
        }
        sw.pauseAt(stopAt);
    }

    /** A document is up on the canvas, not the library over it. */
    private boolean documentOpen() {
        if (act.allProjectsView != null && act.allProjectsView.getVisibility() == View.VISIBLE) return false;
        String doc = act.canvas != null ? act.canvas.getDocumentPath() : null;
        return doc != null && !doc.isEmpty();
    }

    private boolean isOnChat(float rawX, float rawY) {
        View panel = act.chatPanel;
        if (panel == null || act.chatCollapsed || panel.getWidth() == 0) return false;
        int[] loc = new int[2];
        panel.getLocationOnScreen(loc);
        return rawX >= loc[0] && rawX < loc[0] + panel.getWidth()
                && rawY >= loc[1] && rawY < loc[1] + panel.getHeight();
    }
}
