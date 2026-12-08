package graalgo.p3sync.launcher;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * End-to-end regression tests for the r91 red-master fixups
 * (independent review APPROVE-WITH-FIXUPS on tip 148bb87a, FX2/FX4/FX5):
 * reflect MapIter copy/Reset/delete-during-iteration and nil
 * map/chan (bi21/bi22), narrow-array printing (bi17), and
 * struct-interior descent with zero-size same-offset fields incl.
 * write-through aliasing and array-field interiors (bi20/FX5).
 *
 * <p>Expected stdout is gc-verified (go1.27.1, {@code go run} on the
 * identical programs). Pre-fixup, the first program died on the
 * copied iterator ("no live iteration") and the second died on the
 * zero-size-prefix struct field read.
 */
public final class RedMasterR91EndToEndTest {

    private static final String PROG_MAP_ITER = """
            package main

            import (
                "fmt"
                "reflect"
            )

            func main() {
                m := map[string]int{"a": 1, "b": 2, "c": 3}
                it := reflect.ValueOf(m).MapRange()
                fmt.Println("first", it.Next())
                it2 := *it
                n1 := 0
                for it.Next() {
                    n1++
                }
                n2 := 0
                for it2.Next() {
                    n2++
                }
                fmt.Println("remaining", n1, n2)
                func() {
                    defer func() { fmt.Println("reset-zero-panic", recover() != nil) }()
                    it.Reset(reflect.Value{})
                    it.Next()
                }()
                it.Reset(reflect.ValueOf(m))
                c := 0
                for it.Next() {
                    c++
                }
                fmt.Println("reset-count", c)
                it.Reset(reflect.ValueOf(m))
                it.Next()
                for k := range m {
                    delete(m, k)
                }
                c = 1
                for it.Next() {
                    c++
                }
                fmt.Println("delete-during", c)
                var nm map[string]int
                var nc chan int
                fmt.Println("nil", reflect.ValueOf(nm).Len(), reflect.ValueOf(nc).Len(),
                    reflect.ValueOf(nc).Cap(), reflect.ValueOf(nm).MapRange().Next(),
                    len(reflect.ValueOf(nm).MapKeys()))
                fmt.Println("mapkeys", len(reflect.ValueOf(map[string]int{"x": 1, "y": 2}).MapKeys()))
            }
            """;

    private static final String PROG_MAP_ITER_EXPECTED = """
            first true
            remaining 2 2
            reset-zero-panic true
            reset-count 3
            delete-during 1
            nil 0 0 0 false 0
            mapkeys 2
            """;

    private static final String PROG_STRUCT_INTERIOR = """
            package main

            import (
                "fmt"
                "reflect"
                "unsafe"
            )

            type inner struct {
                A int
                B string
            }
            type outer struct {
                _ struct{}
                M inner
                N int
            }
            type outer2 struct {
                N int
                _ struct{}
                M inner
            }
            type outer3 struct {
                _ struct{}
                A [2]inner
                N int
            }

            func main() {
                fmt.Println([2]uint8{200, 250}, [1]int8{-1}, [2]uint16{60000, 2},
                    [1]int32{-5}, [2]uint32{4000000000, 1})
                o := outer{M: inner{7, "hi"}, N: 9}
                fmt.Println(o, reflect.ValueOf(o).Field(1), reflect.ValueOf(o).Field(1).Field(1))
                *(*string)(unsafe.Add(unsafe.Pointer(&o), unsafe.Offsetof(o.M.B))) = "bye"
                fmt.Println("writethrough", o.M.B)
                o2 := outer2{N: 9, M: inner{7, "hi"}}
                fmt.Println(o2, reflect.ValueOf(o2).Field(2), reflect.ValueOf(o2).Field(2).Field(0))
                o3 := outer3{A: [2]inner{{1, "x"}, {2, "y"}}, N: 3}
                fmt.Println(o3, reflect.ValueOf(o3).Field(1).Index(1).Field(1))
                *(*string)(unsafe.Add(unsafe.Pointer(&o3.A[1]), unsafe.Offsetof(inner{}.B))) = "z"
                fmt.Println("arrstruct-writethrough", o3.A[1].B)
                bare := [2]inner{{1, "x"}, {2, "y"}}
                fmt.Println(bare, reflect.ValueOf(bare).Index(1).Field(1),
                    reflect.ValueOf(bare).Index(0).Field(0))
                fmt.Println(reflect.ValueOf([2]uint8{200, 250}).Index(0).Uint(),
                    reflect.ValueOf([2]uint16{60000, 2}).Index(0).Uint(),
                    reflect.ValueOf([]uint8{200, 250}).Index(1).Uint())
            }
            """;

    private static final String PROG_STRUCT_INTERIOR_EXPECTED = """
            [200 250] [-1] [60000 2] [-5] [4000000000 1]
            {{} {7 hi} 9} {7 hi} hi
            writethrough bye
            {9 {} {7 hi}} {7 hi} 7
            {{} [{1 x} {2 y}] 3} y
            arrstruct-writethrough z
            [{1 x} {2 y}] y 1
            200 60000 250
            """;

    /**
     * A byte offset into the middle of a non-aggregate field names
     * no storage in the value model (D5): it must fail loudly, never
     * return a wrong value. (gc reads the high bytes of A here;
     * graalgo's documented D5 trap is the pinned behavior.)
     */
    private static final String PROG_NON_AGGREGATE_INTERIOR = """
            package main

            import (
                "fmt"
                "unsafe"
            )

            type S struct {
                A int64
                B int64
            }

            func main() {
                s := S{A: 0x1122334455667788, B: 2}
                p := (*int32)(unsafe.Add(unsafe.Pointer(&s), 4))
                fmt.Println(*p)
            }
            """;

    private record RunResult(int exit, String stdout, String stderr) {}

    private static RunResult runProgram(String name, String src) throws Exception {
        Path dir = Files.createTempDirectory("graalgo-r91-test");
        Path f = dir.resolve(name);
        Files.writeString(f, src, StandardCharsets.UTF_8);
        PrintStream oldOut = System.out;
        PrintStream oldErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        int code;
        try {
            code = P3SyncMain.run(new String[] {"--gmp=1", f.toString()});
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
        return new RunResult(code, outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    private static void assertProgram(String name, String src, String expected)
            throws Exception {
        RunResult r = runProgram(name, src);
        if (r.exit() != 0) {
            throw new AssertionError(name + ": exit " + r.exit()
                    + " stdout=<" + r.stdout() + "> stderr=<" + r.stderr() + ">");
        }
        if (!r.stdout().equals(expected)) {
            throw new AssertionError(name + ": stdout mismatch\nexpected=<" + expected
                    + ">\nactual=<" + r.stdout() + ">");
        }
    }

    public void testMapIterCopyResetDeleteAndNil() throws Exception {
        assertProgram("r91mapiter.go", PROG_MAP_ITER, PROG_MAP_ITER_EXPECTED);
    }

    public void testStructInteriorZeroSizeAndCarriers() throws Exception {
        assertProgram("r91struct.go", PROG_STRUCT_INTERIOR, PROG_STRUCT_INTERIOR_EXPECTED);
    }

    public void testNonAggregateInteriorFailsLoudly() throws Exception {
        RunResult r = runProgram("r91nonagg.go", PROG_NON_AGGREGATE_INTERIOR);
        if (r.exit() == 0) {
            throw new AssertionError("non-aggregate interior read must fail loudly (D5), "
                    + "got exit 0 stdout=<" + r.stdout() + ">");
        }
    }
}
