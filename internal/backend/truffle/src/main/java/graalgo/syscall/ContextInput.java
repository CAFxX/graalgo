package graalgo.syscall;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A context's input ({@code Env.in()}) as its programs share it (ADR-0025 S1): the program's own
 * reads of descriptor 0 and the pumps that feed its children. The stream is read only when one of
 * them asks, by one thread at a time (the asker when the stream says it will not block, else a
 * thread of the syscall pool), for no more than it asks. A result nobody takes, because the asker
 * left (a child that exited, a run that ended), is kept for the next one.
 *
 * <p>A blocking {@code InputStream.read} cannot be interrupted: the one under way when the
 * context closes keeps its thread until the stream returns, and what it returns is lost
 * (BUG-0340).
 */
public final class ContextInput {
    /** The most one read of the stream asks for. */
    static final int CHUNK = 16 * 1024;

    private final InputStream in;
    /** The result of the last read that is not yet taken: its bytes (none: end of stream) or its errno. */
    private byte[] held;
    private int taken;
    private long errno;
    /** A pool thread is reading the stream. */
    private boolean reading;
    /** Told of every new result and of {@link #wake}: pumps, which wait in {@code poll(2)}, not here. */
    private final List<Runnable> wakers = new ArrayList<>();

    public ContextInput(InputStream in) {
        if (in == null) {
            throw new IllegalArgumentException("graalgo: a context's standard streams are never null");
        }
        this.in = in;
    }

    /**
     * What the stream gives a reader that wants up to {@code n > 0} bytes into {@code b}: the
     * bytes' count, 0 at its end (or once {@code over} holds) or {@code EIO}; null when that is
     * not known yet, and then a read is under way whose result {@link #take} and the wakers see.
     */
    synchronized Executor.Raw poll(byte[] b, int n, BooleanSupplier over) {
        if (over.getAsBoolean()) {
            return new Executor.Raw(0, 0);
        }
        if (held == null && errno == 0) {
            if (reading) {
                return null;
            }
            int want = Math.min(n, CHUNK);
            if (!ready()) {
                BlockingCall.offPool().execute(() -> fill(want));
                reading = true; // after it: a pool that refuses leaves no read under way
                return null;
            }
            if (errno == 0) {
                keep(read(want));
            }
        }
        if (errno != 0) {
            long e = errno;
            errno = 0;
            return new Executor.Raw(-1, e);
        }
        int got = Math.min(n, held.length - taken);
        System.arraycopy(held, taken, b, 0, got);
        taken += got;
        if (taken == held.length) {
            held = null;
        }
        return new Executor.Raw(got, 0);
    }

    /** {@link #poll} that waits for the result: for a thread that may block (never a carrier). */
    synchronized Executor.Raw take(byte[] b, int n, BooleanSupplier over) throws InterruptedException {
        for (;;) {
            Executor.Raw r = poll(b, n, over);
            if (r != null) {
                return r;
            }
            wait();
        }
    }

    synchronized void watch(Runnable waker) {
        wakers.add(waker);
    }

    synchronized void unwatch(Runnable waker) {
        wakers.remove(waker);
    }

    /** Every waiter looks again: a result arrived, or a run ended ({@code over}). */
    synchronized void wake() {
        notifyAll();
        for (Runnable w : wakers) {
            w.run();
        }
    }

    /** Whether the stream has bytes to give without blocking; a failing stream is a failed read. */
    private boolean ready() {
        try {
            return in.available() > 0;
        } catch (IOException e) {
            errno = Stdio.EIO;
            return true;
        }
    }

    private void fill(int want) {
        byte[] got = null;
        try {
            got = read(want);
        } finally {
            synchronized (this) {
                reading = false;
                keep(got);
                wake();
            }
        }
    }

    private void keep(byte[] result) {
        if (result == null) {
            errno = Stdio.EIO;
            return;
        }
        held = result;
        taken = 0;
    }

    /** One read of the stream: its bytes (none: end of stream), or null when it failed. */
    private byte[] read(int want) {
        byte[] b = new byte[want];
        try {
            int got = in.read(b, 0, want);
            return got < 0 ? new byte[0] : java.util.Arrays.copyOf(b, got);
        } catch (IOException | RuntimeException e) {
            return null; // the embedder's stream failed: the reader gets EIO
        }
    }
}
