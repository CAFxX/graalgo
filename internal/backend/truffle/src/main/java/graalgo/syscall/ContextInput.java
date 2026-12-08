package graalgo.syscall;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
    /** Where {@link #held} starts in the input (a byte's position: how many bytes precede it). */
    private long heldAt;
    /** How many bytes the stream has given so far: the position the next read's start. */
    private long readTo;
    /**
     * Input readers took and could not use ({@link #giveBack}), by position: read before anything
     * else, in the input's order whatever the order they came back in (two pumps that end
     * together).
     */
    private final TreeMap<Long, byte[]> returned = new TreeMap<>();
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
     * {@code EIO}; null when nothing is known. A reader that may give bytes back passes
     * {@code at}: {@code at[0]} is then the position of {@code b[0]} ({@link #giveBack}).
     */
    synchronized Executor.Raw held(byte[] b, int n, BooleanSupplier over, long[] at) {
        if (over.getAsBoolean()) {
            return new Executor.Raw(0, 0);
        }
        if (!returned.isEmpty()) {
            Map.Entry<Long, byte[]> first = returned.pollFirstEntry();
            byte[] r = first.getValue();
            int got = Math.min(n, r.length);
            System.arraycopy(r, 0, b, 0, got);
            if (got < r.length) {
                returned.put(first.getKey() + got, Arrays.copyOfRange(r, got, r.length));
            }
            return taken(got, first.getKey(), at);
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
        long from = heldAt + taken;
        taken += got;
        if (taken == held.length) {
            held = null;
        }
        return taken(got, from, at);
    }

    private static Executor.Raw taken(int got, long from, long[] at) {
        if (at != null) {
            at[0] = from;
        }
        return new Executor.Raw(got, 0);
    }

    /**
     * {@link #held}, and when that is nothing and no read is under way, one of the syscall pool is
     * started: its result is seen by the wakers. For an asker that waits elsewhere (a pump).
     */
    synchronized Executor.Raw poll(byte[] b, int n, BooleanSupplier over, long[] at) {
        Executor.Raw r = held(b, n, over, at);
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
                Executor.Raw r = held(b, n, over, null);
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

    /**
     * {@code b[from:to]}, taken by a reader that cannot use it, is read again before anything
     * else; {@code at} is the position of {@code b[from]} ({@link #held}).
     */
    synchronized void giveBack(long at, byte[] b, int from, int to) {
        if (from == to) {
            return;
        }
        returned.put(at, Arrays.copyOfRange(b, from, to));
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
        boolean thrown = true;
        try {
            got = read(Math.min(n, CHUNK));
            thrown = false;
        } finally {
            synchronized (this) {
                reading = false;
                if (got != null) {
                    held = got;
                    taken = 0;
                    heldAt = readTo;
                    readTo += got.length;
                } else if (!thrown) {
                    errno = Stdio.EIO;
                }
                // A throw is not the stream's failure (the thread's interrupt or cancellation goes
                // on up): it leaves no error for the next reader, who reads again.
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
        } catch (IOException e) {
            return null; // the embedder's stream failed (HostStream.call): the reader gets EIO
        }
    }
}
