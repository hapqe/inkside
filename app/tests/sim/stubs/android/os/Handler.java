package android.os;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

public class Handler {
    private final Looper looper;
    private final ConcurrentHashMap<Runnable, java.util.Set<Future<?>>> waiting = new ConcurrentHashMap<>();

    public Handler(Looper looper) {
        this.looper = looper;
    }

    public final boolean post(Runnable r) {
        return postDelayed(r, 0);
    }

    public final boolean postDelayed(Runnable r, long ms) {
        java.util.Set<Future<?>> mine = waiting.computeIfAbsent(r, k -> ConcurrentHashMap.newKeySet());
        Future<?>[] self = {null};
        try {
            synchronized (self) {
                self[0] = looper.exec.schedule(() -> {
                    synchronized (self) {
                        mine.remove(self[0]);
                    }
                    if (mine.isEmpty()) waiting.remove(r, mine);
                    try {
                        r.run();
                    } catch (Throwable t) {
                        // On a device this ends the app.
                        looper.crashed = t;
                        t.printStackTrace();
                    }
                }, (long) (ms * 1000 / Looper.speed), TimeUnit.MICROSECONDS);
                mine.add(self[0]);
            }
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    public final void removeCallbacks(Runnable r) {
        java.util.Set<Future<?>> s = waiting.remove(r);
        if (s != null) for (Future<?> f : s) f.cancel(false);
    }
}
