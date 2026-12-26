package android.util;

/** Quiet unless SIM_LOG is set. */
public final class Log {
    private static final boolean ON = System.getenv("SIM_LOG") != null;

    private static int say(String t, String m, Throwable e) {
        if (ON) System.out.println("    [" + Thread.currentThread().getName() + "] " + t + ": " + m + (e != null ? " " + e : ""));
        return 0;
    }

    public static int i(String t, String m) { return say(t, m, null); }
    public static int d(String t, String m) { return 0; }
    public static int w(String t, String m) { return say(t, m, null); }
    public static int w(String t, String m, Throwable e) { return say(t, m, e); }
    public static int e(String t, String m) { return say(t, m, null); }
    public static int e(String t, String m, Throwable e) { return say(t, m, e); }
}
