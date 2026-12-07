package io.github.abdurazaaqmohammed.util.io;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

/** Workers for one local/remote transfer batch. */
public final class ParallelTransfer {
    public static final int MIN_THREADS = 1, MAX_THREADS = 8, DEFAULT_THREADS = 4;
    private static volatile int configured = DEFAULT_THREADS;
    public static int configured() { return configured; }
    public static void setConfigured(int threads) { configured = clamp(threads); }
    public interface Task { void run() throws Exception; }
    public static int clamp(int threads) { return Math.max(MIN_THREADS, Math.min(MAX_THREADS, threads)); }

    /**
     * Tasks are submitted before any are started. A failing worker can then
     * reach every peer, including those still queued. Workers stop between
     * network packets, and the pool waits for the finally cleanup before
     * returning, rather than leaving worker-owned files or sockets behind.
     */
    public static void run(int threads, List<Task> tasks, TransferControl control) throws IOException {
        if (tasks == null || tasks.isEmpty()) return;
        if (tasks.size() == 1) {
            if (control != null) control.checkpoint();
            try { tasks.get(0).run(); }
            catch (RuntimeException | IOException e) { throw e; }
            catch (Exception e) { throw new IOException(e); }
            return;
        }
        final int workers = clamp(threads);
        if (workers <= 1) {
            for (Task task : tasks) {
                if (control != null) control.checkpoint();
                try { task.run(); }
                catch (RuntimeException | IOException e) { throw e; }
                catch (Exception e) { throw new IOException(e); }
            }
            return;
        }
        final AtomicInteger named = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "mp-transfer-" + named.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(workers, tasks.size()), factory);
        final Object lock = new Object();
        final Throwable[] first = new Throwable[1];
        final AtomicBoolean stop = new AtomicBoolean();
        final List<Future<?>> futures = new ArrayList<>(tasks.size());
        try {
            for (Task task : tasks) {
                java.util.concurrent.FutureTask<Object> peer = new java.util.concurrent.FutureTask<>(() -> {
                    if (stop.get()) return null;
                    try {
                        if (control != null) control.checkpoint();
                        task.run();
                    } catch (Throwable error) {
                        synchronized (lock) { if (first[0] == null) first[0] = error; }
                        stop.set(true);
                        // Iteration is confined to the completing worker from
                        // here on; registration is complete before release.
                        for (Future<?> other : futures) other.cancel(true);
                        throw error instanceof Exception ? (Exception) error : new IllegalStateException(error);
                    }
                    return null;
                });
                futures.add(peer);
                pool.submit(peer);
            }
            pool.shutdown();
            waitForAll(futures, first, lock);
        } finally {
            for (Future<?> future : futures) future.cancel(true);
            pool.shutdownNow();
            // A cancel also joins every worker, so the caller can safely
            // return a failed client to its pool and delete temporary files.
            waitForAll(futures, first, lock);
        }
        Throwable error = first[0];
        if (error == null) return;
        if (error instanceof RuntimeException) throw (RuntimeException) error;
        if (error instanceof IOException) throw (IOException) error;
        if (error instanceof Exception) throw new IOException(error);
        throw new IOException(error);
    }

    private static void waitForAll(List<Future<?>> futures, Throwable[] first, Object lock) {
        boolean interrupted = false;
        for (Future<?> future : futures) {
            boolean complete = false;
            while (!complete) {
                try { future.get(); complete = true; }
                catch (CancellationException | ExecutionException ignored) {
                    // The originating worker recorded its exception above.
                    complete = true;
                } catch (InterruptedException e) {
                    interrupted = true;
                    synchronized (lock) { if (first[0] == null) first[0] = e; }
                    for (Future<?> other : futures) other.cancel(true);
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
