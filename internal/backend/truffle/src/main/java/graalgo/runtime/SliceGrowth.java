package graalgo.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/**
 * gc's slice growth policy ({@code runtime/slice.go} {@code nextslicecap} and
 * {@code runtime/msize.go} {@code roundupsize}, go1.27.1, amd64): the capacity an
 * {@code append} or {@code makeslice} copy gets.
 */
public final class SliceGrowth {
    private SliceGrowth() {}

    /**
     * The new capacity of a slice grown from {@code oldCap} to hold {@code newLen} elements of
     * {@code elemSizeBytes} bytes.
     */
    @TruffleBoundary
    public static int nextSliceCap(int newLen, int oldCap, long elemSizeBytes, boolean elemHasPointers) {
        int newcap = oldCap;
        int doublecap = newcap + newcap;
        if (newLen > doublecap) {
            newcap = newLen;
        } else {
            final int threshold = 256;
            if (oldCap < threshold) {
                newcap = doublecap;
            } else {
                for (;;) {
                    newcap += (newcap + 3 * threshold) >> 2;
                    // newLen > 0: overflow makes unsigned(newcap) >
                    // unsigned(newLen), catching both conditions.
                    if (Integer.compareUnsigned(newcap, newLen) >= 0) {
                        break;
                    }
                }
                if (newcap <= 0) {
                    newcap = newLen;
                }
            }
        }
        // roundupsize(newcap * elemSizeBytes), then back to element count.
        // The three gc cases (size==1, size==ptrSize, power-of-two, default)
        // all reduce to: capmem = roundupsize(newcap*elemSize); newcap =
        // capmem/elemSize, computed without overflow.
        long capmem = multiplyExactToLong(newcap, elemSizeBytes);
        boolean noscan = !elemHasPointers;
        long rounded = roundupsize(capmem, noscan);
        long result = rounded / elemSizeBytes;
        if (result > Integer.MAX_VALUE) {
            throw new OutOfMemoryError("growslice: capacity overflow");
        }
        return (int) result;
    }

    @TruffleBoundary
    private static long multiplyExactToLong(int a, long b) {
        long r = (long) a * b;
        if (a != 0 && r / a != b) {
            throw new OutOfMemoryError("growslice: size overflow");
        }
        return r;
    }

    // gc size-class tables (internal/runtime/gc/sizeclasses.go, amd64).
    // SizeClassToSize[0] is unused; index = size class.
    private static final int[] SIZE_CLASS_TO_SIZE = {
        0, 8, 16, 24, 32, 48, 64, 80, 96, 112, 128, 144, 160, 176, 192,
        208, 224, 240, 256, 288, 320, 352, 384, 416, 448, 480, 512, 576,
        640, 704, 768, 896, 1024, 1152, 1280, 1408, 1536, 1792, 2048,
        2304, 2688, 3072, 3200, 3456, 4096, 4864, 5376, 6144, 6528,
        6784, 6912, 8192, 9472, 9728, 10240, 10880, 12288, 13568, 14336,
        16384, 18432, 19072, 20480, 21760, 24576, 27264, 28672, 32768,
    };
    private static final int[] SIZE_TO_SIZE_CLASS8 = {
        0, 1, 2, 3, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12,
        12, 13, 13, 14, 14, 15, 15, 16, 16, 17, 17, 18, 18, 19, 19, 19,
        19, 20, 20, 20, 20, 21, 21, 21, 21, 22, 22, 22, 22, 23, 23, 23,
        23, 24, 24, 24, 24, 25, 25, 25, 25, 26, 26, 26, 26, 27, 27, 27,
        27, 27, 27, 27, 27, 28, 28, 28, 28, 28, 28, 28, 28, 29, 29, 29,
        29, 29, 29, 29, 29, 30, 30, 30, 30, 30, 30, 30, 30, 31, 31, 31,
        31, 31, 31, 31, 31, 31, 31, 31, 31, 31, 31, 31, 31, 32, 32, 32,
        32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32,
    };
    private static final int[] SIZE_TO_SIZE_CLASS128 = {
        32, 33, 34, 35, 36, 37, 37, 38, 38, 39, 39, 40, 40, 40, 41, 41,
        41, 42, 43, 43, 44, 44, 44, 44, 44, 45, 45, 45, 45, 45, 45, 46,
        46, 46, 46, 47, 47, 47, 47, 47, 47, 48, 48, 48, 49, 49, 50, 51,
        51, 51, 51, 51, 51, 51, 51, 51, 51, 52, 52, 52, 52, 52, 52, 52,
        52, 52, 52, 53, 53, 54, 54, 54, 54, 55, 55, 55, 55, 55, 56, 56,
        56, 56, 56, 56, 56, 56, 56, 56, 56, 57, 57, 57, 57, 57, 57, 57,
        57, 57, 57, 58, 58, 58, 58, 58, 58, 59, 59, 59, 59, 59, 59, 59,
        59, 59, 59, 59, 59, 59, 59, 59, 59, 60, 60, 60, 60, 60, 60, 60,
        60, 60, 60, 60, 60, 60, 60, 60, 60, 61, 61, 61, 61, 61, 62, 62,
        62, 62, 62, 62, 62, 62, 62, 62, 62, 63, 63, 63, 63, 63, 63, 63,
        63, 63, 63, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64,
        64, 64, 64, 64, 64, 64, 64, 64, 64, 65, 65, 65, 65, 65, 65, 65,
        65, 65, 65, 65, 65, 65, 65, 65, 65, 65, 65, 65, 65, 65, 66, 66,
        66, 66, 66, 66, 66, 66, 66, 66, 66, 67, 67, 67, 67, 67, 67, 67,
        67, 67, 67, 67, 67, 67, 67, 67, 67, 67, 67, 67, 67, 67, 67, 67,
        67, 67, 67, 67, 67, 67, 67, 67, 67,
    };

    private static final long MAX_SMALL_SIZE = 32768;
    private static final long SMALL_SIZE_MAX = 1024;
    private static final long SMALL_SIZE_DIV = 8;
    private static final long LARGE_SIZE_DIV = 128;
    private static final long MALLOC_HEADER_SIZE = 8;
    private static final long MIN_SIZE_FOR_MALLOC_HEADER = 512; // 8*64 on amd64
    private static final long PAGE_SIZE = 8192;

    /**
     * gc's {@code roundupsize} (runtime/msize.go), unsigned 64-bit
     * arithmetic. {@code noscan} = element type carries no pointers.
     */
    @TruffleBoundary
    static long roundupsize(long size, boolean noscan) {
        long reqSize = size;
        if (Long.compareUnsigned(reqSize, MAX_SMALL_SIZE - MALLOC_HEADER_SIZE) <= 0) {
            if (!noscan && Long.compareUnsigned(reqSize, MIN_SIZE_FOR_MALLOC_HEADER) > 0) {
                reqSize += MALLOC_HEADER_SIZE;
            }
            long header = reqSize - size; // 0 or 8; subtracted back below
            if (Long.compareUnsigned(reqSize, SMALL_SIZE_MAX - 8) <= 0) {
                int idx = (int) ((reqSize + SMALL_SIZE_DIV - 1) / SMALL_SIZE_DIV);
                return SIZE_CLASS_TO_SIZE[SIZE_TO_SIZE_CLASS8[idx]] - header;
            }
            int idx = (int) ((reqSize - SMALL_SIZE_MAX + LARGE_SIZE_DIV - 1) / LARGE_SIZE_DIV);
            return SIZE_CLASS_TO_SIZE[SIZE_TO_SIZE_CLASS128[idx]] - header;
        }
        reqSize += PAGE_SIZE - 1;
        if (Long.compareUnsigned(reqSize, size) < 0) {
            return size;
        }
        return reqSize & ~(PAGE_SIZE - 1);
    }
}
