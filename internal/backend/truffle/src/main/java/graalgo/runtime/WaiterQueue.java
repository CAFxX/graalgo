package graalgo.runtime;

/**
 * The FIFO of one direction's waiters on a channel (gc's {@code waitq}): a doubly linked list
 * threaded through the waiters, so that a woken select removes the entries it left on its other
 * channels in constant time, however many goroutines wait there (a shared done channel).
 *
 * <p>A waiter is in at most one queue. Guarded by the channel's monitor.
 */
final class WaiterQueue {
    private GoChan.ChanWaiter first;
    private GoChan.ChanWaiter last;
    private int size;

    void addLast(GoChan.ChanWaiter w) {
        if (w.queue != null) {
            throw new IllegalStateException("graalgo.runtime: waiter queued twice");
        }
        w.queue = this;
        w.prev = last;
        if (last == null) {
            first = w;
        } else {
            last.next = w;
        }
        last = w;
        size++;
    }

    /** Removes and returns the longest waiting waiter; null if there is none. */
    GoChan.ChanWaiter pollFirst() {
        GoChan.ChanWaiter w = first;
        if (w != null) {
            unlink(w);
        }
        return w;
    }

    /** Removes {@code w} if it still waits here: a waker may have dequeued it already. */
    void remove(GoChan.ChanWaiter w) {
        if (w.queue == null) {
            return;
        }
        if (w.queue != this) {
            throw new IllegalStateException("graalgo.runtime: waiter removed from another queue");
        }
        unlink(w);
    }

    int size() {
        return size;
    }

    private void unlink(GoChan.ChanWaiter w) {
        if (w.prev == null) {
            first = w.next;
        } else {
            w.prev.next = w.next;
        }
        if (w.next == null) {
            last = w.prev;
        } else {
            w.next.prev = w.prev;
        }
        w.prev = null;
        w.next = null;
        w.queue = null;
        size--;
    }
}
