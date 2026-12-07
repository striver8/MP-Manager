package io.github.abdurazaaqmohammed.util.io;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Workers for one local/remote transfer batch. */
public final class ParallelTransfer {
    public static final int MIN_THREADS = 1, MAX_THREADS = 8, DEFAULT_THREADS = 4;
    private static volatile int configured = DEFAULT_THREADS;
    public static int configured() { return configured; }
    public static void setConfigured(int threads) { configured = clamp(threads); }
    public interface Task { void run() throws Exception; }
    public static int clamp(int threads) { return Math.max(MIN_THREADS, Math.min(MAX_THREADS, threads)); }

    /** Propagate interruption/failure, then wait for worker-owned resources to close. */
    public static void run(int threads, List<Task> tasks, TransferControl control) throws IOException {
        if (tasks == null || tasks.isEmpty()) return;
        int workers = Math.min(clamp(threads), tasks.size());
        if (workers <= 1) {
            for (Task task : tasks) {
                if (control != null) control.checkpoint();
                try { task.run(); }
                catch (RuntimeException | IOException e) { throw e; }
                catch (Exception e) { throw new IOException(e); }
            }
            return;
        }
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicInteger named = new AtomicInteger();
        final ExecutorService pool = Executors.newFixedThreadPool(workers, runnable -> {
            Thread thread = new Thread(runnable, "mp-transfer-" + named.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        boolean callerInterrupted = false;
        try {
            for (Task task : tasks) {
                pool.execute(() -> {
                    if (failure.get() != null) return;
                    try {
                        if (control != null) control.checkpoint();
                        task.run();
                    } catch (Throwable error) {
                        // Failure can start while the producer is still submitting tasks.
                        // Interrupt every currently running worker and discard queued ones.
                        failure.compareAndSet(null, error);
                        pool.shutdownNow();
                    }
                });
            }
            pool.shutdown();
            boolean finished = false;
            while (!finished) {
                try { finished = pool.awaitTermination(1, TimeUnit.DAYS); }
                catch (InterruptedException interrupted) {
                    callerInterrupted = true;
                    failure.compareAndSet(null, new InterruptedIOException("Transfer interrupted"));
                    pool.shutdownNow();
                }
            }
        } finally {
            pool.shutdownNow();
            if (callerInterrupted) Thread.currentThread().interrupt();
        }
        Throwable error = failure.get();
        if (error == null) return;
        if (error instanceof RuntimeException) throw (RuntimeException) error;
        if (error instanceof IOException) throw (IOException) error;
        if (error instanceof Exception) throw new IOException(error);
        throw new IOException(error);
    }
}