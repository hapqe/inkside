package android.os;

/** The simulator's main thread: one per device (the thread that first asks is not it). */
public final class Looper {
    static final InheritableThreadLocal<Looper> CURRENT = new InheritableThreadLocal<>();
    /** How much faster than the clock on the wall everything scheduled runs. */
    public static volatile double speed = 1;
    final java.util.concurrent.ScheduledThreadPoolExecutor exec;
    public volatile Throwable crashed;

    private Looper(String name) {
        exec = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, name + "-main");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        exec.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    /** A device's process starts on this thread (and the ones it makes). */
    public static Looper newMain(String name) {
        Looper l = new Looper(name);
        CURRENT.set(l);
        return l;
    }

    public void quit() {
        exec.shutdownNow();
    }

    public static Looper getMainLooper() {
        return CURRENT.get();
    }

    public static Looper myLooper() {
        return CURRENT.get();
    }
}
