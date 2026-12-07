package graalgo.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicLong;

import graalgo.sched.SchedulerCore;
import graalgo.sched.GoroutineHandle;

/**
 * Scheduler-owned timer heap (P2-M3, WS C; GG-SCHED-0006, GG-0063).
 *
 * <p>A priority queue of deadlines served by a single daemon platform
 * thread (not a carrier — it never runs goroutines and never holds
 * a P). Fire actions:
 * <ul>
 *   <li>SLEEP entries: {@code sched.unpark(handle)} — the waiter parked
 *       via {@code SchedulerCore.parkCurrent} (sleep only — P2-4:
 *       a callback never parks).
 *       An unpark before the park leaves the park permit (ADR-0024), so
 *       registering before parking cannot lose the wakeup.
 *   <li>CALLBACK entries: the callback runs on the timer thread (gc
 *       timer-proc parity; it must not block).
 * </ul>
 *
 * <p>Locking: all heap/byId mutation under {@link #lock}.
 *
 * <p>Requirements: GG-SCHED-0006 (timer slice), GG-0063 (I/O deadlines live on this
 * timer heap)
 */
public final class TimerHeap {
    private static final class Entry implements Comparable<Entry> {
        long deadlineNanos;
        final long id;
        final long seq;
        final GoroutineHandle handle; // SLEEP: unpark target (null for CALLBACK)
        final Runnable callback; // CALLBACK: runs on the timer thread (null for SLEEP)
        boolean cancelled;

        Entry(long deadlineNanos, long id, long seq, GoroutineHandle handle, Runnable callback) {
            this.deadlineNanos = deadlineNanos;
            this.id = id;
            this.seq = seq;
            this.handle = handle;
            this.callback = callback;
        }

        @Override
        public int compareTo(Entry o) {
            int c = Long.compare(deadlineNanos, o.deadlineNanos);
            return c != 0 ? c : Long.compare(seq, o.seq);
        }
    }

    private final SchedulerCore sched;
    private final Object lock = new Object();
    private final PriorityQueue<Entry> heap = new PriorityQueue<>();
    private final Map<Long, Entry> byId = new HashMap<>();
    private final AtomicLong idGen = new AtomicLong(1);
    private final AtomicLong seqGen = new AtomicLong(1);
    private Thread timerThread;

    public TimerHeap(SchedulerCore sched) {
        if (sched == null) {
            throw new IllegalArgumentException("TimerHeap needs a SchedulerCore");
        }
        this.sched = sched;
    }

    /** Starts the timer thread. Idempotent; called by SchedulerCore.start(). */
    public synchronized void start() {
        if (timerThread != null) {
            return;
        }
        timerThread = Thread.ofPlatform().daemon(true).name("graalgo-timer")
                .start(this::timerLoop);
    }

    /**
     * Arms a sleep timer: at {@code deadlineNanos} (System.nanoTime
     * basis), unparks {@code handle}. Returns the timer id (for
     * {@link #cancel}).
     */
    public long addSleep(long deadlineNanos, GoroutineHandle handle) {
        if (handle == null) {
            throw new IllegalArgumentException("sleep timer needs a handle");
        }
        return add(deadlineNanos, handle, null);
    }

    /**
     * Arms a raw callback timer: at {@code deadlineNanos}, runs
     * {@code callback} on the timer thread (gc timer-proc parity). The
     * callback must not block and must not call scheduler park
     * operations. Returns the timer id (for {@link #cancel}).
     */
    public long addCallback(long deadlineNanos, Runnable callback) {
        if (callback == null) {
            throw new IllegalArgumentException("callback timer needs a callback");
        }
        return add(deadlineNanos, null, callback);
    }

    private long add(long deadlineNanos, GoroutineHandle handle, Runnable callback) {
        synchronized (lock) {
            long id = idGen.getAndIncrement();
            Entry e = new Entry(deadlineNanos, id, seqGen.getAndIncrement(), handle, callback);
            heap.add(e);
            byId.put(id, e);
            lock.notifyAll();
            return id;
        }
    }

    /**
     * Cancels a timer. Returns true iff the timer was still pending
     * (a firing/fired timer returns false — gc Stop parity, including
     * the racy pop-then-fire window).
     */
    public boolean cancel(long id) {
        synchronized (lock) {
            Entry e = byId.remove(id);
            if (e == null) {
                return false;
            }
            e.cancelled = true;
            // Lazy removal from the heap: the timer loop skips cancelled
            // heads. Wake it in case it is waiting on this entry.
            lock.notifyAll();
            return true;
        }
    }

    /**
     * Entries popped for a sleep/callback fire whose wakeup has not been
     * offered yet (guarded by {@link #lock}). Counted as pending so the
     * deadlock check never sees "no timers, nothing queued" inside the
     * pop-to-unpark window.
     */
    private int firing;

    /**
     * True while any timer may still fire (gc checkdead: a P with timers
     * is not dead). Lock-held read: a fire is counted in
     * {@link #firing} until its wakeup is offered, so a false result
     * means every fired wakeup has already queued its goroutine.
     */
    public boolean hasPending() {
        synchronized (lock) {
            return !byId.isEmpty() || firing > 0;
        }
    }

    /** Pending (uncancelled, unfired) entry count; tests only. */
    int pendingCount() {
        synchronized (lock) {
            return byId.size();
        }
    }

    /** Set by {@link #stop}: the timer thread ends. */
    private volatile boolean stopped;

    /** Ends the timer thread (scheduler teardown); pending timers never fire. */
    public void stop() {
        synchronized (lock) {
            stopped = true;
            lock.notifyAll();
        }
    }

    private void timerLoop() {
        for (;;) {
            final Entry e;
            synchronized (lock) {
                Entry next;
                for (;;) {
                    if (stopped) {
                        return;
                    }
                    next = heap.peek();
                    if (next == null) {
                        try {
                            lock.wait();
                        } catch (InterruptedException ie) {
                            continue; // non-terminating
                        }
                        continue;
                    }
                    if (next.cancelled) {
                        heap.poll();
                        continue;
                    }
                    long wait = next.deadlineNanos - System.nanoTime();
                    if (wait <= 0) {
                        break;
                    }
                    try {
                        lock.wait(wait / 1_000_000L, (int) (wait % 1_000_000L));
                    } catch (InterruptedException ie) {
                        // Re-check: a new earlier timer may have arrived.
                    }
                }
                e = heap.poll();
                byId.remove(e.id);
                firing++;
            }
            try {
                fire(e);
            } catch (RuntimeException | Error failure) {
                // The wake itself failed (no carrier could be started, a broken invariant): the
                // timer thread must outlive it, or every later timer stalls. A failed P wake
                // leaves the goroutine queued (unpark queues before it wakes a P); either way the
                // failure is loud.
                sched.reportServiceFailure("timer", failure);
            } finally {
                synchronized (lock) {
                    firing--;
                    retiredLocked();
                }
            }
        }
    }

    /**
     * After a fire: when no timer remains, request the deadlock check (the
     * last timer may have woken nobody). The request takes no lock and
     * never blocks, so it is safe under the heap lock.
     */
    private void retiredLocked() {
        if (byId.isEmpty() && firing == 0) {
            sched.pokeScheduler();
        }
    }

    /**
     * Fires an entry, outside the heap lock. Raw callbacks
     * run on the timer thread (gc timer-proc parity — must not block).
     */
    private void fire(Entry e) {
        if (e.callback != null) {
            try {
                e.callback.run();
            } catch (SchedulerCore.GoroutineTerminated teardown) {
                // The callback spawned on a scheduler torn down meanwhile: nothing runs any
                // more.
            } catch (Throwable t) {
                // A throwing timer callback must not kill the timer
                // thread (that would stall every timer). Loud, then
                // continue — scoped: only this callback is lost.
                System.err.println("graalgo-timer: callback threw: " + t);
            }
            return;
        }
        // SLEEP: wake the parked waiter (unpark-before-parked is safe).
        sched.unpark(e.handle);
    }
}
