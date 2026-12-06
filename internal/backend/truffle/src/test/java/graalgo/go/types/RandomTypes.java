package graalgo.go.types;

import graalgo.go.types.GoType.Field;
import graalgo.go.values.Flat;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Random Go types and objects for the pointer-model property tests: structs and arrays over every
 * leaf kind (so padding, zero-size members and all three slot regions occur), with the objects
 * the runtime builds for them (a value, or a slice's backing store of {@code n} elements).
 */
public final class RandomTypes {
    public final TypeTable table = new TypeTable();
    public final Random rnd;

    public RandomTypes(long seed) {
        this.rnd = new Random(seed);
    }

    /** The seed to print and to take from {@code -Dgraalgo.test.seed}. */
    public static long seed() {
        long s = Long.getLong("graalgo.test.seed", 20261206L);
        System.out.println("seed=" + s);
        return s;
    }

    public GoType leaf() {
        return switch (rnd.nextInt(14)) {
            case 0 -> table.basic(GoType.BOOL);
            case 1 -> table.basic(GoType.INT8);
            case 2 -> table.basic(GoType.UINT8);
            case 3 -> table.basic(GoType.INT16);
            case 4 -> table.basic(GoType.UINT32);
            case 5 -> table.basic(GoType.INT32);
            case 6 -> table.basic(GoType.INT64);
            case 7 -> table.basic(GoType.FLOAT32);
            case 8 -> table.basic(GoType.FLOAT64);
            case 9 -> table.basic(GoType.COMPLEX128);
            case 10 -> table.basic(GoType.STRING);
            case 11 -> table.pointer(table.basic(GoType.INT64));
            case 12 -> table.slice(table.basic(GoType.INT32));
            default -> table.emptyInterface;
        };
    }

    /** A struct or array type of at most {@code depth} levels (a leaf at depth 0). */
    public GoType type(int depth) {
        if (depth == 0 || rnd.nextInt(5) == 0) {
            return leaf();
        }
        if (rnd.nextBoolean()) {
            return table.array(rnd.nextInt(5), type(depth - 1));
        }
        List<Field> fields = new ArrayList<>();
        for (int i = rnd.nextInt(5); i > 0; i--) {
            fields.add(new Field("F" + fields.size(), "", type(depth - 1), false, ""));
        }
        return table.struct(fields.toArray(new Field[0]));
    }

    /** The object {@code make([]T, n)} allocates: slot arrays of {@code n} elements under the backing layout. */
    public static Flat backing(GoType elem, int n) {
        return new Flat(elem.backing(), new long[n * elem.nPrim()], new Object[n * elem.nRef()], new byte[n * elem.nByte()]);
    }
}
