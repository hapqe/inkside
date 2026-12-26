package android.os;

public final class SystemClock {
    public static long elapsedRealtime() {
        return (long) (System.nanoTime() / 1e6 * Looper.speed);
    }

    public static long uptimeMillis() {
        return elapsedRealtime();
    }
}
