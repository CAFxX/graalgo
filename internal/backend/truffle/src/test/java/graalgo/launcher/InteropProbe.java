package graalgo.launcher;

import graalgo.language.GoLanguage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.ByteSequence;
import org.graalvm.polyglot.proxy.ProxyArray;
import org.graalvm.polyglot.proxy.ProxyHashMap;

/**
 * Loads test/m1r/interop/lib.go as a library ({@code go.RunMain=false}) and calls into it from
 * Java (ADR-0025 S2, BUG-0241): one check per row of the ADR's interop table (members, arrays,
 * hashes, executables, null, numbers, strings, meta-objects, exceptions, identity), round trips
 * Go → host → Go through the library's identity functions per kind (random values, seed printed),
 * arity and type errors, a panic that leaves the context usable, views that see the program's
 * writes and the program seeing the host's, Go funcs called back, a parking call, the hard exits
 * (os.Exit in a call, a panic in init), the one-library-per-context and one-program-per-process
 * rules, and a second context that starts fresh. Then the ADR's lifecycle matrix
 * ({@link LifecycleProbe}).
 *
 * <p>A second library, test/m1r/interop/plain.go, has no {@code graalgo/polyglot}: a host value
 * with no natural Go type is refused at its interface parameter ({@link #withoutValueType}).
 *
 * <p>Usage: {@code InteropProbe <lib.go executable> <plain.go executable>}; prints
 * {@code interop probe: ok} on success.
 * The seed is {@code -Dgraalgo.test.seed} or the clock, and is printed on stderr.
 */
public final class InteropProbe {
    private InteropProbe() {}

    private static Source source;
    private static String exe;
    private static final AtomicInteger CHECKS = new AtomicInteger();
    private static long seed;

    private static void check(boolean ok, Supplier<String> what) {
        CHECKS.incrementAndGet();
        if (!ok) {
            throw new AssertionError(what.get() + " (seed " + seed + ")");
        }
    }

    private static void check(boolean ok, String what) {
        check(ok, () -> what);
    }

    /** The most classes a warm program start may load: none are needed (the JVM's own aside). */
    private static final long WARM_START_CLASSES = 200;

    /**
     * A program start, once its code paths are warm, loads (next to) no classes. Building a
     * function walked its GIR through new reflective accessors, and under the launchers'
     * {@code CUSTOMIZE_THRESHOLD=-1} (this JVM's too, hostprobe.sh) each one's first call spun a
     * class: ~2,300 per warm start of this program, seconds of a loaded host's CPU before {@code main}
     * (BUG-0392: a lifecycle cell timed out before its state). The count is deterministic: the
     * same program, run twice.
     */
    private static void warmStartLoadsNoClasses() {
        java.lang.management.ClassLoadingMXBean classes = java.lang.management.ManagementFactory.getClassLoadingMXBean();
        long[] loaded = new long[1];
        for (int run = 0; run < 2; run++) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long before = classes.getTotalLoadedClassCount();
            try (Context c = GoPolyglot.newContextBuilder(2, new String[] {exe}).out(out).err(out)
                    .environment(Map.of()).build()) {
                c.eval(source);
            }
            loaded[0] = classes.getTotalLoadedClassCount() - before;
            check(out.toString(StandardCharsets.UTF_8).equals("main ran\n"), () -> "a program run: " + out);
        }
        check(loaded[0] <= WARM_START_CLASSES, () -> "a warm program start loaded " + loaded[0] + " classes");
    }

    /** Runs {@code r}, which must throw a {@code type}; returns it. */
    private static <E extends Throwable> E expect(Class<E> type, Runnable r, String what) {
        try {
            r.run();
        } catch (Throwable t) {
            check(type.isInstance(t), () -> what + ": threw " + t);
            return type.cast(t);
        }
        throw new AssertionError(what + ": no " + type.getSimpleName() + " (seed " + seed + ")");
    }

    /** {@code r} must end in the context's hard exit with {@code status}; closing it reports it again. */
    private static void exited(Runnable r, int status, String what) {
        PolyglotException e = expect(PolyglotException.class, r, what);
        check(e.isExit() && e.getExitStatus() == status, () -> what + ": " + e);
    }

    private static Context library(ByteArrayOutputStream streams, Map<String, String> env) {
        return GoPolyglot.newContextBuilder(2, new String[] {exe}).option("go.RunMain", "false")
                .environment(env).out(streams).err(streams).build();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("usage: InteropProbe <lib.go executable> <plain.go executable>");
        }
        exe = args[0];
        source = Source.newBuilder(GoLanguage.ID, ByteSequence.create(BundleMain.readBundle(exe)), exe)
                .mimeType(GoLanguage.BUNDLE_MIME).buildLiteral();
        seed = Long.getLong("graalgo.test.seed", System.nanoTime());
        Random rnd = new Random(seed);

        ByteArrayOutputStream streams = new ByteArrayOutputStream();
        try (Context c = library(streams, Map.of())) {
            Value module = c.eval(source);
            Value m = module.getMember("main");
            module(module, m, c);
            numbers(m, rnd);
            strings(m, rnd);
            composites(m, rnd);
            calls(m);
            exceptions(m);
            edges(module, m, rnd);
            protocol(module, m);
            children(m, streams);
        }
        check(!streams.toString(StandardCharsets.UTF_8).contains("main ran"), () -> "main ran: " + streams);

        // A second context starts from fresh package storage; os.Exit in a call is its hard exit.
        Context second = library(new ByteArrayOutputStream(), Map.of());
        Value main2 = second.eval(source).getMember("main");
        check(main2.getMember("Counter").asLong() == 41, "a second context sees the first one's write");
        exited(() -> main2.getMember("Exit").execute(3), 3, "os.Exit(3)");
        exited(second::close, 3, "closing the exited context");

        // A panic in a package initializer is the eval's hard exit (status 2), reported as by gc.
        ByteArrayOutputStream initErr = new ByteArrayOutputStream();
        Context failed = library(initErr, Map.of("INTEROP_INIT", "panic"));
        exited(() -> failed.eval(source), 2, "panic in init");
        check(initErr.toString(StandardCharsets.UTF_8).startsWith("panic: init boom"), () -> "panic in init: " + initErr);
        exited(failed::close, 2, "closing the context whose init panicked");

        // runtime.Goexit in an initializer leaves the library half initialized: a fatal error, as gc's.
        ByteArrayOutputStream goexitErr = new ByteArrayOutputStream();
        Context quit = library(goexitErr, Map.of("INTEROP_INIT", "goexit"));
        exited(() -> quit.eval(source), 2, "Goexit in init");
        check(goexitErr.toString(StandardCharsets.UTF_8).startsWith("fatal error: "), () -> "Goexit in init: " + goexitErr);
        exited(quit::close, 2, "closing the context whose init called Goexit");

        concurrency(rnd);
        reentry();
        hostArrays();
        withoutValueType(args[1]);
        System.err.println("interop probe: calling out, " + PolyglotProbe.run(source, exe) + " checks");
        System.err.println("interop probe: guests, " + PolyglotProbe.guests(source, exe, seed) + " checks");
        com.sun.management.OperatingSystemMXBean os =
                (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        long jsStart = System.nanoTime();
        long jsCpu = os.getProcessCpuTime();
        int jsChecks = PolyglotProbe.js(source, exe, seed);
        System.err.printf("interop probe: real JS, %d checks in %d ms (%d ms CPU)%n", jsChecks,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - jsStart),
                TimeUnit.NANOSECONDS.toMillis(os.getProcessCpuTime() - jsCpu));
        long lifecycleStart = System.nanoTime();
        long lifecycleCpu = os.getProcessCpuTime();
        int cells = LifecycleProbe.run(source, exe);
        System.err.printf("interop probe: lifecycle matrix, %d cells in %d ms (%d ms CPU)%n", cells,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lifecycleStart),
                TimeUnit.NANOSECONDS.toMillis(os.getProcessCpuTime() - lifecycleCpu));

        // Every exit released the process's program slot: the next library loads.
        try (Context c = library(new ByteArrayOutputStream(), Map.of())) {
            check(c.eval(source).getMember("main").getMember("Counter").asLong() == 41, "a library after two exits");
        }
        warmStartLoadsNoClasses();
        System.err.println("interop probe: " + CHECKS + " checks, seed " + seed);
        System.out.println("interop probe: ok");
    }

    /**
     * Go cannot be called from a thread that is running Go, nor from one inside a call of the
     * context's streams — the program's own write, a child's output pump, a read of the input:
     * the call would wait for a goroutine while holding what that goroutine may need.
     */
    private static void reentry() throws Exception {
        AtomicReference<Value> add = new AtomicReference<>();
        BlockingQueue<String> answers = new LinkedBlockingQueue<>();
        Runnable callBack = () -> {
            try {
                answers.add("returned " + add.get().execute(2, 3));
            } catch (PolyglotException e) {
                answers.add(String.valueOf(e.getMessage()));
            }
        };
        OutputStream out = new OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                callBack.run();
            }
        };
        InputStream in = new InputStream() {
            @Override
            public int read() {
                callBack.run();
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return read();
            }
        };
        try (Context c = GoPolyglot.newContextBuilder(2, new String[] {exe}).option("go.RunMain", "false").in(in).out(out)
                .err(new ByteArrayOutputStream()).build()) {
            Value m = c.eval(source).getMember("main");
            add.set(m.getMember("Add"));
            m.getMember("Say").execute("x");
            refused(answers, "the program's own write");
            // The child writes only once the call that started it is over: its pump's thread does.
            Path gate = Path.of(exe).resolveSibling("gate");
            check(m.getMember("Later").execute(gate.toString()).isNull(), "starting the child");
            Files.createFile(gate);
            refused(answers, "a child's output pump");
            check(m.getMember("ReadInput").execute().asInt() == 0, "the input's end");
            refused(answers, "a read of the input");
            check(add.get().execute(2, 3).asInt() == 5, "the library after the refused calls");
        }
    }

    private static void refused(BlockingQueue<String> answers, String from) throws InterruptedException {
        String answer = answers.poll(60, TimeUnit.SECONDS);
        check(answer != null && answer.contains("from a thread that runs Go"), () -> "a call from " + from + ": " + answer);
    }

    /**
     * A library without {@code graalgo/polyglot} has no Value type (ADR-0026 §1): a host value
     * with no natural Go type is refused at its interface parameter, a number still crosses.
     */
    private static void withoutValueType(String plain) throws java.io.IOException {
        Source s = Source.newBuilder(GoLanguage.ID, ByteSequence.create(BundleMain.readBundle(plain)), plain)
                .mimeType(GoLanguage.BUNDLE_MIME).buildLiteral();
        try (Context c = GoPolyglot.newContextBuilder(2, new String[] {plain}).option("go.RunMain", "false").build()) {
            Value kind = c.eval(s).getMember("main").getMember("Kind");
            check(kind.execute(7).asString().equals("int"), "a number into the plain library's interface");
            IllegalArgumentException refused = expect(IllegalArgumentException.class,
                    () -> kind.execute(ProxyArray.fromArray(1)), "a host array in an interface, no Value type");
            // ToGo's refusal of a value with no Go type: no "(why)" suffix, unlike a dynamic
            // type that does not implement the interface.
            check(refused.getMessage().contains(" as Go interface {} Provided arguments"), () -> "the refusal: " + refused.getMessage());
        }
    }

    /** A host array's claimed size allocates nothing, and nesting a value in itself is refused. */
    private static void hostArrays() {
        try (Context c = library(new ByteArrayOutputStream(), Map.of())) {
            Value m = c.eval(source).getMember("main");
            ProxyArray lying = new ProxyArray() {
                @Override
                public Object get(long index) {
                    return index < 3 ? 1 : "not a number";
                }

                @Override
                public void set(long index, Value value) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public long getSize() {
                    return Integer.MAX_VALUE;
                }
            };
            IllegalArgumentException e = expect(IllegalArgumentException.class, () -> m.getMember("Len").execute(lying),
                    "a huge host array with a bad fourth element");
            check(e.getMessage().contains("not a number"), () -> "lying array: " + e.getMessage());
            ProxyArray[] self = new ProxyArray[1];
            self[0] = new ProxyArray() {
                @Override
                public Object get(long index) {
                    return self[0];
                }

                @Override
                public void set(long index, Value value) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public long getSize() {
                    return 1;
                }
            };
            IllegalArgumentException deep = expect(IllegalArgumentException.class,
                    () -> m.getMember("DeepLen").execute(self[0]), "a host array that contains itself");
            // Said once, by the level that gave up, not re-said by each of the 200 around it.
            check(deep.getMessage().contains("nested") && deep.getMessage().indexOf("cannot use")
                    == deep.getMessage().lastIndexOf("cannot use"), () -> "self-containing array: " + deep.getMessage());
            check(m.getMember("DeepLen").execute(ProxyArray.fromArray(ProxyArray.fromArray())).asInt() == 1, "a nest");
            // Shared parts: three small arrays that stand for 2^30 elements.
            Object shared = null;
            for (int level = 0; level < 3; level++) {
                Object[] elements = new Object[1024];
                Arrays.fill(elements, shared);
                shared = ProxyArray.fromArray(elements);
            }
            Object dag = shared;
            IllegalArgumentException wide = expect(IllegalArgumentException.class, () -> m.getMember("DeepLen").execute(dag),
                    "a host array that stands for 2^30 elements");
            check(wide.getMessage().contains("elements"), () -> "shared parts: " + wide.getMessage());
        }
    }

    /** The module and package objects: members, variables, constants, the one-library rules. */
    private static void module(Value module, Value m, Context c) {
        // The packages a program imports, not the implementation's layers under them.
        Set<String> packages = module.getMemberKeys();
        check(packages.containsAll(Set.of("main", "errors", "os")) && packages.stream().noneMatch(p -> {
            List<String> path = List.of(p.split("/"));
            return path.contains("internal") || Set.of("runtime", "syscall", "vendor").contains(path.get(0));
        }), () -> "module members: " + packages);
        for (String hidden : new String[] {"runtime", "syscall", "internal/abi"}) {
            check(!module.hasMember(hidden) && module.getMember(hidden) == null, () -> "module exports " + hidden);
        }
        check(m.toString().equals("package main") && module.getMember("nope") == null, "package object");
        Set<String> keys = m.getMemberKeys();
        check(keys.containsAll(Set.of("Add", "Counter", "Names", "Greeting", "Big", "MaxU", "Ratio", "EchoAny"))
                && !keys.contains("Generic") && !keys.contains("hidden") && !keys.contains("Huge")
                && !keys.contains("notExported") && !keys.contains("Point") && !keys.contains("main")
                && !keys.contains("init"), () -> "package members: " + keys);
        check(m.getMember("InitState").asString().equals("initialized"), "init ran before the eval returned");
        check(m.getMember("Greeting").asString().equals("hello") && m.getMember("Big").asLong() == 1L << 62
                && m.getMember("Ratio").asDouble() == 3.25, "constants");
        Value maxU = m.getMember("MaxU");
        check(maxU.isNumber() && !maxU.fitsInLong() && maxU.fitsInBigInteger()
                && maxU.asBigInteger().equals(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)), "uint64 constant 2^64-1");
        check(m.getMember("Counter").asLong() == 41, "variable");
        m.putMember("Counter", 7);
        check(m.getMember("CounterValue").execute().asLong() == 7, "the program sees the host's write of a variable");
        m.getMember("Mutate").execute();
        check(m.getMember("Counter").asLong() == 8, "the host sees the program's write of a variable");
        expect(UnsupportedOperationException.class, () -> m.putMember("Greeting", "x"), "write a constant");
        expect(IllegalArgumentException.class, () -> m.putMember("Counter", "x"), "write a string to an int64 variable");
        check(m.invokeMember("Add", 2, 3).asInt() == 5, "invokeMember");
        PolyglotException again = expect(PolyglotException.class, () -> c.eval(source), "second eval");
        check(again.getMessage().contains("already holds a Go library"), () -> "second eval: " + again.getMessage());
        try (Context other = GoPolyglot.newContextBuilder(1, new String[] {exe}).out(new ByteArrayOutputStream()).build()) {
            PolyglotException busy = expect(PolyglotException.class, () -> other.eval(source), "a program while a library is loaded");
            check(busy.getMessage().contains("one Go program per process"), () -> "busy: " + busy.getMessage());
        }
    }

    /** Round trips per numeric kind (random, in range), range errors, uint64 >= 2^63. */
    private static void numbers(Value m, Random rnd) {
        record Kind(String fn, int bits, boolean unsigned) {}
        Kind[] kinds = {new Kind("EchoInt8", 8, false), new Kind("EchoInt16", 16, false), new Kind("EchoInt32", 32, false),
            new Kind("EchoInt64", 64, false), new Kind("EchoInt", 64, false), new Kind("EchoUint8", 8, true),
            new Kind("EchoUint16", 16, true), new Kind("EchoUint32", 32, true), new Kind("EchoUint64", 64, true),
            new Kind("EchoUint", 64, true), new Kind("EchoUintptr", 64, true)};
        for (Kind k : kinds) {
            Value f = m.getMember(k.fn);
            for (int i = 0; i < 50; i++) {
                long bits = rnd.nextLong();
                if (k.bits < 64) {
                    bits = k.unsigned ? bits >>> (64 - k.bits) : bits >> (64 - k.bits);
                }
                long x = bits;
                if (k.unsigned && k.bits == 64 && x < 0) {
                    BigInteger big = new BigInteger(Long.toUnsignedString(x));
                    Value r = f.execute(big);
                    check(r.fitsInBigInteger() && !r.fitsInLong() && r.asBigInteger().equals(big),
                            () -> k.fn + "(" + big + ") = " + r);
                } else {
                    Value r = f.execute(x);
                    check(r.fitsInLong() && r.asLong() == x, () -> k.fn + "(" + x + ") = " + r);
                }
            }
            long over = k.unsigned ? (k.bits == 64 ? -1 : 1L << k.bits) : (k.bits == 64 ? 0 : 1L << (k.bits - 1));
            if (over != 0) {
                expect(IllegalArgumentException.class, () -> f.execute(over), k.fn + "(" + over + ") is out of range");
            }
            expect(IllegalArgumentException.class, () -> f.execute(1.5), k.fn + "(1.5)");
        }
        expect(IllegalArgumentException.class, () -> m.getMember("EchoUint64").execute(BigInteger.ONE.shiftLeft(64)),
                "EchoUint64(2^64)");
        Value twoTo63 = m.getMember("EchoUint64").execute(BigInteger.ONE.shiftLeft(63));
        check(twoTo63.fitsInDouble() && twoTo63.asDouble() == 0x1p63 && !twoTo63.fitsInLong()
                && twoTo63.getMetaObject().getMetaQualifiedName().equals("uint64"), "2^63 as uint64: " + twoTo63);
        check(m.getMember("EchoUint64").execute(BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE)).fitsInDouble() == false,
                "2^63+1 is not exact in a double");
        Value f64 = m.getMember("EchoFloat64");
        Value f32 = m.getMember("EchoFloat32");
        for (int i = 0; i < 50; i++) {
            double d = Double.longBitsToDouble(rnd.nextLong());
            float fl = Float.intBitsToFloat(rnd.nextInt());
            Value rd = f64.execute(d);
            Value rf = f32.execute((double) fl);
            check(Double.compare(rd.asDouble(), d) == 0, () -> "EchoFloat64(" + d + ") = " + rd);
            check(Float.compare((float) rf.asDouble(), fl) == 0, () -> "EchoFloat32(" + fl + ") = " + rf);
        }
        check(f32.execute(0.1).asDouble() == (double) 0.1f, "float32 rounds as Go's conversion");
        check(m.getMember("EchoCelsius").execute(21.5).asDouble() == 21.5, "a named float type");
        IllegalArgumentException level = expect(IllegalArgumentException.class,
                () -> m.getMember("EchoLevel").execute(128), "EchoLevel(128) is out of range");
        check(level.getMessage().contains("as Go main.Level (out of range)"), () -> "a named integer type's range: "
                + level.getMessage());
        check(m.getMember("EchoBool").execute(true).asBoolean() && !m.getMember("EchoBool").execute(false).asBoolean(), "bool");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoBool").execute(1), "EchoBool(1)");
    }

    /** Strings: random text round trips; invalid UTF-8 and lone surrogates become U+FFFD. */
    private static void strings(Value m, Random rnd) {
        Value echo = m.getMember("EchoString");
        for (int i = 0; i < 50; i++) {
            // UTF-16 units, surrogates paired or not: a pair stays, each unpaired one is U+FFFD.
            StringBuilder sb = new StringBuilder();
            for (int n = rnd.nextInt(8); n > 0; n--) {
                sb.append((char) (rnd.nextBoolean() ? 'a' + rnd.nextInt(26) : 0xD800 + rnd.nextInt(0x800)));
            }
            String s = sb.toString();
            String want = s.codePoints().map(cp -> cp >= 0xD800 && cp < 0xE000 ? 0xFFFD : cp)
                    .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
            check(echo.execute(s).asString().equals(want), () -> "surrogates of " + s.chars().boxed().toList());
        }
        for (int i = 0; i < 50; i++) {
            StringBuilder sb = new StringBuilder();
            for (int n = rnd.nextInt(12); n > 0; n--) {
                int cp;
                do {
                    cp = rnd.nextBoolean() ? rnd.nextInt(0x80) : rnd.nextInt(0x110000);
                } while (Character.isSurrogate((char) cp) && cp < 0x10000);
                sb.appendCodePoint(cp);
            }
            String s = sb.toString();
            Value r = echo.execute(s);
            check(r.isString() && r.asString().equals(s), () -> "EchoString(" + s + ") = " + r);
        }
        check(m.getMember("Invalid").execute().asString().equals("a�b��"), "invalid UTF-8 decodes as Go's []rune");
        check(echo.execute("x\uD800y").asString().equals("x�y"), "a lone surrogate is U+FFFD");
    }

    /** Slices, arrays, []byte, structs, pointers, maps, interfaces, channels: views, copies, identity. */
    private static void composites(Value m, Random rnd) {
        Value names = m.getMember("Names");
        check(names.hasArrayElements() && names.getArraySize() == 2 && names.getArrayElement(0).asString().equals("z"),
                "a slice view sees the program's earlier write");
        names.setArrayElement(1, "w");
        check(m.getMember("NamesAt").execute(1).asString().equals("w"), "the program sees the host's slice write");
        expect(ArrayIndexOutOfBoundsException.class, () -> names.getArrayElement(2), "index past len");
        check(m.getMember("NilSlice").isNull() && m.getMember("EchoPtr").execute((Object) null).isNull(), "nil");

        long[] ints = rnd.longs(rnd.nextInt(20), -1000, 1000).toArray();
        Object[] boxed = new Object[ints.length];
        for (int i = 0; i < ints.length; i++) {
            boxed[i] = ints[i];
        }
        Value echoed = m.getMember("EchoInts").execute(ProxyArray.fromArray(boxed));
        check(echoed.getArraySize() == ints.length, "EchoInts size");
        for (int i = 0; i < ints.length; i++) {
            check(echoed.getArrayElement(i).asLong() == ints[i], "EchoInts element " + i);
        }
        check(m.getMember("Len").execute(echoed).asInt() == ints.length, "a slice view passed back to Go");
        Value bytes = m.getMember("EchoBytes").execute(ProxyArray.fromArray(0L, 255L, 128L));
        check(bytes.getArraySize() == 3 && bytes.getArrayElement(1).asInt() == 255, "[]byte");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoBytes").execute(ProxyArray.fromArray(256L)), "byte 256");
        Value arr = m.getMember("EchoArray").execute(ProxyArray.fromArray(1, 2, 3));
        check(arr.getArraySize() == 3 && arr.getArrayElement(2).asInt() == 3
                && arr.getMetaObject().getMetaQualifiedName().equals("[3]int16"), "array");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoArray").execute(ProxyArray.fromArray(1, 2)), "array of 2 for [3]");

        Value origin = m.getMember("Origin");
        check(origin.getMemberKeys().equals(Set.of("X", "Y", "Tags")), () -> "struct members: " + origin.getMemberKeys());
        check(origin.getMember("X").asInt() == 1 && origin.getMember("Tags").isNull(), "struct fields");
        origin.putMember("X", 9);
        check(m.getMember("OriginX").execute().asInt() == 9, "the program sees the host's write through *T");
        check(origin.equals(m.getMember("Origin")) && !origin.equals(m.getMember("NewPoint").execute(9, 2)),
                "identity of *T");
        check(m.getMember("Same").execute(origin, m.getMember("Origin")).asBoolean()
                && !m.getMember("Same").execute(origin, m.getMember("NewPoint").execute(9, 2)).asBoolean(),
                "*T round trip keeps the pointer");
        Value copy = m.getMember("EchoPoint").execute(origin);
        copy.putMember("X", 100);
        check(m.getMember("OriginX").execute().asInt() == 9 && copy.getMember("X").asInt() == 100, "a struct value is a copy");
        check(copy.getMetaObject().getMetaQualifiedName().equals("main.Point")
                && origin.getMetaObject().getMetaQualifiedName().equals("*main.Point")
                && origin.getMetaObject().isMetaInstance(m.getMember("NewPoint").execute(1, 1))
                && !origin.getMetaObject().isMetaInstance(copy) && origin.toString().equals("&main.Point{…}"),
                () -> "meta-objects: " + copy.getMetaObject() + ", " + origin.getMetaObject() + ", " + origin);
        expect(UnsupportedOperationException.class, () -> origin.putMember("hidden", "x"), "unexported field");

        Value table = m.getMember("Table");
        check(table.hasHashEntries() && table.getHashSize() == 2 && table.getHashValue("two").asInt() == 2,
                "a map view sees the program's write");
        table.putHashEntry("three", 3);
        check(m.getMember("TableGet").execute("three").asInt() == 3, "the program sees the host's map write");
        check(table.removeHashEntry("one") && m.getMember("TableGet").execute("one").asInt() == 0, "map remove");
        check(!table.hasHashEntry(5) && !table.hasHashEntry("one"), "absent and inconvertible keys");
        Map<String, Integer> seen = new HashMap<>();
        Value it = table.getHashEntriesIterator();
        while (it.hasIteratorNextElement()) {
            Value e = it.getIteratorNextElement();
            seen.put(e.getArrayElement(0).asString(), e.getArrayElement(1).asInt());
        }
        check(seen.equals(Map.of("two", 2, "three", 3)), () -> "map iteration: " + seen);
        Map<Object, Object> host = new HashMap<>();
        for (int i = rnd.nextInt(10); i > 0; i--) {
            host.put("k" + rnd.nextInt(1000), (long) rnd.nextInt());
        }
        Value echoedMap = m.getMember("EchoMap").execute(ProxyHashMap.from(host));
        check(echoedMap.getHashSize() == host.size() || (host.isEmpty() && echoedMap.getHashSize() == 0),
                () -> "EchoMap size " + echoedMap);
        for (Map.Entry<Object, Object> e : host.entrySet()) {
            check(echoedMap.getHashValue(e.getKey()).asLong() == (long) e.getValue(), "EchoMap entry " + e);
        }

        Value kind = m.getMember("Kind");
        check(kind.execute(true).asString().equals("bool") && kind.execute(5).asString().equals("int")
                && kind.execute(2.5).asString().equals("float64") && kind.execute("s").asString().equals("string")
                && kind.execute((Object) null).asString().equals("nil") && kind.execute(origin).asString().equals("*Point")
                && kind.execute(copy).asString().equals("Point"), "host values in an interface");
        Value any = m.getMember("EchoAny");
        check(any.execute(origin).equals(origin) && any.execute("x").asString().equals("x") && any.execute(7).asInt() == 7,
                "any round trip");
        Value ch = m.getMember("MakeChan").execute();
        check(ch.getMetaObject().getMetaQualifiedName().equals("chan int") && !ch.hasMembers()
                && m.getMember("EchoChan").execute(ch).getMetaObject().getMetaQualifiedName().equals("chan int"),
                "a channel is an opaque handle that converts back");
    }

    /** Calls: results, arity and type errors, variadics, errors, callbacks, parking. */
    private static void calls(Value m) {
        Value add = m.getMember("Add");
        check(add.canExecute() && add.execute(2, 3).asInt() == 5, "Add");
        expect(IllegalArgumentException.class, () -> add.execute(1), "arity");
        expect(IllegalArgumentException.class, () -> add.execute("x", 1), "argument type");
        check(m.getMember("Sum").execute().asInt() == -1 && m.getMember("Sum").execute(1, 2, 3).asInt() == 6, "variadic");
        check(m.getMember("Nothing").execute().isNull(), "no result is nil");
        Value pair = m.getMember("Pair").execute();
        check(pair.getArraySize() == 2 && pair.getArrayElement(0).asString().equals("two") && pair.getArrayElement(1).asInt() == 2,
                "several results");
        check(m.getMember("Div").execute(6, 3).asInt() == 2 && m.getMember("NilError").execute().isNull()
                && m.getMember("Shout").execute("hi", null).asString().equals("hi!"), "a nil trailing error is dropped");
        PolyglotException div = expect(PolyglotException.class, () -> m.getMember("Div").execute(1, 0), "error result");
        check(div.isGuestException() && !div.isExit() && div.getMessage().equals("division by zero")
                && div.getGuestObject().getMember("value").getMetaObject().getMetaQualifiedName().equals("*errors.errorString"),
                () -> "error result: " + div);
        PolyglotException fail = expect(PolyglotException.class, () -> m.getMember("Fail").execute(), "custom error");
        check(fail.getMessage().equals("my error 7")
                && fail.getGuestObject().getMember("value").getMember("Code").asInt() == 7, () -> "custom error: " + fail);
        Value adder = m.getMember("Adder").execute(10);
        check(adder.canExecute() && adder.execute(5).asInt() == 15, "a Go closure called back");
        check(m.getMember("Apply").execute(m.getMember("Adder").execute(1), 5).asInt() == 6, "a Go func passed back to Go");
        check(m.getMember("EchoFunc").execute(adder).execute(1).asInt() == 11, "func round trip");
        check(m.getMember("Parks").execute().asInt() == 7, "a call that parks");
    }

    /** Values at the edges of the table, and round trips Go → host → Go over generated values. */
    private static void edges(Value module, Value m, Random rnd) {
        check(m.getMember("Flag").asBoolean() && m.getMember("Letter").asInt() == 'a'
                && m.getMember("Small").asDouble() == (double) 0.1f && !m.hasMember("HugeFloat")
                && m.getMember("Cplx").getMetaObject().getMetaQualifiedName().equals("complex128"), "constants of every kind");
        check(m.getMember("Kind").execute(2.0).asString().equals("float64")
                && m.getMember("Kind").execute(2.0f).asString().equals("float64"), "a host double in an interface is a float64");
        Value empty = m.getMember("Empty").execute();
        check(!empty.isNull() && empty.getArraySize() == 0, "an empty slice is not nil");
        check(!m.getMember("IsNil").execute(ProxyArray.fromArray()).asBoolean()
                && m.getMember("IsNil").execute((Object) null).asBoolean(), "an empty host array is an empty slice, null is nil");
        Value nest = m.getMember("Nest");
        Value inner = m.getMember("InnerOf").execute(nest);
        check(!nest.equals(inner) && inner.equals(m.getMember("InnerOf").execute(nest)),
                "a struct and its first field are two pointers");
        check(nest.getMemberKeys().equals(Set.of("Inner")), () -> "a blank field is no member: " + nest.getMemberKeys());
        Value unit = m.getMember("Unit").execute();
        check(!unit.isNull() && unit.getMemberKeys().isEmpty(), "a pointer to an empty struct");

        for (int i = 0; i < 20; i++) {
            Object[] grid = new Object[rnd.nextInt(4)];
            List<List<String>> want = new ArrayList<>();
            for (int r = 0; r < grid.length; r++) {
                Object[] row = new Object[rnd.nextInt(4)];
                for (int c = 0; c < row.length; c++) {
                    row[c] = "c" + rnd.nextInt(100);
                }
                grid[r] = ProxyArray.fromArray(row);
                want.add(List.of(Arrays.copyOf(row, row.length, String[].class)));
            }
            Value r = m.getMember("EchoGrid").execute(ProxyArray.fromArray(grid));
            check(strings2(r).equals(want) && strings2(m.getMember("EchoGrid").execute(r)).equals(want),
                    () -> "EchoGrid(" + want + ")");

            Map<Object, Object> flags = new HashMap<>();
            for (int n = rnd.nextInt(4); n > 0; n--) {
                flags.put((long) rnd.nextInt(100), ProxyArray.fromArray(rnd.nextBoolean(), rnd.nextBoolean()));
            }
            Value rf = m.getMember("EchoFlags").execute(ProxyHashMap.from(flags));
            check(rf.getHashSize() == flags.size(), () -> "EchoFlags size " + rf);
            for (Map.Entry<Object, Object> e : flags.entrySet()) {
                ProxyArray bools = (ProxyArray) e.getValue();
                Value got = rf.getHashValue(e.getKey());
                check(got.getArrayElement(0).asBoolean() == (boolean) bools.get(0)
                        && got.getArrayElement(1).asBoolean() == (boolean) bools.get(1), () -> "EchoFlags " + e.getKey());
            }
        }

        Value slice = m.getMember("EchoInts").execute(ProxyArray.fromArray(1, 2));
        check(m.getMember("SameBacking").execute(slice, m.getMember("EchoInts").execute(slice)).asBoolean(),
                "a slice view goes back as the same backing array");
        Value ch = m.getMember("MakeChan").execute();
        check(m.getMember("SameChan").execute(ch, m.getMember("EchoChan").execute(ch)).asBoolean(), "the same channel");
        long v = rnd.nextInt();
        Value ptr = m.getMember("IntPtr").execute(v);
        check(m.getMember("Deref").execute(ptr).asLong() == v && !ptr.hasMembers()
                && ptr.toString().equals("*int(…)"), () -> "an opaque pointer: " + ptr);
        Value parts = m.getMember("Parts").execute(m.getMember("Rect").execute(v, 2.5));
        check(parts.getArrayElement(0).asDouble() == v && parts.getArrayElement(1).asDouble() == 2.5, "an opaque complex");
        Value huge = m.getMember("EchoUint64").execute(BigInteger.ONE.shiftLeft(63));
        check(m.getMember("Kind").execute(huge).asString().equals("other") && huge.toString().equals("9223372036854775808")
                && huge.fitsInFloat() && huge.asFloat() == 0x1p63f && !huge.fitsInInt() && !huge.fitsInByte()
                && !huge.fitsInShort(), () -> "a large uint64 view: " + huge);

        Value flagMap = m.getMember("Flags");
        check(flagMap.getHashValue(true).asString().equals("yes") && !flagMap.hasHashEntry(false)
                && flagMap.getHashEntriesIterator().getIteratorNextElement().getArrayElement(0).asBoolean(), "bool keys");
        flagMap.putHashEntry(false, "no");
        check(flagMap.getHashValue(false).asString().equals("no") && flagMap.getHashSize() == 2, "bool key write");
        Value squares = m.getMember("Squares");
        squares.putHashEntry(9, "three");
        check(squares.getHashValue(9).asString().equals("three") && squares.getHashValue(4L).asString().equals("two")
                && !squares.hasHashEntry("4"), "int keys");
        expect(IllegalArgumentException.class, () -> squares.putHashEntry("x", "y"), "a key of the wrong type");
        expect(IllegalArgumentException.class, () -> squares.putHashEntry(1, 1), "a value of the wrong type");
        check(!squares.removeHashEntry(1) && squares.getHashSize() == 2, "remove an absent key");
        check(!squares.hasHashEntry(1) && squares.getHashValueOrDefault(1, "none").toString().equals("none"), "read an absent key");
        Value byAny = m.getMember("ByAny");
        byAny.putHashEntry("a", 1);
        byAny.putHashEntry(2, 2);
        check(byAny.getHashValue("a").asInt() == 1 && byAny.getHashValue(2).asInt() == 2, "interface keys");
        expect(IllegalArgumentException.class, () -> byAny.putHashEntry(slice, 1), "an unhashable key");
        check(!byAny.hasHashEntry(slice), "an unhashable key is in no map");
        Value iterator = byAny.getHashEntriesIterator();
        iterator.getIteratorNextElement();
        iterator.getIteratorNextElement();
        expect(NoSuchElementException.class, iterator::getIteratorNextElement, "past the last entry");

        Value err = m.getMember("Fail");
        PolyglotException fail = expect(PolyglotException.class, () -> err.execute(), "Fail");
        Value myErr = fail.getGuestObject().getMember("value");
        check(m.getMember("Shout").getMetaObject().getMetaSimpleName().equals("func(string, error) (string, error)")
                && m.getMember("Shout").toString().equals("func(string, error) (string, error)"), "a func's type");
        PolyglotException passed = expect(PolyglotException.class, () -> m.getMember("EchoError").execute(myErr), "EchoError");
        check(passed.getMessage().equals("my error 7") && passed.getGuestObject().getMember("value").equals(myErr),
                () -> "an error view in an error parameter: " + passed);
        expect(IllegalArgumentException.class, () -> m.getMember("EchoError").execute("text"), "a string is no error");
        // A host value with no natural Go type crosses into an interface as a graalgo/polyglot.Value,
        // the library having that type (ADR-0026 §1).
        check(m.getMember("Kind").execute(ProxyArray.fromArray(1)).asString().equals("polyglot.Value"),
                "a host array in an interface");
        expect(IllegalArgumentException.class, () -> m.getMember("Add").execute((Object) null, 1), "null to int");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoString").execute(1), "a number to string");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoMap").execute(1), "a number to a map");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoInts").execute(1), "a number to a slice");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoInts").execute(new ProxyArray() {
            @Override
            public Object get(long index) {
                return 0;
            }

            @Override
            public void set(long index, org.graalvm.polyglot.Value value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public long getSize() {
                return 1L << 40;
            }
        }), "an array too long for a slice");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoPoint").execute(1), "a number to a struct");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoPtr").execute(inner), "*Inner to *Point");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoFloat64").execute("1"), "a string to float64");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoFloat32").execute("1"), "a string to float32");
        check(m.getMember("EchoPtr").execute(m.getMember("EchoPoint").execute(m.getMember("Origin"))).getMember("X").asInt() == 9,
                "a struct view to a pointer parameter");

        // Functions the compiler does not build from Go: an intrinsic, a linkname.
        check(module.getMember("time").invokeMember("Sleep", 1000).isNull(), "a std function without a Go body");
        expect(UnsupportedOperationException.class, () -> m.invokeMember("Counter"), "invoke a variable");
        expect(UnsupportedOperationException.class, () -> m.putMember("nope", 1), "write no such member");
        expect(UnsupportedOperationException.class, () -> m.invokeMember("nope"), "invoke no such member");
        check(m.getMetaObject() == null && module.toString().equals("Go module") && m.getMember("NilSlice").toString().equals("nil"),
                "display strings");
    }

    private static List<List<String>> strings2(Value grid) {
        List<List<String>> out = new ArrayList<>();
        for (long r = 0; r < grid.getArraySize(); r++) {
            Value row = grid.getArrayElement(r);
            List<String> cells = new ArrayList<>();
            for (long c = 0; c < row.getArraySize(); c++) {
                cells.add(row.getArrayElement(c).asString());
            }
            out.add(cells);
        }
        return out;
    }

    /** A child's output is in the context's stream when the call that waited for it returns. */
    private static void children(Value m, ByteArrayOutputStream streams) {
        m.getMember("Child").execute();
        check(streams.toString(StandardCharsets.UTF_8).contains("from a child\n"), () -> "a child's output: " + streams);
    }

    /** Nils of every kind, interior pointers, identity, and the messages a host sends beyond the table's rows. */
    private static void protocol(Value module, Value m) {
        check(m.getMember("NilMap").isNull() && m.getMember("NilFunc").isNull() && m.getMember("NilChan").isNull()
                && m.getMember("NilAny").isNull(), "nil of a map, func, channel, interface");
        check(module.hasMembers() && m.hasMembers() && !m.hasMember("nope") && module.getMember("main").hasMember("Add"),
                "module and package members");

        Value table = m.getMember("Table");
        check(m.getMember("EchoMap").execute(table).getHashSize() == table.getHashSize(), "a map view goes back to Go");
        Value arr = m.getMember("EchoArray").execute(ProxyArray.fromArray(1, 2, 3));
        Value again = m.getMember("EchoArray").execute(arr);
        again.setArrayElement(0, 9);
        check(arr.getArrayElement(0).asInt() == 1 && again.getArrayElement(0).asInt() == 9, "an array goes back to Go by value");
        expect(ArrayIndexOutOfBoundsException.class, () -> arr.setArrayElement(3, 1), "no insertion into an array");
        expect(IllegalArgumentException.class, () -> m.getMember("EchoArray").execute(1), "a number to an array");

        Value first = m.getMember("RowAt").execute(0);
        Value second = m.getMember("RowAt").execute(1);
        second.putMember("Y", 8);
        check(m.getMember("RowAt").execute(1).getMember("Y").asInt() == 8 && first.getMember("Y").asInt() == 0
                && !first.equals(second) && second.equals(m.getMember("RowAt").execute(1))
                && second.hashCode() == m.getMember("RowAt").execute(1).hashCode(), "interior pointers");
        check(m.getMember("Same").execute(second, m.getMember("RowAt").execute(1)).asBoolean(),
                "an interior pointer goes back to Go");
        Value copy = m.getMember("EchoPoint").execute(second);
        check(second.hasMembers() && copy.equals(copy) && !copy.equals(m.getMember("EchoPoint").execute(second))
                && !copy.equals(second) && !second.equals(arr) && copy.hashCode() == copy.hashCode(),
                "a struct value is identical to itself only");
        expect(IllegalArgumentException.class,
                () -> m.getMember("EchoPoint").execute(m.getMember("InnerOf").execute(m.getMember("Nest"))), "*Inner to Point");

        check(m.getMember("Join").execute("-", "a", "b").asString().equals("a-b")
                && m.getMember("Join").execute("-").asString().isEmpty(), "a variadic after a fixed parameter");
        expect(IllegalArgumentException.class, () -> m.getMember("Join").execute(), "fewer than the fixed parameters");
        Value pair = m.getMember("Pair").execute();
        check(pair.hasArrayElements(), "a tuple is an array");
        expect(ArrayIndexOutOfBoundsException.class, () -> pair.getArrayElement(2), "past a tuple's end");

        Value odd = m.getMember("EchoUint64").execute(BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE));
        check(!odd.fitsInFloat() && !odd.fitsInDouble(), "2^63+1 in no floating type");
        expect(ClassCastException.class, odd::asByte, "asByte");
        expect(ClassCastException.class, odd::asShort, "asShort");
        expect(ClassCastException.class, odd::asInt, "asInt");
        expect(ClassCastException.class, odd::asLong, "asLong");
        expect(ClassCastException.class, odd::asFloat, "asFloat");
        expect(ClassCastException.class, odd::asDouble, "asDouble");
        expect(IllegalArgumentException.class,
                () -> m.getMember("EchoUint64").execute(BigInteger.ONE.shiftLeft(70).negate()), "a large negative to uint64");

        Value meta = first.getMetaObject();
        check(meta.isMetaObject() && meta.toString().equals("*main.Point") && meta.isMetaInstance(second)
                && !meta.isMetaInstance(1), () -> "meta-object: " + meta);
        PolyglotException thrown = expect(PolyglotException.class, () -> m.getMember("Boom").execute("x"), "panic");
        check(thrown.getGuestObject().hasMembers() && thrown.getGuestObject().getMember("nope") == null,
                "an exception's one member");
    }

    /** Releases a permit per line the program writes: how the host knows a call is where it blocks. */
    private static final class Lines extends ByteArrayOutputStream {
        final Semaphore lines = new Semaphore(0);

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            super.write(b, off, len);
            for (int i = off; i < off + len; i++) {
                if (b[i] == '\n') {
                    lines.release();
                }
            }
        }
    }

    private static <T> FutureTask<T> async(Callable<T> body) {
        FutureTask<T> task = new FutureTask<>(body);
        new Thread(task, "host caller").start();
        return task;
    }

    /** Concurrent host calls; cancellation and exits with calls in flight. */
    private static void concurrency(Random rnd) throws Exception {
        Lines out = new Lines();
        Context c = library(out, Map.of());
        Value m = c.eval(source).getMember("main");
        List<FutureTask<Boolean>> callers = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            long[] xs = rnd.longs(25, -1_000_000, 1_000_000).toArray();
            callers.add(async(() -> {
                for (long x : xs) {
                    check(m.getMember("Add").execute(x, 1).asLong() == x + 1 && m.getMember("Parks").execute().asInt() == 7,
                            () -> "concurrent calls with " + x);
                }
                return true;
            }));
        }
        for (FutureTask<Boolean> caller : callers) {
            caller.get();
        }
        FutureTask<PolyglotException> blocked = async(
                () -> expect(PolyglotException.class, () -> m.getMember("Block").execute(), "a call cancelled"));
        out.lines.acquire();
        c.close(true);
        check(blocked.get().isCancelled(), "close(true) cancels a call in flight");

        Lines exitOut = new Lines();
        Context exiting = library(exitOut, Map.of());
        Value m2 = exiting.eval(source).getMember("main");
        List<FutureTask<PolyglotException>> inFlight = new ArrayList<>();
        for (int t = 0; t < 3; t++) {
            inFlight.add(async(() -> expect(PolyglotException.class, () -> m2.getMember("Block").execute(), "in flight")));
        }
        exitOut.lines.acquire(3);
        exited(() -> m2.getMember("Exit").execute(4), 4, "os.Exit with calls in flight");
        for (FutureTask<PolyglotException> call : inFlight) {
            PolyglotException e = call.get();
            check(e.isExit() && e.getExitStatus() == 4, () -> "a call in flight at os.Exit: " + e);
        }
        exited(exiting::close, 4, "closing after os.Exit with calls in flight");

        ByteArrayOutputStream crashErr = new ByteArrayOutputStream();
        Context crashing = library(crashErr, Map.of());
        Value m3 = crashing.eval(source).getMember("main");
        exited(() -> m3.getMember("Crash").execute(), 2, "a panic on another goroutine");
        check(crashErr.toString(StandardCharsets.UTF_8).startsWith("panic: in a goroutine"), () -> "crash: " + crashErr);
        exited(crashing::close, 2, "closing after a crash");
    }

    /** Panics and Goexit: guest exceptions, and the context stays usable. */
    private static void exceptions(Value m) {
        PolyglotException boom = expect(PolyglotException.class, () -> m.getMember("Boom").execute("x"), "panic");
        check(boom.isGuestException() && !boom.isExit() && boom.getMessage().equals("panic: x")
                && boom.getGuestObject().getMember("value").asString().equals("x"), () -> "panic: " + boom);
        PolyglotException err = expect(PolyglotException.class, () -> m.getMember("BoomError").execute(), "panic(error)");
        check(err.getMessage().equals("panic: bad thing"), () -> "panic(error): " + err.getMessage());
        PolyglotException goexit = expect(PolyglotException.class, () -> m.getMember("Goexit").execute(), "Goexit");
        check(goexit.isGuestException() && goexit.getMessage().contains("Goexit")
                && goexit.getGuestObject().getMember("value").isNull(), () -> "Goexit: " + goexit);
        for (Map.Entry<String, String> p : Map.of("NamesAt", "index out of range [9] with length 2",
                "NilDeref", "invalid memory address or nil pointer dereference", "Quotient", "integer divide by zero",
                "NilMapWrite", "assignment to entry in nil map", "CloseTwice", "close of closed channel",
                "Assert", "interface conversion: interface {} is int, not string",
                "PanicNil", "panic called with nil argument").entrySet()) {
            Value f = m.getMember(p.getKey());
            PolyglotException e = expect(PolyglotException.class,
                    () -> f.execute(switch (p.getKey()) {
                        case "NamesAt" -> new Object[] {9};
                        case "Assert" -> new Object[] {1};
                        case "Quotient" -> new Object[] {0};
                        default -> new Object[0];
                    }), p.getKey());
            check(e.isGuestException() && !e.isExit() && (e.getMessage().startsWith("panic: runtime error: " + p.getValue())
                    || e.getMessage().startsWith("panic: " + p.getValue())), () -> p.getKey() + ": " + e.getMessage());
            Value value = e.getGuestObject().getMember("value");
            check(!value.isNull() && value.getMetaObject().getMetaQualifiedName().length() > 0,
                    () -> p.getKey() + " value: " + value);
        }
        Map<String, String> failing = Map.of("PanicBad", "panic while printing panic value: ", "PanicQuit",
                "panic while printing panic value: runtime.Goexit called", "ReturnBad", "panic: inside Error");
        for (Map.Entry<String, String> p : failing.entrySet()) {
            PolyglotException e = expect(PolyglotException.class, () -> m.getMember(p.getKey()).execute(), p.getKey());
            check(e.isGuestException() && !e.isExit() && e.getMessage().startsWith(p.getValue()),
                    () -> p.getKey() + ": " + e.getMessage());
        }
        String nil = "runtime error: invalid memory address or nil pointer dereference";
        PolyglotException recovered = expect(PolyglotException.class, () -> m.getMember("Recovered").execute(), "Recovered");
        check(recovered.getMessage().startsWith(nil), () -> "a runtime error as a result: " + recovered.getMessage());
        Value runtimeError = recovered.getGuestObject().getMember("value");
        PolyglotException back = expect(PolyglotException.class, () -> m.getMember("EchoError").execute(runtimeError),
                "a runtime error handed back");
        check(back.getMessage().startsWith(nil) && !runtimeError.hasMembers(), () -> "handed back: " + back.getMessage());
        PolyglotException point = expect(PolyglotException.class, () -> m.getMember("PanicPoint").execute(), "panic(struct)");
        check(point.getMessage().startsWith("panic: ") && point.getGuestObject().getMember("value").getMember("X").asInt() == 3
                && point.getGuestObject().getMemberKeys().equals(Set.of("value"))
                && point.getGuestObject().toString().equals(point.getMessage()), () -> "panic(struct): " + point);
        check(m.getMember("Add").execute(1, 1).asInt() == 2, "the context is usable after a panic");
    }
}
