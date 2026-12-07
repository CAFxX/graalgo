package graalgo.go.runtime;

import graalgo.go.types.GoType;
import graalgo.go.types.RandomTypes;
import graalgo.go.values.Flat;
import graalgo.go.values.Ptr;
import graalgo.go.values.View;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * verifies: GG-0075 (the pointer model's conversions agree with the generic path through plans)
 *
 * <p>{@link PtrConv} plans stand in for {@link Unsafe#convert}/{@link Unsafe#convertSliced} in
 * compiled code. The generic path is the oracle: a conversion node is simulated (plans recorded
 * on a miss, at most as many as the node keeps, tried in order) over random layouts, pointees and
 * operands, and every answer of a plan must be the generic answer, and a plan must decline
 * exactly where the generic path raises its fatal error (a miss: the node then takes the generic
 * path). Also {@code Unsafe.add}, whose in-range answers take no boundary, against its definition.
 */
public final class PtrConvTest {
    private static final int PLANS = 8;

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    /** The generic answer, or null when it raises the checkptr fatal error (here: the lookup of the process that follows it, there being no context). */
    private static Object generic(Object p, GoType u, boolean sliced) {
        try {
            return sliced ? Unsafe.convertSliced(null, p, u) : Unsafe.convert(null, p, u);
        } catch (AssertionError | NullPointerException e) {
            // Panics.fatal looks the process up through the node, and no context is entered here:
            // an AssertionError under the test launcher, a null context under the Runner.
            String m = e.getMessage();
            if (m != null && (m.startsWith("No polyglot context is entered") || m.contains("GoContext.process()"))) {
                return null;
            }
            throw e;
        }
    }

    /** What {@code Unsafes.ToPtr} does, over the plans of one site. */
    private static final class Site {
        final GoType u;
        final boolean sliced;
        final List<PtrConv> plans = new ArrayList<>();
        int hits;
        int identity;
        int built;
        int fatal;
        /** Plan answers for interior pointers into a backing store. */
        int interiorHits;

        Site(GoType u, boolean sliced) {
            this.u = u;
            this.sliced = sliced;
        }

        Object convert(Object p, long seed) {
            Object want = generic(p, u, sliced);
            if (PtrConv.isIdentity(p, u)) {
                check(want == p, "seed " + seed + ": the identity rule answers where the generic path does not: " + p);
                identity++;
            }
            for (PtrConv c : plans) {
                Object r = c.apply(p);
                if (r != PtrConv.MISS) {
                    check(want != null, "seed " + seed + ": a plan answers where the generic path raises: " + p);
                    check(PtrConv.identical(r, want), "seed " + seed + ": plan answer differs from the generic one for " + p);
                    hits++;
                    interiorHits += p instanceof Ptr q && q.obj().type.kind == GoType.BACKING ? 1 : 0;
                    return r;
                }
            }
            if (want == null) {
                fatal++;
                return null;
            }
            if (plans.size() < PLANS) {
                PtrConv c = PtrConv.build(p, want, u, sliced);
                if (c != null) {
                    plans.add(c);
                    built++;
                }
            }
            return want;
        }
    }

    private static List<Object> operands(RandomTypes rt, Flat obj, int count) {
        Random rnd = rt.rnd;
        GoType lt = obj.type;
        boolean backing = lt.kind == GoType.BACKING;
        long ext = Unsafe.extent(obj);
        long es = backing ? lt.elem.gcSize() : 0;
        int leaves = backing ? 0 : lt.nLeaves();
        List<Object> ps = new ArrayList<>();
        ps.add(obj);
        for (int i = 0; i < count; i++) {
            long off;
            switch (rnd.nextInt(4)) {
                case 0 -> off = rnd.nextLong(-2, ext + 4);
                case 1 -> off = backing ? rnd.nextLong(0, 4) * es + rnd.nextLong(0, es) : rnd.nextLong(0, ext + 1);
                case 2 -> off = !backing && leaves > 0 ? lt.gcOffOfLeaf(rnd.nextInt(leaves + 1)) : rnd.nextLong(0, ext + 1);
                default -> off = rnd.nextLong(0, ext + 1);
            }
            ps.add(new View(obj, off));
            if (!backing && leaves > 0 && rnd.nextBoolean()) {
                GoType.Leaf l = lt.leafAt(lt.gcOffOfLeaf(rnd.nextInt(leaves)));
                ps.add(Ptr.make(obj, l.prim, l.ref, l.byt));
            }
        }
        if (backing && lt.elem.nLeaves() > 0) {
            // &s[i] and pointers to its members: any element up to the end, any leaf of it.
            int count_ = (int) (ext / es);
            for (int i = 0; i < count; i++) {
                ps.add(interior(obj, rnd.nextInt(count_ + 1), rnd.nextInt(lt.elem.nLeaves())));
            }
        }
        return ps;
    }

    /** The pointer to leaf {@code j} of element {@code i} of a backing store. */
    private static Object interior(Flat store, int i, int j) {
        GoType elem = store.type.elem;
        GoType.Leaf l = elem.leafAt(elem.gcOffOfLeaf(j));
        return Ptr.make(store, i * elem.nPrim() + l.prim, i * elem.nRef() + l.ref, i * elem.nByte() + l.byt);
    }

    /** The type of a random first member of {@code t}, at any depth (possibly {@code t} itself). */
    private static GoType firstMember(RandomTypes rt, GoType t) {
        GoType u = t.u();
        while (rt.rnd.nextInt(3) != 0) {
            if (u.kind == GoType.STRUCT && u.fields.length > 0) {
                u = u.fields[0].type.u();
            } else if (u.kind == GoType.ARRAY && u.len > 0) {
                u = u.elem.u();
            } else {
                break;
            }
        }
        return u;
    }

    private static void run(long seed, int sites) {
        RandomTypes rt = new RandomTypes(seed);
        int hits = 0;
        int identity = 0;
        int built = 0;
        int fatal = 0;
        int views = 0;
        int interior = 0;
        for (int s = 0; s < sites; s++) {
            GoType lt = rt.type(3);
            boolean backing = rt.rnd.nextInt(3) == 0 && lt.gcSize() > 0;
            Flat obj = backing ? RandomTypes.backing(lt, 1 + rt.rnd.nextInt(6)) : lt.zeroFlat();
            // Pointees: a random type, a type of the referent itself (the identity case), or an
            // array that may overrun it (what a sliced conversion allows).
            GoType u = switch (rt.rnd.nextInt(5)) {
                case 0 -> lt;
                case 1 -> rt.table.array(1 + rt.rnd.nextInt(40), rt.leaf());
                case 2 -> firstMember(rt, lt);
                default -> rt.type(2);
            };
            boolean sliced = rt.rnd.nextBoolean();
            Site site = new Site(u, sliced);
            // Other objects of the same layout: another extent, as a plan for a backing store sees.
            List<Flat> objs = new ArrayList<>(List.of(obj));
            if (backing) {
                objs.add(RandomTypes.backing(lt, 1 + rt.rnd.nextInt(6)));
                objs.add(RandomTypes.backing(lt, 40));
            }
            for (int rep = 0; rep < 3; rep++) {
                for (Flat o : objs) {
                    for (Object p : operands(rt, o, 25)) {
                        site.convert(p, seed);
                        views += p instanceof View ? 1 : 0;
                    }
                }
            }
            hits += site.hits;
            identity += site.identity;
            built += site.built;
            fatal += site.fatal;
            interior += site.interiorHits;
        }
        check(hits > 1000 && built > 100 && fatal > 100 && views > 1000 && identity > 100 && interior > 1000,
                "seed " + seed + ": the property exercises plans (hits " + hits + ", interior " + interior + ", identity " + identity + ", built " + built
                        + ", fatal " + fatal + ")");
    }

    public void testPlansAgreeWithTheGenericPath() {
        run(RandomTypes.seed(), 400);
    }

    /**
     * A plan for a slice's backing store keeps the extent live: the same layout with fewer
     * elements is where the generic path raises (the stale identity of a cache keyed on the
     * layout alone would answer).
     */
    public void testBackingExtentIsNotCached() {
        RandomTypes rt = new RandomTypes(RandomTypes.seed());
        GoType elem = rt.table.basic(GoType.INT64);
        GoType four = rt.table.array(4, elem);
        Flat big = RandomTypes.backing(elem, 8);
        Flat small = RandomTypes.backing(elem, 2);
        Object want = generic(big, four, false);
        check(want == big, "the first four elements of eight are the same pointer");
        PtrConv plan = PtrConv.build(big, want, four, false);
        check(plan != null && plan.apply(big) == big, "a plan answers for the long store");
        check(generic(small, four, false) == null, "four elements do not fit in two");
        check(plan.apply(small) == PtrConv.MISS, "the plan declines where the generic path raises");
        check(plan.apply(new View(big, 8)) == PtrConv.MISS || generic(new View(big, 8), four, false) != null,
                "a view of the same store is answered or declined consistently");
    }

    /** {@code unsafe.Add} inside the referent: the pointer {@code pointer(obj, off+delta)}, and at the end of it. */
    public void testAddInsideTheReferent() {
        RandomTypes rt = new RandomTypes(RandomTypes.seed());
        int checked = 0;
        for (int i = 0; i < 300; i++) {
            GoType lt = rt.type(3);
            boolean backing = rt.rnd.nextInt(3) == 0 && lt.gcSize() > 0;
            Flat obj = backing ? RandomTypes.backing(lt, 1 + rt.rnd.nextInt(5)) : lt.zeroFlat();
            long ext = Unsafe.extent(obj);
            for (int j = 0; j < 20; j++) {
                long off = rt.rnd.nextLong(0, ext + 1);
                Object p = Unsafe.pointer(obj, off);
                long delta = rt.rnd.nextLong(-off, ext - off + 1);
                Object got = Unsafe.add(null, p, delta);
                Object want = Unsafe.pointer(obj, off + delta);
                check(PtrConv.identical(got, want), "Add(" + off + ", " + delta + ") in " + lt.key);
                checked++;
            }
        }
        check(checked == 6000, "every case ran");
    }

    /**
     * A site keeps at most {@code PLANS} plans, one per key, in the order it met them; beyond
     * that every operand takes the generic path and the answers stay the generic ones.
     */
    public void testSiteKeepsABoundedNumberOfPlans() {
        RandomTypes rt = new RandomTypes(RandomTypes.seed());
        GoType int64 = rt.table.basic(GoType.INT64);
        // [1]int64 is no first member of these types (the identity rule does not apply: plans do).
        PtrConvCache cache = new PtrConvCache(rt.table.array(1, int64), false);
        List<Flat> objs = new ArrayList<>();
        for (int i = 0; i < 3 * PtrConvCache.PLANS; i++) {
            // One layout type per object: struct { int64; [i]int8 }, whose start is an int64.
            GoType t = rt.table.struct(new GoType.Field[] {new GoType.Field("A", "", int64, false, ""),
                new GoType.Field("B", "", rt.table.array(i, rt.table.basic(GoType.INT8)), false, "")});
            objs.add(t.zeroFlat());
        }
        for (int round = 0; round < 3; round++) {
            for (Flat o : objs) {
                check(cache.convert(null, o) == o, "the start of an object whose first leaf is an int64 converts to itself, as a [1]int64");
            }
            check(cache.planCount() == PtrConvCache.PLANS, "plans stop at the limit: " + cache.planCount());
        }
        Object word = "a word that is no pointer";
        check(cache.convert(null, null) == null && cache.convert(null, word) == word, "nil and non-pointer words convert to themselves");
    }

    /**
     * BUG-0290: a site is shared by every goroutine that runs its code, and in thread mode they
     * run concurrently, so recording a plan is a concurrent update: lost plans (two threads grow
     * the same snapshot) and, when the field changed between the two reads of one update, an
     * ArrayIndexOutOfBoundsException (sync.Pool's first uses at {@code carrier_migration.go}
     * under the coverage agent). Threads released together convert the same objects, each
     * starting at another one, on a fresh site per round; whatever the interleaving, no thread
     * fails, every answer is the generic one and the site keeps exactly one plan per key.
     */
    public void testConcurrentRecordingKeepsOnePlanPerKey() throws Exception {
        final int threads = 8;
        final int keys = PtrConvCache.PLANS - 2;
        final int rounds = 400;
        RandomTypes rt = new RandomTypes(RandomTypes.seed());
        GoType int64 = rt.table.basic(GoType.INT64);
        GoType pointee = rt.table.array(1, int64);
        List<Flat> objs = new ArrayList<>();
        for (int i = 0; i < keys; i++) {
            GoType t = rt.table.struct(new GoType.Field[] {new GoType.Field("A", "", int64, false, ""),
                new GoType.Field("B", "", rt.table.array(i, rt.table.basic(GoType.INT8)), false, "")});
            objs.add(t.zeroFlat());
        }
        java.util.concurrent.CyclicBarrier go = new java.util.concurrent.CyclicBarrier(threads + 1);
        java.util.concurrent.atomic.AtomicReference<PtrConvCache> site = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int first = t;
            Thread w = new Thread(() -> {
                try {
                    while (true) {
                        go.await();
                        PtrConvCache cache = site.get();
                        if (cache == null) {
                            return;
                        }
                        // A failure must not leave the barrier: the others would wait forever.
                        try {
                            for (int i = 0; i < keys; i++) {
                                Flat o = objs.get((first + i) % keys);
                                check(cache.convert(null, o) == o, "an object whose first leaf is an int64 converts to itself");
                            }
                        } catch (Throwable e) {
                            failure.compareAndSet(null, e);
                        }
                        go.await();
                    }
                } catch (InterruptedException | java.util.concurrent.BrokenBarrierException e) {
                    failure.compareAndSet(null, e);
                }
            });
            w.setDaemon(true);
            w.start();
            workers.add(w);
        }
        for (int r = 0; r < rounds && failure.get() == null; r++) {
            site.set(new PtrConvCache(pointee, false));
            go.await();
            go.await();
            if (site.get().planCount() != keys) {
                failure.compareAndSet(null, new AssertionError(
                        "one plan per key: " + site.get().planCount() + " of " + keys + " (round " + r + ")"));
            }
        }
        site.set(null); // releases the workers
        go.await();
        for (Thread w : workers) {
            w.join();
        }
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    /** A site remembers the type of its last identity conversion; a backing store is never one. */
    public void testIdentityMemoIsExactAndNeverCoversBackingStores() {
        RandomTypes rt = new RandomTypes(RandomTypes.seed());
        GoType int64 = rt.table.basic(GoType.INT64);
        GoType holder = rt.table.struct(new GoType.Field[] {new GoType.Field("A", "", int64, false, ""),
            new GoType.Field("B", "", int64, false, "")});
        PtrConvCache cache = new PtrConvCache(int64, false);
        // An object without a layout type has the memo's initial value, null: it is no hit, and
        // the generic path rejects it.
        Flat untyped = new Flat(null, new long[1], Flat.NO_REFS, Flat.NO_BYTES);
        try {
            Object got = cache.convert(null, untyped);
            check(false, "an object without a layout converted: " + got);
        } catch (IllegalStateException e) {
            check(e.getMessage().contains("without a layout"), e.getMessage());
        }
        Flat h = holder.zeroFlat();
        Flat other = holder.zeroFlat();
        for (int i = 0; i < 3; i++) {
            check(cache.convert(null, h) == h && cache.convert(null, other) == other, "a struct that starts with an int64 is one");
        }
        check(cache.planCount() == 0, "the identity rule needs no plan: " + cache.planCount());
        Flat bytes = RandomTypes.backing(rt.table.basic(GoType.INT8), 16);
        Object want = Unsafe.convert(null, bytes, int64);
        Object got = cache.convert(null, bytes);
        check(PtrConv.identical(got, want) && want != bytes, "a backing store of bytes is no int64: " + got);
    }

    /**
     * {@code (*[2]int64)(unsafe.Pointer(&s[i]))}: one plan for every element past the first,
     * whose last one straddles the store.
     */
    public void testInteriorPointersIntoABackingStoreShareAPlan() {
        RandomTypes rt = new RandomTypes(RandomTypes.seed());
        GoType int64 = rt.table.basic(GoType.INT64);
        PtrConvCache cache = new PtrConvCache(rt.table.array(2, int64), false);
        Flat store = RandomTypes.backing(int64, 64);
        for (int e = 1; e < 63; e++) {
            Object p = Ptr.make(store, e, 0, 0);
            check(cache.convert(null, p) == p, "two int64s from element " + e + " are the same pointer");
        }
        check(cache.planCount() == 1, "one plan for every element: " + cache.planCount());
        check(generic(Ptr.make(store, 63, 0, 0), rt.table.array(2, int64), false) == null, "the last element has no second one");
        PtrConv plan = PtrConv.build(Ptr.make(store, 1, 0, 0), Ptr.make(store, 1, 0, 0), rt.table.array(2, int64), false);
        check(plan.apply(Ptr.make(store, 63, 0, 0)) == PtrConv.MISS, "the plan declines where the generic path raises");
    }

    /** Operands no plan covers (a store of zero-size elements) never stop a site from planning others. */
    public void testOperandsWithoutAPlanDoNotStopRecording() {
        RandomTypes rt = new RandomTypes(RandomTypes.seed());
        GoType int8 = rt.table.basic(GoType.INT8);
        PtrConvCache cache = new PtrConvCache(int8, false);
        Flat empty = RandomTypes.backing(rt.table.struct(new GoType.Field[0]), 4);
        for (int i = 0; i < 100; i++) {
            Object got = cache.convert(null, empty);
            check(PtrConv.identical(got, new View(empty, 0)), "a byte at the end of a zero-size store is a view: " + got);
        }
        check(cache.planCount() == 0, "no plan for a zero-size element");
        Flat bytes = RandomTypes.backing(int8, 4);
        check(cache.convert(null, bytes) == bytes && cache.planCount() == 1, "a later key is still planned: " + cache.planCount());
    }
}
