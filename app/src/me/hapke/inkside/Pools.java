package me.hapke.inkside;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Worker pools whose threads end after a while with nothing to do. The activity is
 * recreated (switching computers, turning AI features on or off) and every helper with
 * a plain fixed pool left its idle threads alive for good; these come back on demand
 * and never refuse work, so nothing has to shut them down in time.
 *
 * <p>Work handed to a pool after it was shut down is dropped, not thrown at the
 * caller. The activity shuts its helpers down in onDestroy, yet callbacks already
 * posted to the main thread still run afterwards and often queue the next step
 * (the file explorer listing a subfolder when its parent arrives). That threw
 * RejectedExecutionException on the main thread and took the whole app down. A
 * dropped task's Future never completes, so don't wait on one without a timeout.
 */
final class Pools {
    private static final long IDLE_SECONDS = 30L;

    private Pools() {}

    static ExecutorService create(String name, int threads, int priority) {
        ThreadPoolExecutor p = new ThreadPoolExecutor(threads, threads, IDLE_SECONDS, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, name);
                    t.setDaemon(true);
                    t.setPriority(priority);
                    return t;
                }, Pools::dropIfShutDown);
        p.allowCoreThreadTimeOut(true);
        return p;
    }

    private static void dropIfShutDown(Runnable r, ThreadPoolExecutor p) {
        if (p.isShutdown()) {
            android.util.Log.w("Pools", "dropped work queued after shutdown: " + r);
            return;
        }
        throw new RejectedExecutionException("Task " + r + " rejected from " + p);
    }

    static ExecutorService create(String name, int threads) {
        return create(name, threads, Thread.NORM_PRIORITY);
    }
}
