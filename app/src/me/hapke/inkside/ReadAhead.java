package me.hapke.inkside;

import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/**
 * Big JSON files read on other threads before the main thread needs them, handed over only if
 * the file is still exactly the one that was read (same length and modification time); otherwise
 * the caller reads it itself as before.
 *
 * <p>Startup: the open document's ink (often 10-26 MB of JSON) and the chats file (~5 MB) were
 * parsed on the main thread during restore, ~165 + ~100 ms of the cold start on the pad; they are
 * read while the views are built ({@link #start}, {@link #runHere}), and {@link #close} ends that
 * once the restore is done. Opening a document: its ink is read (and its strokes built) while
 * the PDF loads ({@link #startForOpen}), and the open waits for it off the main thread
 * ({@link #whenDone}) instead of freezing the screen for the ~0.9 s lang.pdf took.
 */
final class ReadAhead {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final class Job extends FutureTask<Object> {
        final long length;
        final long modified;
        final boolean forOpen;
        private final List<Runnable> whenDone = new ArrayList<>();
        private boolean finished;

        Job(long length, long modified, boolean forOpen, Callable<Object> parse) {
            super(parse);
            this.length = length;
            this.modified = modified;
            this.forOpen = forOpen;
        }

        @Override
        protected void done() {
            List<Runnable> run;
            synchronized (this) {
                finished = true;
                run = new ArrayList<>(whenDone);
                whenDone.clear();
            }
            for (Runnable r : run) MAIN.post(r);
        }

        /** Runs {@code r} on the main thread once done: right now when already done. */
        void whenDone(Runnable r) {
            synchronized (this) {
                if (!finished) {
                    whenDone.add(r);
                    return;
                }
            }
            r.run();
        }
    }

    private static final Map<String, Job> JOBS = new HashMap<>();
    private static boolean closed;

    private ReadAhead() {}

    /** Startup: parses {@code f} with {@code parse} on a new thread. */
    static void start(File f, Callable<Object> parse) {
        Job job = register(f, parse, false);
        if (job != null) new Thread(job, "read-ahead").start();
    }

    /** Startup: parses {@code f} with {@code parse} on the calling (background) thread. */
    static void runHere(File f, Callable<Object> parse) {
        Job job = register(f, parse, false);
        if (job != null) job.run();
    }

    /**
     * Opening a document: parses {@code f} on a new thread. Replaces what an earlier open read
     * ahead and never took (another document tapped meanwhile).
     */
    static void startForOpen(File f, Callable<Object> parse) {
        if (f == null || !f.isFile()) return;
        Job job = new Job(f.length(), f.lastModified(), true, parse);
        synchronized (JOBS) {
            for (java.util.Iterator<Job> it = JOBS.values().iterator(); it.hasNext(); ) {
                Job old = it.next();
                if (old.forOpen) {
                    old.cancel(true);
                    it.remove();
                }
            }
            JOBS.put(f.getPath(), job);
        }
        new Thread(job, "read-ahead-open").start();
    }

    private static Job register(File f, Callable<Object> parse, boolean forOpen) {
        if (f == null || !f.isFile()) return null;
        // Stamped before reading: a write during the read changes it, and take() sees that.
        Job job = new Job(f.length(), f.lastModified(), forOpen, parse);
        synchronized (JOBS) {
            if (closed) return null;
            JOBS.put(f.getPath(), job);
        }
        return job;
    }

    /** Main thread: runs {@code r} once what is being read from {@code f} is ready (now if nothing is). */
    static void whenDone(File f, Runnable r) {
        Job job;
        synchronized (JOBS) {
            job = f != null ? JOBS.get(f.getPath()) : null;
        }
        if (job == null) r.run();
        else job.whenDone(r);
    }

    /**
     * What was read ahead from {@code f} (waiting for it if still under way), or null when nothing
     * was, it failed, or the file has changed since: then read it the usual way.
     */
    static Object take(File f) {
        if (f == null) return null;
        Job job;
        synchronized (JOBS) {
            job = JOBS.remove(f.getPath());
        }
        if (job == null) return null;
        try {
            Object parsed = job.get();
            if (f.length() != job.length || f.lastModified() != job.modified) return null;
            return parsed;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Nobody will take what is being read from {@code f} (the slice was in memory after all). */
    static void drop(File f) {
        if (f == null) return;
        synchronized (JOBS) {
            Job job = JOBS.remove(f.getPath());
            if (job != null) job.cancel(true);
        }
    }

    /** A restore begins (each onCreate, a recreate too): reading ahead at startup is on again. */
    static void open() {
        synchronized (JOBS) {
            closed = false;
        }
    }

    /** Restore is over: drop what startup read and nobody took, and start no more of those. */
    static void close() {
        synchronized (JOBS) {
            closed = true;
            for (java.util.Iterator<Job> it = JOBS.values().iterator(); it.hasNext(); ) {
                Job job = it.next();
                if (job.forOpen) continue;
                job.cancel(true);
                it.remove();
            }
        }
    }
}
