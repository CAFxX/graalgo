package graalgo.go.values;

/**
 * An address in no Go object: an {@code unsafe.Pointer} made from an integer that no live
 * object's range contains ({@code unsafe.Pointer(uintptr(0x1000))}), or pointer arithmetic that
 * leaves its object. gc converts and computes such pointers freely (only {@code -d=checkptr}
 * traps them); they compare, hash and convert back to their integer. Dereferencing one is the
 * checkptr fatal error (gc faults, fatally, on unmapped memory: docs/arch/limitations.md).
 */
public record Addr(long v) {
}
