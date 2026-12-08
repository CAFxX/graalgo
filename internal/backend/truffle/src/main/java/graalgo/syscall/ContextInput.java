package graalgo.syscall;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A context's input ({@code Env.in()}) as its programs share it (ADR-0025 S1): the program's own
 * reads of descriptor 0 and the pumps that feed its children. The stream is read only when one of
 * them asks, by one thread at a time, for no more than it asks, and never for a run that has
 * ended. A result nobody takes, because the asker left (a child that exited, a run that ended
 * while its read was under way), is kept for the next one.
 *
 * <p>Only a thread that may block calls the stream ({@link #take}'s caller, or one of the syscall
 * pool), never a carrier: every method of it can block, {@code available} included, while someone
 * else's read holds its lock ({@code System.in}, shared by the process's contexts).
 *
 * <p>A blocking {@code InputStream.read} cannot be interrupted: the one under way when the
 * context closes keeps its thread until the stream returns, and what it returns is lost
 * (BUG-0340).
 */
public final class ContextInput {
    /** The most one read of the stream asks for. */
    static final int CHUNK = 16 * 1024;

    private final InputStream in;
    /** The threads the context's reads and its children's pumps run on. */
    final java.util.concurrent.Executor pool;
    /** The result of the last read that is not yet taken: its bytes (none: end of stream) or its errno. */
    private byte[] held;
    private int taken;
    private long errno;
    /** Input a reader took and could not use ({@link #giveBack}): the next to be read; or null. */
    private byte[] returned;
    /** A thread is reading the stream. */
    private boolean reading;
    /** Told of every new result and of {@link #wake}: pumps, which wait in {@code poll(2)}, not here. */
    private final List<Runnable> wakers = new ArrayList<>();

    public ContextInput(InputStream in) {
        this(in, BlockingCall.offPool());
    }

    ContextInput(InputStream in, java.util.concurrent.Executor pool) {
        if (in == null) {
            throw new IllegalArgumentException("graalgo: a context's standard streams are never null");
        }
        this.in = in;
        this.pool = pool;
    }

    /**
     * What a reader that wants up to {@code n > 0} bytes into {@code b} gets without touching the
     * stream: the count of the bytes held, 0 at its end (or once {@code over} holds) or
     * {@code EIO}; null when nothing is known.
     */
    synchronized Executor.Raw held(byte[] b, int n, BooleanSupplier over) {
        if (over.getAsBoolean()) {
            return new Executor.Raw(0, 0);
        }
        if (returned != null) {
            int got = Math.min(n, returned.length);
            System.arraycopy(returned, 0, b, 0, got);
            returned = got == returned.length ? null : Arrays.copyOfRange(returned, got, returned.length);
            return new Executor.Raw(got, 0);
        }
        if (errno != 0) {
            long e = errno;
            errno = 0;
            return new Executor.Raw(-1, e);
        }
        if (held == null) {
            return null;
        }
        int got = Math.min(n, held.length - taken);
        System.arraycopy(held, taken, b, 0, got);
        taken += got;
        if (taken == held.length) {
            held = null;
        }
        return new Executor.Raw(got, 0);
    }

    /**
     * {@link #held}, and when that is nothing and no read is under way, one of the syscall pool is
     * started: its result is seen by the wakers. For an asker that waits elsewhere (a pump).
     */
    synchronized Executor.Raw poll(byte[] b, int n, BooleanSupplier over) {
        Executor.Raw r = held(b, n, over);
        if (r == null && !reading) {
            pool.execute(() -> fill(n, over));
            reading = true; // after it: a pool that refuses leaves no read under way
        }
        return r;
    }

    /** {@link #held} that waits for a result, reading on this thread if nobody is: it may block. */
    Executor.Raw take(byte[] b, int n, BooleanSupplier over) throws InterruptedException {
        for (;;) {
            synchronized (this) {
                Executor.Raw r = held(b, n, over);
                if (r != null) {
                    return r;
                }
                if (reading) {
                    wait();
                    continue;
                }
                reading = true;
            }
            fill(n, over);
        }
    }

    /** {@code b[from:to]}, taken by a reader that cannot use it, is the next reader's. */
    synchronized void giveBack(byte[] b, int from, int to) {
        if (from == to) {
            return;
        }
        int kept = returned == null ? 0 : returned.length;
        byte[] all = new byte[kept + to - from];
        if (returned != null) {
            System.arraycopy(returned, 0, all, 0, kept);
        }
        System.arraycopy(b, from, all, kept, to - from);
        returned = all;
        wake();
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

    /**
     * The one read under way: asks the stream for up to {@code n} bytes and holds the result.
     * Nothing is asked once the asker's run is {@code over} (a pool thread may get here after
     * it): whoever else waits looks again and asks on its own behalf.
     */
    private void fill(int n, BooleanSupplier over) {
        synchronized (this) {
            if (over.getAsBoolean()) {
                reading = false;
                wake();
                return;
            }
        }
        byte[] got = null;
        try {
            got = read(Math.min(n, CHUNK));
        } finally {
            synchronized (this) {
                reading = false;
                if (got == null) {
                    errno = Stdio.EIO;
                } else {
                    held = got;
                    taken = 0;
                }
                wake();
            }
        }
    }

    /** One read of the stream: its bytes (none: end of stream), or null when it failed. */
    private byte[] read(int want) {
        byte[] b = new byte[want];
        try {
            int got = HostStream.call(() -> in.read(b, 0, want));
            return got < 0 ? new byte[0] : Arrays.copyOf(b, got);
        } catch (IOException | RuntimeException e) {
            return null; // the embedder's stream failed: the reader gets EIO
        }
    }
}
