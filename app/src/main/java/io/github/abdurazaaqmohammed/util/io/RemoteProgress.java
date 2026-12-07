package io.github.abdurazaaqmohammed.util.io;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/** Allows cancellation to interrupt a socket read every 32 KB while reporting real bytes. */
public final class RemoteProgress {
    public static void bytes(long n, AtomicLong received, FileUtils.TransferListener listener) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Transfer cancelled");
        if (listener != null) {
            listener.checkpoint();
            listener.onBytes(n);
        }
        if (received != null) received.addAndGet(n);
    }
}
