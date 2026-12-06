package graalgo.syscall;

import com.oracle.truffle.api.nodes.Node;
import graalgo.go.runtime.Unsafe;
import graalgo.go.values.Flat;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * One pointer argument of a system call as the executor marshals it: the bytes of a Go object
 * ({@link #obj}, {@link #off}) copied into the call's native block, and — for a struct that holds
 * pointers to other Go objects (an iovec array, a msghdr) — the {@link #kids} those pointers
 * designate, each a part of its own. The native copy of a composite is its Go layout with every
 * pointer word replaced by the native address of the kid (linux/amd64, the layouts the table
 * gate checks: iovec 16 bytes, msghdr 56 bytes). The native block holds the kids first, so their
 * addresses are known when the parent is copied in.
 *
 * <p>After a successful call the parts the kernel writes ({@link #out}) are copied back into
 * their Go objects. No Go object is pinned and no native address outlives the call; every range
 * is bounded by the Go object it lies in (a fatal error otherwise, never a guess).
 */
final class Part {
    private static final long IOV_ELEM = 16;
    private static final long MSGHDR = 56;
    /** The kernel's {@code IOV_MAX}: more elements are refused with EINVAL; here, a fatal error. */
    private static final long IOV_MAX = 1024;
    private static final ByteOrder NATIVE = ByteOrder.nativeOrder();

    /** The Go bytes this part mirrors. */
    final Flat obj;
    final long off;
    /** The native image: the Go bytes, or for a composite its layout before the kids' addresses are patched in. */
    final byte[] data;
    /** The kernel writes the Go bytes ({@link #data} is copied back, up to {@link #filledResult}). */
    final boolean out;
    final boolean filledResult;
    final Part[] kids;
    /** Where in {@link #data} the native address of kid {@code k} is stored. */
    final int[] kidAt;
    /**
     * Pairs (offset, length) of {@link #data} that are written back to the Go object after the
     * call instead of the whole image (a msghdr's lengths and flags); null: the whole image.
     */
    final int[] back;
    private MemorySegment seg;

    private Part(Flat obj, long off, byte[] data, boolean out, boolean filledResult, Part[] kids, int[] kidAt, int[] back) {
        this.obj = obj;
        this.off = off;
        this.data = data;
        this.out = out;
        this.filledResult = filledResult;
        this.kids = kids;
        this.kidAt = kidAt;
        this.back = back;
    }

    /** The native address of this part once {@link #place}d. */
    long address() {
        return seg.address();
    }

    /** {@code n} bytes at {@code off}: copied in (an out buffer's unfilled tail reads back unchanged). */
    static Part buffer(Node node, Flat obj, long off, long n, boolean out, boolean filledResult) {
        byte[] b = new byte[(int) n];
        Unsafe.readBytes(node, obj, off, b, b.length);
        return new Part(obj, off, b, out, filledResult, null, null, null);
    }

    /** The C string at {@code off} with its NUL, which must lie inside the object. */
    static Part cString(Node node, Flat obj, long off, long room, Entry e, int arg) {
        int max = (int) Math.min(room, Integer.MAX_VALUE);
        byte[] all = new byte[max];
        Unsafe.readBytes(node, obj, off, all, max);
        for (int k = 0; k < max; k++) {
            if (all[k] == 0) {
                return new Part(obj, off, java.util.Arrays.copyOf(all, k + 1), false, false, null, null, null);
            }
        }
        throw Executor.fail(node, e, arg, "is a C string without a NUL inside its Go object");
    }

    /** An array of {@code count} {@code syscall.Iovec} at {@code off}, each element's base a buffer of its own. */
    static Part iov(Node node, Entry e, int arg, Flat obj, long off, long count, boolean out) {
        long room = Unsafe.extent(obj) - off;
        if (count < 0 || count > IOV_MAX || count * IOV_ELEM > room) {
            throw Executor.fail(node, e, arg, "is " + count + " iovecs in a Go object with " + room + " bytes left");
        }
        byte[] image = new byte[(int) (count * IOV_ELEM)];
        Part[] kids = new Part[(int) count];
        int[] at = new int[(int) count];
        int n = 0;
        for (int k = 0; k < count; k++) {
            long elem = off + k * IOV_ELEM;
            long len = word(node, obj, elem + 8);
            // The length is the native one; the base is patched in when the kid has an address.
            ByteBuffer.wrap(image).order(NATIVE).putLong(k * (int) IOV_ELEM + 8, len);
            Part kid = target(node, e, arg, obj, elem, len, out);
            if (kid != null) {
                kids[n] = kid;
                at[n++] = k * (int) IOV_ELEM;
            }
        }
        return new Part(obj, off, image, false, false, java.util.Arrays.copyOf(kids, n), java.util.Arrays.copyOf(at, n), null);
    }

    /**
     * A {@code syscall.Msghdr} at {@code off}: name (Name, Namelen), iovec array (Iov, Iovlen) and
     * control data (Control, Controllen), then Flags. When the kernel writes ({@code out}:
     * recvmsg) the three buffers come back with the lengths and flags it sets.
     */
    static Part msghdr(Node node, Entry e, int arg, Flat obj, long off, boolean out) {
        long room = Unsafe.extent(obj) - off;
        if (room < MSGHDR) {
            throw Executor.fail(node, e, arg, "is a msghdr in a Go object with " + room + " bytes left");
        }
        byte[] image = new byte[(int) MSGHDR];
        ByteBuffer img = ByteBuffer.wrap(image).order(NATIVE);
        long nameLen = word32(node, obj, off + 8);
        long iovLen = word(node, obj, off + 24);
        long ctlLen = word(node, obj, off + 40);
        img.putInt(8, (int) nameLen).putLong(24, iovLen).putLong(40, ctlLen).putInt(48, (int) word32(node, obj, off + 48));
        Part[] kids = new Part[3];
        int[] at = new int[3];
        int n = 0;
        Part name = target(node, e, arg, obj, off, nameLen, out);
        if (name != null) {
            kids[n] = name;
            at[n++] = 0;
        }
        Object iovPtr = pointerAt(node, e, arg, obj, off + 16);
        if (iovPtr != null) {
            kids[n] = iov(node, e, arg, Unsafe.referent(iovPtr), Unsafe.offset(iovPtr), iovLen, out);
            at[n++] = 16;
        }
        Part control = target(node, e, arg, obj, off + 32, ctlLen, out);
        if (control != null) {
            kids[n] = control;
            at[n++] = 32;
        }
        return new Part(obj, off, image, out, false, java.util.Arrays.copyOf(kids, n), java.util.Arrays.copyOf(at, n),
                out ? new int[] {8, 4, 40, 8, 48, 4} : null);
    }

    /** The buffer of {@code len} bytes that the pointer word at {@code at} designates; null for a nil pointer. */
    private static Part target(Node node, Entry e, int arg, Flat obj, long at, long len, boolean out) {
        Object p = pointerAt(node, e, arg, obj, at);
        if (p == null) {
            return null;
        }
        Flat target = Unsafe.referent(p);
        long toff = Unsafe.offset(p);
        long room = Unsafe.extent(target) - toff;
        if (len < 0 || len > room) {
            throw Executor.fail(node, e, arg, "points to a buffer of " + len + " bytes in a Go object with " + room
                    + " bytes left");
        }
        return buffer(node, target, toff, len, out, false);
    }

    /** The pointer word at {@code at}: null when nil, else a pointer into a Go object (anything else is fatal). */
    private static Object pointerAt(Node node, Entry e, int arg, Flat obj, long at) {
        Object p = Unsafe.loadPointerWord(node, obj, at);
        if (p == null) {
            return null;
        }
        if (!Unsafe.isFlatPointer(p)) {
            throw Executor.fail(node, e, arg, "holds a pointer that is not into Go memory");
        }
        return p;
    }

    private static long word(Node node, Flat obj, long at) {
        byte[] b = new byte[8];
        Unsafe.readBytes(node, obj, at, b, 8);
        return ByteBuffer.wrap(b).order(NATIVE).getLong();
    }

    private static long word32(Node node, Flat obj, long at) {
        byte[] b = new byte[4];
        Unsafe.readBytes(node, obj, at, b, 4);
        return ByteBuffer.wrap(b).order(NATIVE).getInt() & 0xFFFFFFFFL;
    }

    /** Bytes this part and its kids take in the native block. */
    long nativeSize() {
        long n = Executor.align(Math.max(data.length, 1));
        if (kids != null) {
            for (Part k : kids) {
                n += k.nativeSize();
            }
        }
        return n;
    }

    /** Copies the kids and then this part into {@code block} from {@code at}; returns the next free offset. */
    long place(MemorySegment block, long at) {
        if (kids != null) {
            ByteBuffer img = ByteBuffer.wrap(data).order(NATIVE);
            for (int k = 0; k < kids.length; k++) {
                at = kids[k].place(block, at);
                img.putLong(kidAt[k], kids[k].address());
            }
        }
        seg = block.asSlice(at, Math.max(data.length, 1));
        MemorySegment.copy(data, 0, seg, ValueLayout.JAVA_BYTE, 0, data.length);
        return at + Executor.align(Math.max(data.length, 1));
    }

    /** Copies what the kernel wrote back into the Go objects; {@code r1} is the call's result. */
    void copyOut(Node node, long r1) {
        if (kids != null) {
            for (Part k : kids) {
                k.copyOut(node, r1);
            }
        }
        if (!out) {
            return;
        }
        if (back != null) {
            for (int i = 0; i < back.length; i += 2) {
                byte[] b = new byte[back[i + 1]];
                MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, back[i], b, 0, b.length);
                Unsafe.writeBytes(node, obj, off + back[i], b, b.length);
            }
            return;
        }
        int filled = filledResult ? (int) Math.max(0, Math.min(r1, data.length)) : data.length;
        if (filled > 0) {
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0, data, 0, filled);
            Unsafe.writeBytes(node, obj, off, data, filled);
        }
    }
}
