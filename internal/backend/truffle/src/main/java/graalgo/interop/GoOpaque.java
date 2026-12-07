package graalgo.interop;

import graalgo.go.types.GoType;

/**
 * A Go value the host can hold and hand back but not inspect (ADR-0025 S2; BUG-0312): a channel,
 * a complex number, a pointer to a non-struct, an {@code unsafe.Pointer}, a runtime error's
 * value. It has a type (meta-object) and a display string, and converts back to its own type.
 */
final class GoOpaque extends GoValue {
    private final Object value;

    GoOpaque(GoType type, Object value) {
        super(type);
        this.value = value;
    }

    @Override
    Object carrier() {
        return value;
    }

    @Override
    String display() {
        return type.str() + "(…)";
    }
}
