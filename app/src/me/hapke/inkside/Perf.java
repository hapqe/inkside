package me.hapke.inkside;

import android.os.SystemClock;
import android.os.Trace;
import android.util.Log;

/**
 * Timing for the canvas's expensive steps: a Perfetto/systrace section, plus a logcat
 * line ({@code adb logcat -s InksidePerf}) when a step takes longer than a frame.
 */
final class Perf {
    static final String TAG = "InksidePerf";
    private static final long SLOW_MS = 16L;

    private Perf() {}

    /** When the document switch in progress was asked for (elapsedRealtime ms), or 0. */
    private static volatile long switchT0;
    private static volatile String switchPath;
    private static volatile boolean switchShown;

    /** A document switch starts: the milestones below are logged relative to it. */
    static void switchStart(String path) {
        switchPath = path;
        switchShown = false;
        switchT0 = SystemClock.elapsedRealtime();
    }

    /** A milestone of the switch in progress ("shown" once, "sharp" per page, …), always logged. */
    static void switchMark(String what) {
        long t0 = switchT0;
        if (t0 == 0L) return;
        long ms = SystemClock.elapsedRealtime() - t0;
        if (ms > 8000L) {
            switchT0 = 0L;
            return;
        }
        if ("shown".equals(what)) {
            if (switchShown) return;
            switchShown = true;
        }
        Log.i(TAG, "switch." + what + " +" + ms + "ms · " + switchPath);
    }

    /** Starts a section on this thread; pass the result to {@link #end}. */
    static long begin(String section) {
        Trace.beginSection(section);
        return SystemClock.elapsedRealtimeNanos();
    }

    /** Ends the innermost section on this thread; logs it when it was slow. */
    static void end(String section, long startNs, String detail) {
        Trace.endSection();
        long ms = (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L;
        if (ms >= SLOW_MS) {
            Log.i(TAG, section + " " + ms + "ms" + (detail == null || detail.isEmpty() ? "" : " · " + detail));
        }
    }
}
