package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.go.types.GoType;
import java.math.BigInteger;

/**
 * A {@code uint}, {@code uint64} or {@code uintptr} value of 2⁶³ or more (ADR-0025 S2): a number
 * no {@code long} holds, so it fits in a big integer only, and in a {@code double}/{@code float}
 * when exactly representable. Smaller unsigned values cross as {@code Long}.
 */
@ExportLibrary(InteropLibrary.class)
final class GoUnsigned extends GoValue {
    /** The value's 64 bits; as a signed long, negative. */
    private final long bits;

    GoUnsigned(GoType type, long bits) {
        super(type);
        assert bits < 0 : "fits in a long: crosses as Long";
        this.bits = bits;
    }

    @Override
    Object carrier() {
        return bits;
    }

    @Override
    String display() {
        return Long.toUnsignedString(bits);
    }

    @ExportMessage
    boolean isNumber() {
        return true;
    }

    /** 2⁶³ or more: no Java integer type below {@code BigInteger} holds it. */
    @ExportMessage(name = "fitsInByte")
    @ExportMessage(name = "fitsInShort")
    @ExportMessage(name = "fitsInInt")
    @ExportMessage(name = "fitsInLong")
    boolean fitsInJavaInteger() {
        return false;
    }

    @ExportMessage
    byte asByte() throws UnsupportedMessageException {
        throw UnsupportedMessageException.create();
    }

    @ExportMessage
    short asShort() throws UnsupportedMessageException {
        throw UnsupportedMessageException.create();
    }

    @ExportMessage
    int asInt() throws UnsupportedMessageException {
        throw UnsupportedMessageException.create();
    }

    @ExportMessage
    long asLong() throws UnsupportedMessageException {
        throw UnsupportedMessageException.create();
    }

    @ExportMessage
    boolean fitsInBigInteger() {
        return true;
    }

    @ExportMessage
    @TruffleBoundary
    BigInteger asBigInteger() {
        return new BigInteger(Long.toUnsignedString(bits));
    }

    /** Exact in a double: 64 significant bits at most, the 53 a double keeps, so the low 11 are 0. */
    @ExportMessage
    boolean fitsInDouble() {
        return (bits & 0x7FF) == 0;
    }

    /** Exact in a float: the 24 bits a float keeps, so the low 40 are 0. */
    @ExportMessage
    boolean fitsInFloat() {
        return (bits & 0xFF_FFFF_FFFFL) == 0;
    }

    @ExportMessage
    @TruffleBoundary
    double asDouble() throws UnsupportedMessageException {
        if (!fitsInDouble()) {
            throw UnsupportedMessageException.create();
        }
        return asBigInteger().doubleValue();
    }

    @ExportMessage
    @TruffleBoundary
    float asFloat() throws UnsupportedMessageException {
        if (!fitsInFloat()) {
            throw UnsupportedMessageException.create();
        }
        return asBigInteger().floatValue();
    }
}
