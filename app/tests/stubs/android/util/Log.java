package android.util;

/** Desktop stand-in for the tests: logging goes to stderr. */
public final class Log {
    private Log() {}

    public static int i(String tag, String msg) {
        System.err.println("I " + tag + ": " + msg);
        return 0;
    }

    public static int w(String tag, String msg) {
        System.err.println("W " + tag + ": " + msg);
        return 0;
    }

    public static int w(String tag, String msg, Throwable t) {
        System.err.println("W " + tag + ": " + msg + " " + t);
        return 0;
    }

    public static int e(String tag, String msg) {
        System.err.println("E " + tag + ": " + msg);
        return 0;
    }

    public static int e(String tag, String msg, Throwable t) {
        System.err.println("E " + tag + ": " + msg + " " + t);
        return 0;
    }
}
