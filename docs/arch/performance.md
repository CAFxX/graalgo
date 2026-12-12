# Peak performance: benchmarks, method, gap analysis

Status: living document of the performance lane (first written 2026-11-20,
lane `perf-peak`). It is the falsifying-benchmark record SPEC §2.6 asks for
(GG-0007): every "beyond gc" claim in the docs must name a benchmark here and
beat gc **with PGO** on it, or it is struck. Linked from
[RECOVERY.md](RECOVERY.md) (WP-POLLCOST, WP-PERF).
The goal these numbers serve — long-running programs faster than gc, with
its thresholds, workload tiers and benchmark portfolio — is
[north-star.md](north-star.md); its realistic programs are §8 below.

## 1. The suite

[test/bench/suite/](../../test/bench/suite/) — 29 `package main` programs,
one directory each, on one harness ([suite/h](../../test/bench/suite/h/h.go)):
the clock is `runtime.nanotime` by `//go:linkname` and output is `println`,
so the programs need nothing graalgo cannot run yet. Each program runs
its workload for at least 4 s of rounds (at most 2,000; `--min-total S`
links a longer minimum into the harness, for long-running steady state) and prints one
`ROUND` line per round, the `RESULT` (identical every round, or the harness
panics) and the best round.

| Area | Benchmarks |
|---|---|
| calls, recursion | `fib`, `closures`, `spectralnorm` |
| integer / float loops | `loop`, `floatloop`, `mandelbrot`, `fannkuch` |
| slices and arrays | `slicesum`, `sliceappend`, `matmul` (`[][]float64`), `arraymat` (`[N][N]int` values) |
| structs and methods | `structs` (value/pointer receivers, `&s[i]`), `nbody` |
| interface dispatch | `ifacemono`, `ifacepoly` (3 types), `ifacemega` (8 types: a full inline cache since §8.11), `ifacemega16` (16 types: megamorphic), `ifacesplit` (one helper, 5 callers × 5 types: splitting) |
| maps | `mapint`, `mapstr` |
| strings and bytes | `strbuild`, `striter`, `strconv`, `bytesops`, `sort` |
| scheduler | `chanpingpong`, `workerpool`, `mutex` |
| allocation | `bintrees` |

[suite.sh](../../test/bench/suite.sh) / [suite.py](../../test/bench/suite.py)
(`make bench-suite BENCH_ARGS=...`) build every program three ways — gc, gc
with PGO (`--pgo`: a `benchpgo`-tagged build writes a CPU profile of a whole
run, then `go build -pgo=`), and graalgo (`go build -toolexec graalgo-tool`,
the node package `graalgo.go.*`) — run them interleaved `--reps` times,
fail on any RESULT that differs from gc's, and report:

- **best** — the best round; **steady median** — the median of the last
  half of the rounds (both: median over reps);
- the graalgo **warmup curve** (first ten rounds), **time to peak**
  (cumulative round time until the first round within 1.10× of the steady
  median) and **process wall time** (JVM start-up and compilation included);
- `--trace`: compilations, failures, deoptimizations and invalidations from
  `engine.TraceCompilation`; `--json FILE` for tracking.

## 2. Method

- Host: shared 16-core x86-64 (WSL2), other lanes' JVMs running. Every
  table states the load average. graalgo legs run under `nice -n 19` with
  `-Xmx2g -XX:ActiveProcessorCount=4` (the lane rules) — gc gets the whole
  machine, so scheduler and GC numbers are conservative for graalgo.
- Before/after claims are **interleaved A/B runs** (two worktrees built from
  the two commits, A and B alternating, ≥ 3 reps, medians of best rounds),
  never a run against a remembered number.
- gc's numbers are stable to ~2 % run to run; graalgo's steady medians move
  10–40 % with host load (compilation threads compete), best rounds less.
  Ratios below 1.2× are within the noise.

## 3. What landed (2026-11-19/20)

Interleaved A/B, medians of best rounds (ms):

| Change | Benchmark | before | after | gc |
|---|---|---:|---:|---:|
| WP-POLLCOST: the poll is one load of a shared poll epoch (ticker ≤ 1 ms) | `loop` | 14.81 | 6.11 | 4.51 |
| | `slicesum` | 11.88 | 6.52 | 1.52 |
| | `fib` | 4.98 | 3.29 | 2.24 |
| Drainer spins 50 µs before blocking | `chanpingpong` | 187.6 | 19.0 | 0.31 |
| | `workerpool` | 5.70 | 0.81 | 0.50 |
| `math.sqrt`, `math/bits` as gc intrinsifies them | `nbody` | 259.2 | 12.4 | 4.8 |
| Boundary-free id-indexed itab cache | `ifacemega` | 4.26 | 3.47 | 0.33 |
| Fixed-size struct copies (scalar-replaceable) | `structs` | 3.34 | 1.98 | 0.24 |
| | `closures` | 3.18 | 2.21 | 0.73 |
| Value-receiver copy with constant counts at interface call sites | `ifacemono` | 1.84 | 0.82 | 0.27 |
| | `ifacepoly` | 1.50 | 0.75 | 0.38 |
| WP-SCHED direct handoff (gc runnext) + bounded handoff spin (§3.1) | `chanpingpong` | 10.54 | 1.13 | 0.31 |
| | `workerpool` | 0.80 | 0.81 | 0.50 |
| | `mutex` | 0.74 | 0.76 | 0.60 |

**WP-POLLCOST design.** The poll's fast path was a thread-slot read, a
volatile `exitEpoch` read, a countdown decrement **and store**, and two
compares. Neither RECOVERY prototype was needed: the fast path is now one
volatile load of `SchedulerCore.pollEpoch` compared with the epoch the
thread saw at its last full poll (in `GoThreadSlot`), with no store. A
daemon `graalgo-poll-ticker` bumps the epoch every quarter of the smallest
quantum (clamped 50 µs–1 ms); process exit bumps it too, so the exit freeze
still happens at the next poll. Quantum expiry is noticed at most one tick
late. The seeded gate
[preempt_spin.go](../../test/m1r/programs/preempt_spin.go) times out when the
back-edge poll is removed. Remaining cost on `loop`: the poll keeps a call
(the full poll) inside the loop, which blocks loop-invariant motion of
non-final loads and vectorization — P-B measured a poll-free `loop` at
1.0 ms. Closing that needs the poll out of counted inner loops with a
provable trip bound (strip-mining: poll once per 2^k iterations of an
inner counted loop) — done by lane perf-calls, §3.1.

### 3.1 Lane perf-calls (2026-11-20): loop shape, call overhead, splitting

Two interleaved A/B rounds over the whole suite (3 reps each, medians of
best rounds, ms; load 11–16). Round 1: 77f31b62 → strip-mining. Round 2:
strip-mining → leaf entry polls + splitting + bytealg kernels.

| Change | Benchmark | before | after | gc |
|---|---|---:|---:|---:|
| Strip-mined polls in counted loops | `loop` | 6.66 | 0.85 | 4.83 |
| | `slicesum` | 6.64 | 1.96 | 1.53 |
| | `matmul` | 1.46 | 0.62 | 0.39 |
| | `arraymat` | 1.34 | 0.66 | 0.77 |
| | `sliceappend` | 2.75 | 2.03 | 1.75 |
| No entry poll in call-free functions | `closures` | 2.17 | 0.90 | 0.73 |
| | `ifacemono` | 0.67 | 0.31 | 0.27 |
| | `ifacepoly` | 0.58 | 0.34 | 0.38 |
| | `spectralnorm` | 1.87 | 1.22 | 1.19 |
| | `structs` | 2.00 | 1.66 | 0.24 |
| Splitting (`cloneUninitialized` by GIR re-decode) | `ifacesplit` (new) | 0.64 | 0.06 | 0.05 |
| Word-at-a-time `IndexByte`/`Count`/`Index` | `bytesops` | 6.76 | 5.38 | 2.12 |
| Interface calls share the data word with read-only value receivers | `ifacemega` | 3.30 | 2.31 | 0.33 |

Geomean graalgo/gc over the suite: 2.27 → 1.85 (round 1), 1.96 → 1.58
(round 2; the two rounds' "before" columns differ by host load).
The receiver change has its own A/B (interface benchmarks only, load 11).

**Strip-mining.** A counted loop — `for …; i < X; i++` over a signed integer
the body never assigns, X built from constants, unassigned locals and `len`
of unassigned slice/string/array locals; range over a slice, array or signed
int — runs in compiled code as strips of at most 1024 iterations (at most
2^15 node executions) of an inner loop tested only at its head, then polls
once ([Ctl.java](../../internal/backend/truffle/src/main/java/graalgo/go/nodes/Ctl.java)
`Repeat.strip`). The inner loop has no call and no volatile load, so Graal
hoists guards and vectorizes it: `loop` is now 5.7× faster than gc. The
interpreter keeps the per-iteration poll (OSR counts stay exact).
[preempt_spin.go](../../test/m1r/programs/preempt_spin.go) has counted-loop
spinners and times out with the strip's poll removed.

**Leaf entry polls.** A function whose body contains no call skips its entry
poll; loops poll themselves and every recursion cycle passes a calling
function's entry. The win is mostly closures and interface methods inlined
into hot loops, where the inlined entry poll was the loop's only memory
barrier.

**Splitting.** `ifacesplit` is SPEC §2.6.1's helper case: one function
ranges over `[]Shape` and calls `Area`, five callers pass slices of five
types. Without splitting the helper's call site is megamorphic (0.63 ms with
`-Dpolyglot.engine.Splitting=false`); with it `engine.TraceSplitting` shows
one copy of `total` per caller and each inlines its one `Area` (0.06 ms, at
gc). `sort` does not move: its helpers are reached through one call site
each.

**Negative results** (measured, not landed):

- An inner strip loop tested at its *end* (`do … while`): 2–3× slower than
  the per-iteration poll it replaced on `slicesum`/`matmul` — Graal treats
  only head-tested loops as counted. Two Truffle `LoopNode`s nested (strip
  loop as its own `LoopNode`): slower still. An int countdown instead of the
  `long` index as the strip's induction variable: no change.
- Polling when `idx & (strip-1) == 0` inside the single loop: the slow-path
  call stays in the loop body; `slicesum` 4.0, `matmul` 1.04 ms — barely
  better than polling every iteration.
- Strip-mining only innermost loops: no difference.
- `matmul` stays 1.5× gc: a poll-free build (no back-edge poll at all) runs
  it in 0.21 ms (vectorized), the strip-mined one in 0.58 ms; the Java inner
  loop inside the `LoopNode` body is optimized less well than a `LoopNode`
  loop. Not understood yet (needs an IGV look at the vectorizer's decision).
- Truffle's recursive inlining depth (`compiler.InliningRecursionDepth`,
  default 2): 4 takes `fib` 3.27 → 2.70 ms and `bintrees` −10 %, 6 takes
  `fib` to 2.24 (gc; gc+PGO 1.20) — but `bintrees`' `main.work` then
  compiles in 1.2–1.4 s instead of 0.16 s with 5–7× the code size, and
  `sort`/`fannkuch` do not move. Not adopted; a per-function policy (deeper
  only for small self-recursive bodies) would be the way to take `fib`.
- Megamorphic interface calls: with the receiver copy gone, what remains of
  `ifacemega` (7× gc) is the `IndirectCallNode` with its argument array and
  the itab load; not attacked here.

### 3.1 Direct handoff (WP-SCHED, [ADR-0016](../dev/adr/ADR-0016-direct-handoff.md))

*Historical (2026-11-20): the drainer and its tokens described here were
replaced on 2026-12-06 by processors with local run queues (§8.5,
[ADR-0024](../dev/adr/ADR-0024-processor-run-queues.md)).*

Every park/unpark used to be two tokens through the drainer thread plus a
virtual-thread unpark issued from that platform thread (an external
submission to the carrier pool and, usually, a carrier wake-up). Now a
goroutine's wake of another is deferred as its `runnext`; when the waker
parks within 20 µs it hands the woken goroutine its in-flight slot and
quantum directly (one HANDOFF token books it; the waker sets the target's
handoff flag and unparks it from its own virtual thread), and then spins up
to 5 µs for the answer before unmounting — only while the drainer saw idle
slots, never more spinners than idle slots. Measured with the A/B switch
`-Dgraalgo.sched.handoff=false` on one build (A = off, B = on, alternating,
3 reps, load 13–15): `chanpingpong` best 10.5/9.3/22.0 → 1.24/1.02/1.13 ms,
steady median 54.6/35.2/54.3 → 2.04/1.97/1.92 ms; `workerpool` and `mutex`
unchanged (within noise). The handoff alone (no spin) gave 6.7/5.1/3.6 ms:
the rest is the virtual-thread unmount/remount the spin avoids. A ping-pong
pair at GOMAXPROCS 1 still yields the slot at the quantum (a handoff inherits
the quantum deadline): a co-scheduled spinner got 0.47 of the CPU
(`WakeupRaceStressTest.testHandoffPairDoesNotStarveSpinner` guards that it
gets its turns). Remaining gap
(3.6× gc): the Loom unpark/park of the partner on every hop when the spin
misses, and the per-hop token through the drainer that keeps its books.

## 4. Current standing vs gc

### 4.1 Whole suite

Re-measured 2026-12-06 (lane perf-baseline, master `7a4e7ef9`):
`make bench-suite BENCH_ARGS="--reps 3 --pgo"`, ms, best round and steady
median (median of the last half of the rounds, median over 3 interleaved
reps). **The host was not quiet**: load average 6.4 at the start, 17 at the
end (a 3.75-core VM and other lanes' test runs; the load floor on this host is
~6), graalgo not niced (its own JVMs are part of the load), `-Xmx2g
-XX:ActiveProcessorCount=4`. Ratios move by ±25 % between runs of the same
tree (`workerpool` 1.4× in the 2026-11-20 run, 6–9× here: it is a scheduler
benchmark and ran last at load 17; `sliceappend`'s steady median is 0.4× while
its best round is 1.1×). `gc+PGO` profiles a whole run of the same program.

| Benchmark | gc | gc+PGO | graalgo best | graalgo steady | best/gc | steady/gc | steady/gc+PGO | time to peak (ms) | 2026-11-20 after/gc |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `arraymat` | 0.77 | 0.78 | 0.66 | 0.71 | 0.9× | 0.9× | 0.9× | 577 | 0.9× |
| `bintrees` | 28.10 | 26.31 | 17.66 | 19.86 | 0.6× | 0.7× | 0.7× | 361 | 0.5× |
| `bytesops` | 1.78 | 1.97 | 5.59 | 7.29 | 3.1× | 2.7× | 3.0× | 370 | 2.4× |
| `chanpingpong` | 0.31 | 0.28 | 1.11 | 2.04 | 3.6× | 4.5× | 4.9× | 160 | 3.0× |
| `closures` | 0.73 | 0.73 | 0.89 | 0.92 | 1.2× | 1.2× | 1.2× | 213 | 1.2× |
| `fannkuch` | 12.23 | 12.36 | 21.46 | 28.81 | 1.8× | 2.1× | 2.0× | 752 | 1.9× |
| `fib` | 2.23 | 1.18 | 3.72 | 4.13 | 1.7× | 1.7× | 3.1× | 208 | 1.5× |
| `floatloop` | 7.93 | 7.94 | 7.93 | 8.21 | 1.0× | 1.0× | 1.0× | 126 | 1.0× |
| `ifacemega` | 0.38 | 0.33 | 2.42 | 4.14 | 6.4× | 8.5× | 9.6× | 459 | 7.1× |
| `ifacemono` | 0.24 | 0.25 | 0.31 | 0.34 | 1.3× | 1.0× | 0.9× | 124 | 1.1× |
| `ifacepoly` | 0.33 | 0.33 | 0.35 | 0.39 | 1.1× | 1.1× | 1.1× | 118 | 0.8× |
| `ifacesplit` | 0.05 | 0.05 | 0.06 | 0.08 | 1.3× | 1.3× | 1.3× | 81 | 1.3× |
| `loop` | 4.52 | 4.33 | 0.86 | 1.00 | 0.2× | 0.1× | 0.2× | 211 | 0.2× |
| `mandelbrot` | 2.12 | 2.13 | 2.49 | 2.96 | 1.2× | 1.4× | 1.3× | 135 | 1.3× |
| `mapint` | 6.86 | 6.61 | 1.54 | 2.20 | 0.2× | 0.3× | 0.3× | 342 | 0.5× |
| `mapstr` | 0.86 | 0.86 | 0.77 | 1.20 | 0.9× | 0.8× | 0.8× | 268 | 1.5× |
| `matmul` | 0.39 | 0.50 | 0.61 | 0.94 | 1.6× | 1.6× | 1.5× | 274 | 1.5× |
| `mutex` | 0.60 | 0.57 | 0.79 | 1.55 | 1.3× | 1.3× | 1.8× | 570 | 1.3× |
| `nbody` | 4.78 | 4.00 | 10.92 | 17.22 | 2.3× | 3.2× | 3.4× | 658 | 2.2× |
| `sliceappend` | 1.68 | 1.77 | 1.85 | 2.38 | 1.1× | 0.4× | 0.4× | 320 | 1.0× |
| `slicesum` | 1.51 | 1.51 | 1.97 | 2.46 | 1.3× | 0.9× | 1.3× | 140 | 1.3× |
| `sort` | 7.80 | 7.82 | 14.11 | 18.08 | 1.8× | 1.9× | 1.8× | 1954 | 1.9× |
| `spectralnorm` | 1.19 | 1.20 | 1.22 | 1.67 | 1.0× | 1.3× | 1.3× | 179 | 1.0× |
| `strbuild` | 0.33 | 0.32 | 0.76 | 1.00 | 2.3× | 0.9× | 0.8× | 361 | 1.5× |
| `strconv` | 1.15 | 1.03 | 2.15 | 3.37 | 1.9× | 1.6× | 1.9× | 614 | 1.9× |
| `striter` | 1.34 | 1.22 | 5.30 | 6.85 | 3.9× | 2.8× | 3.5× | 596 | 3.9× |
| `structs` | 0.24 | 0.29 | 1.62 | 2.21 | 6.7× | 7.6× | 7.4× | 242 | 7.0× |
| `workerpool` | 0.50 | 0.45 | 3.12 | 7.32 | 6.2× | 8.6× | 10.5× | 236 | 1.4× |

Geometric mean graalgo/gc over the 28 programs: **1.51× on best rounds,
1.44× on steady medians** (1.56× against gc+PGO on both; median program
1.3×). The 2026-11-25 lanes measured 1.39–1.40× (suite geomean, §8.2, §8.3):
no change beyond the noise of this host. Ahead of gc and gc+PGO: `loop`
(0.1–0.2×, vectorized), `mapint` (0.2–0.3×), `bintrees` (0.6–0.7×),
`arraymat` (0.9×), `mapstr` (0.8–0.9×). At parity (≤ 1.3×): `floatloop`,
`ifacepoly`, `ifacemono`, `ifacesplit`, `closures`, `spectralnorm`,
`slicesum`, `sliceappend`, `mutex`. Behind by 2× or more: `structs` 7×,
`ifacemega` 6–8×, `workerpool` and `chanpingpong` 4–8× (scheduler), `nbody`
2–3×, `striter` 3–4×, `bytesops` 3×, `fannkuch` 2×, `sort` 2×, `strconv`
1.6–1.9×. Process wall time is 1–5 s; time to peak 0.1–2 s.

## 5. Gap analysis, ranked by expected leverage

Re-ranked 2026-12-06 (lane perf-baseline; evidence and file pointers in
§8.4): slowdown × the weight of the code shape in real Go programs. The
three below explain most of the realistic gap (4–6× on five of seven std
pipelines, 25× on goroutine churn) and the worst micro-benchmarks.

1. **Checked `unsafe.Pointer` conversions and the pointer model's
   accesses in `reflect`-heavy std code** (`jsonrt` 5.5×, `tmplrender`
   4.9×, `reqpipe` 4.3×, `deflate` 4.7× steady): 35–40 % of `jsonrt` and
   `tmplrender` samples (11–16 % of `reqpipe`) are `Unsafes.ToPtr`
   conversions and `Unsafe.load*/store*` accesses that leave compiled code
   through a `@TruffleBoundary` and walk `GoType` leaf tables
   (conversions addressed by §8.6; the accesses remain). `deflate`'s cost
   was elsewhere, byte loads gc combines: 2.9× since §8.12.
2. **Scheduler: one drainer thread, 4–5 boxed tokens per goroutine
   lifecycle** (`goroutines` 25–33×, spawn 6×; `chanpingpong` 4.5×;
   `workerpool` 6–9× under load). **Done 2026-12-06** (§8.5,
   [ADR-0024](../dev/adr/ADR-0024-processor-run-queues.md)): processors
   with local run queues; `goroutines` round ~1× gc, spawn ~2×,
   `chanpingpong` 2.3×, `workerpool` 0.6×.
3. **Heap allocation of value-semantics temporaries that escape analysis
   does not remove** (`structs` 7.6×, `nbody` 3.2×, `sort` 1.9×, `bytesops`
   2.7×: 47, 30, 10 and 23 MB allocated per round where gc allocates
   nothing): a `Ptr` for `p := &s[j]` inside a nested loop, and every struct
   value returned from a call (`Flat` + `long[]`, ~100 B).
4. **Calls that stay calls** (30 % of call-path samples at the top of the
   stack in `reqpipe`/`jsonrt`, but removing the entry poll and the stack
   bound recovers only ~9 % on `reqpipe`: the rest is the `Object[]`
   convention, argument-type checks and the call sequence itself; inlined
   callees no longer poll at entry since §8.13).
   `fib` 1.7× (3.2× gc+PGO's inlining), `ifacemega16` 5.9× (a megamorphic
   site: one indirect Truffle call, ~6–7 ns, and an argument array per
   call; §8.11). Up to 8 types a site's inline cache keeps them (§8.11:
   `ifacemega` 6× → 1.1×).
5. **Strings** (`striter` 1.9×, `bytesops` 2.2×, `strconv` 1.65× since §8.10;
   they were 4.9×, 3.3× and 1.75×).
6. **Warmup** (default 4 s window: 5.6× steady vs 3.3–3.8× in the 20 s
   window on the same programs; time to peak 1–4.7 s).
7. **Footprint** (1–2.7 GB RSS at `-Xmx2g` for programs gc runs in 18 MB).

Older items still open: value-struct layouts (the single-region idea of the
2026-11-20 analysis is now item 3's fix), recursion inlining policy (4),
strip-mined loop
vectorization parity (`matmul` 1.6×), splitting in real programs.

## 6. Where beating gc is plausible, and where it is not

Already ahead (steady state): `mapint` (~0.5×: the JVM's allocation and
`GoMap` beat gc's swiss table on this mix), `bintrees` (~0.7×: TLAB
allocation and a generational GC beat gc's non-moving collector on
allocation-heavy trees), `loop` (0.2× gc+PGO: Graal vectorizes the strip-mined inner loop, gc does not vectorize) and `arraymat` (0.8×). `loop` is the first SPEC §2.6-style win (a JIT optimization gc lacks) and beats gc+PGO on its named benchmark; the others are runtime-library effects, real but not the SPEC §2.6 thesis.

**Plausible** (no evidence yet — each needs its falsifying benchmark to beat
gc+PGO): long-running servers whose hot paths go through interfaces
(SPEC §2.6.1 — needs splitting, item 4, and a benchmark that is not a
micro-benchmark: an `io.Reader` pipeline, `sort.Interface`, `http.Handler`);
speculative devirtualization of func values passed to library helpers;
JIT-time bounds-check elimination with range profiles; value-based
specialization of hot constants; profile-guided layout. Truffle can do these
because profiles are always on; gc+PGO gets only inlining and devirtualizing
of hot calls from one recorded profile.

**Not plausible**: start-up and short runs (JVM start plus warmup: every
graalgo leg needs 0.1–1 s of rounds before its first compiled round, gc
none); tight scalar loops where gc's code is already near the hardware
(`floatloop` is at parity, nothing to win); the park/unpark hop, a
continuation freeze and thaw where gc switches stacks (`chanpingpong` 2.3×
after §8.5).

## 7. Waits for later milestones

- `fmt` and real programs (M1d onward): the suite avoids `fmt`/`os`; a
  realistic interface-heavy benchmark (SPEC §2.6.1's falsifier) needs them.
  First numbers with the real `fmt` (lane fmt-path, 2026-11-20, one run
  each, shared host, `-Xmx2g -XX:ActiveProcessorCount=4`): hello world
  through `fmt.Println` 0.82 s wall, 242 MB RSS (the `println` hello
  world 0.58 s, 189 MB; gc < 0.01 s, 2 MB) — the bundle carries `reflect`,
  `os`, `internal/poll` and `syscall` (4.9 MB) and their initializers run;
  200,000 `fmt.Println("line", i)` to a file 1.1 s, to a pipe 0.7 s (gc
  0.06 s and 0.17 s). Before the executor asked `poll(2)` for readiness
  and ran ready transfers inline, the same loop took 24 s: every `write`
  released the scheduler slot and crossed to a platform thread.
- Native-image / AOT modes (P-D, P-F): no numbers yet; GG-0050's
  "performant without the JIT" is open.
- PGO-guided inlining parity, escape analysis across non-inlined calls,
  vectorization (Graal community has little; the Oracle GraalVM compiler
  in the toolchain may do more — not yet measured).
- JVM flags: `-XX:+UseCompactObjectHeaders` and the GC choice (G1 default)
  are untested on the suite; `engine.Mode=throughput` likewise.

## 8. Realistic programs (north star)

[test/bench/realistic/](../../test/bench/realistic/), `make
bench-realistic` (the suite runner with `--dir`, gc at `GOMAXPROCS=4`,
peak RSS and CPU per leg). Full tables, the GC matrix, goroutine scaling
and the first compilation evidence: [north-star.md](north-star.md) §4.

### 8.1 Lane perf-pe (2026-11-23)

Before: master `d61f219b`; after: `wt/perf/pe`; both trees built side by
side and run interleaved (base, new, base, new …) on the shared host, load
average 17–33; graalgo `-Xmx2g -XX:ActiveProcessorCount=4` under `nice -n
19`, gc at `GOMAXPROCS=4`. Each ratio is against the gc leg of the same
interleaved pair. **Long-running** is `--min-total 20` (at least 20 s of
rounds per leg, `BENCH_MIN_TOTAL`), 2 reps; **default** is the runner's
4 s, 3 reps. Steady = median of the last half of the rounds.

| Program | long ×gc before | long ×gc after | default ×gc before | default ×gc after | time to peak after (long) | compile failures before → after |
|---|---:|---:|---:|---:|---:|---|
| `jsonrt` | 11.1× | **4.4×** | 25.1× | 13.3× | 10.2 s | 1 → 0 |
| `regexscan` | 90.6× | **4.5×** | 92.3× | 4.4× | 1.6 s | 1 → 0 |
| `textproc` | 15.2× | **1.6×** | 17.4× | 6.1× | 3.1 s | 0 → 0 |
| `tmplrender` | 20.6× | **4.5×** | 24.6× | 29.7× | 6.3 s | 1 → 0 |
| `reqpipe` | 22.0× | **4.0×** | 40.2× | 12.5× | 5.1 s | 2 → 0 |
| `deflate` | 15.6× | **4.5×** | 26.5× | 10.0× | 4.0 s | 3 → 0 |
| geomean (steady) | 21.8× | **3.7×** | 31.9× | 10.5× | | 8 → 0 |
| geomean (best round) | 22.6× | 4.5× | 39.2× | 9.8× | | |

The micro-benchmark suite (§1, 3 interleaved reps): geomean 1.41× → 1.39×
steady, 1.48× → 1.47× best — no change beyond noise (`strconv` and
`workerpool` move ±30 % between reps of either tree). `allocmix` and
`goroutines` were not rerun (no compile failure, not on these paths).

What changed (truffle-design §15 rows *Loops* and *Pointers*):

1. **Zero failed compilations** (`make pe-report`,
   [pe-report.sh](../../test/bench/realistic/pe-report.sh)): `goto`
   dispatch with a constant program counter per label branch (regexp's
   backtracker, jsonwire's number scanner, flate's decoder); `GoType`
   layout computed once behind a boundary (PE inlined the recursion
   through defined types: "Too deep inlining" in flate); the strip-mined
   loop's `limit` node specialized in the interpreter (it ran only in
   compiled code and deopt-looped `text/template`). Gate: `make
   pe-check-m1a` runs [pe_std.sh](../../test/m1a/pe_std.sh) (~17 s, a
   planted failure must fail it).
2. **uintptr round trips** (JFR, 1 ms sampling): the handle table was
   O(live ranges) per 4,096 conversions (`textproc` round times grew with
   the heap); now amortized O(1). `unsafe.Pointer(uintptr(p) ± y)` is
   `unsafe.Add`; `abi.NoEscape`'s shape keeps the pointer in the local.
3. **Checked conversions**: `(*T)(unsafe.Pointer)` caches four identity
   locations inline; `coincides` has an identity front cache; `unsafe.String`
   over a byte backing store skips the leaf walks.

Remaining gaps, by evidence: (a) **warmup** — the default 4 s window is
10.5× because hot functions reach tier 2 only after 2–10 s
(`tmplrender` is no faster there); background compilation competes with
the shared host, and a 20 s steady state is 3.7×. (b) **calls that stay
calls**: in `jsonrt` at steady state ~45 % of samples are the Truffle call
sequence (`doInvoke`, `profiledPERoot`, entry polls) — json v2's arshalers
are func values (indirect, megamorphic) and the boxed `Object[]` calling
convention (truffle-design H8) costs every non-inlined call. (c) **reflect
over the pointer model**: `leafAt`/`gcOffOfLeaf`/`extent` walks behind
views and conversions are still ~15 % of `tmplrender`. (d) **footprint**:
peak RSS 1.1–1.5 GB at `-Xmx2g` against gc's 18 MB.

### 8.2 Lane perf-boundaries (2026-11-25): map keys and interface `==` without boundaries

WP-TR-AUDIT-4 ([truffle-audit.md](truffle-audit.md) F-6.3, F-7.1,
F-9.3). Before: master `e577971d`; after: `wt/perf/boundaries`; the same
tree measured before and after the change on the shared host (load 15–30),
`make bench-suite BENCH_ARGS="--reps 3 --pgo"` and `make bench-realistic
BENCH_ARGS="--reps 3"` (default 4 s window), graalgo `-Xmx2g
-XX:ActiveProcessorCount=4` under `nice -n 19`. Ratios are steady medians
against gc (and gc+PGO) of the same run.

| Benchmark | ×gc before | ×gc after | ×gc+PGO after | CPU ×gc before → after |
|---|---:|---:|---:|---:|
| `mapstr` | 1.63× | **0.54×** | 0.58× | 2.54 → 1.44 |
| `mapint` | 0.51× | **0.29×** | 0.28× | 1.61 → 1.65 |
| suite geomean (28) | 1.47× | **1.40×** | 1.47× (was 1.57×) | |
| `reqpipe` | 4.81× | 4.15× | | 7.55 → 7.93 |
| `textproc` | 1.53× | 1.56× | | 3.27 → 3.30 |
| realistic geomean (8) | 5.48× | 5.36× | | |

Everything else in the suite moves within the ±15 % the host gives a
single run (`ifacesplit` 1.37→1.72× and `nbody` 2.62→2.31× in opposite
directions, neither on these paths). `textproc` does not move: its map
work was already a small share (the remaining time is elsewhere; the
WP-TR-AUDIT-12 study, ADR-0021, measures its string search kernels).

What changed:

1. **Key-kind nodes** (`MapKeys`): every non-integer map get/put/delete,
   `v, ok := m[k]` (which was entirely behind a boundary, integer keys
   included), interface `==` and struct/array `==` run PE-visible nodes
   chosen by the static type — strings, boxed scalars, pointers, channels,
   struct/array types whose leaves are scalars/strings/pointers (`KeyPlan`:
   merged runs, exploded, ≤ 8 entries) and interfaces (limit-3 cache on the
   dynamic type, each entry the key node of that type); the generic
   `Values` code behind a boundary is the megamorphic and reflection path
   and computes the same hash (unit-tested pairwise, mutation-checked).
   Map range iteration (`Iter`, `next`) and `delete` lost their boundaries;
   only table growth keeps one.
2. **String hash cached in `Str`** (an `int` in the object's padding; the
   WP-TR-AUDIT-12 study measured re-hash 6.4 → 0.9 ns) and keyed per
   process.
3. **Seeded slots** (F-9.3): the slot is the top bits of `hash × m`, `m` a
   random odd multiplier per map (multiply-shift: a universal family, so
   keys found colliding in one map do not collide in another). The first
   attempt (xor-seed, fold, multiply, low bits) made `mapint` 1.5× slower
   than master: arithmetic key sequences lost Fibonacci hashing's spread
   and the linear probes clustered; multiply-shift keeps that spread
   (0.27–0.29× gc over 6 runs, each with its own multiplier). Range order
   is unchanged: insertion order from a random start (now a per-map LCG,
   no boundary).

PE evidence: the boundary call sites of every compiled root (the
`TruffleBoundary` speculations in `-Djdk.graal.Dump=Truffle:1` graphs) —
`mapstr`: `GoMap.find(Object)`, `GoMap.put(Object)`,
`MapGetOk.lookup` → only `GoMap.grow()`; `textproc`: `find`, `put`,
`Iter.<init>`, `Iter.next`, 3× `Values.ifaceEqual` → `grow()`; `reqpipe`:
2× `find`, `put`, 4× `ifaceEqual` → `grow()` (`compiler.InstrumentBoundaries`
is unusable here: it fails compilations with a `ClassCastException` in
the compiler). `TracePerformanceWarnings=all`: 0 on `mapstr`, `mapint`,
`structs`, `ifacepoly`, `ifacemega`, `textproc`, `reqpipe`, `jsonrt`; 0
failed compilations. A key-kind program run with `CompileImmediately`
(int → +string → +struct/float → megamorphic interface keys, NaN and ±0
struct keys, `err == sentinel`, an unhashable key's panic) matched gc
and compiled its hot root 4 times across the 4 phases (2 deopts, no
cycle). Open: reflect's `mapaccess_faststr`/`mapassign_faststr0`
intrinsics in `reqpipe` are still boundary calls; NaN keys hash alike
(gc randomizes them), so many NaN keys in one map probe linearly.

### 8.3 Lane perf-frames (2026-11-25): loops, frames, closure environments

WP-TR-AUDIT-5 ([truffle-audit.md](truffle-audit.md) F-6.4, F-8.1, F-8.2;
A9 decided by [ADR-0023](../dev/adr/ADR-0023-closure-environments.md)).
Before: master `04e68ec5`. Suite and realistic: `--reps 3 --pgo` /
`--reps 3`, the same tree before and after (host load 5–12); realistic
and the closure programs also as interleaved A/B worktrees (3 reps each,
medians; load 8–12).

| Benchmark | ×gc before | ×gc after | ×gc+PGO after |
|---|---:|---:|---:|
| `closurealloc` (escaping closures, 0–3 captures; A/B) | 3.24× | **2.04×** | |
| `sortslice` (`sort.Slice` + `slices.All`; A/B) | 1.35× | **1.22×** | |
| `closures` (A/B) | 1.38× | 1.39× | |
| suite geomean (28) | 1.43× | 1.39× | 1.45× (was 1.49×) |
| realistic geomean (8, A/B) | 5.16× | 5.48× | |
| realistic without `goroutines` (7, A/B) | 3.66× | 3.71× | |

The suite moves within the host's noise (`structs` 7.1→6.1×, `chanpingpong`
5.6→4.4×, `mapstr` 0.83→0.68×; `slicesum` 1.13→1.22×); graalgo's CPU ratio
drops slightly on most programs. `goroutines` swings 57×–98× between runs of
the *same* tree on this host and decides the realistic geomean; without it
the realistic set is flat. `closures` does not move: its literals are
non-escaping and were already scalar-replaced with the old frame
environment; the win is on escaping closures (ADR-0023: 128 → 24 B per
one-capture closure, 0 B without captures).

Interpreter only (`-Dpolyglot.engine.Compilation=false`, interleaved A/B,
5 reps, median of best rounds, ms): `loop` 217 → 199, `sort` 1011 → 948,
`closures` 434 → 475, `structs` 109 → 125, `fib` 249 → 488. `fib` is the
host JIT's inlining of the interpreter around the harness loop, not the
nodes it runs: the same tree without static slots is equally slow, a
variant of `Ctl.java` alone flips it, and with compilation on `fib`'s
first round is faster (94 → 73 ms) and its time to peak unchanged
(open item: diagnose the interpreter-only `fib` sensitivity).

What changed:

1. **Loops.** A compiled strip (ADR-0016's strip mining) reports the
   iterations it ran beyond the one the loop node counts, and a backward
   `goto` reports a back-edge (`Ctl.reportIterations`, guarded by
   `hasNextTier`), so tier-2 and OSR see the real loop count. Every loop
   form (for, range over slice/array/string/map/chan/int, select loops)
   lowers to `Ctl.For`; range-over-func's body is a yield function whose
   loop is the iterator's own. OSR compilations are named after their
   function (`main.apply<OSR>`, was `Ctl.Repeat@1f2e3d<OSR>`).
2. **Static slots.** Every slot the factory allocates (locals, temporaries,
   `Mem.Aux`, defer bits) is `FrameSlotKind.Static`, read and written by
   the `*Static` accessors: no tag store per write, no tag check per read.
   (The debugger's default scope lists only auxiliary slots, so nothing
   reads them generically.)
3. **Dead-slot clearing** (`NodeFactory.deadAfter`, `N.ClearRefs`): the
   reference slot of a local declared by a statement list is cleared after
   the last statement of that list that references it; a local declared
   inside a statement (header, nested block, case clause) after that
   statement. References come from `GirLocals`, generated from the GIR
   schema (every `local` field; a literal's captures, not its body). A
   statement list with `goto` targets clears at each jump instead (§8.12);
   GIR `Block` statements are not treated as
   scopes (a `var ( ... )` group and a switch header's init are lowered to
   blocks). `test/m1r/programs/frame_liveness.go` checks with weak
   pointers that gc and graalgo free the same dead objects.
4. **Closure environments** (ADR-0023): `null` for a capture-free literal
   (one constant func value), the box itself for one capture, an
   `Object[]` for more; `Bind1`, range-over-func and reflect's func values
   use the same layouts.

PE evidence: `pe-check-m1a` 0 failed compilations (`pe_std` 475
compilations, plant fails as it must); `TracePerformanceWarnings=all` 0 on
`loop`, `sort`, `closures`, `structs` (0 failed compilations; 1, 4, 4 and
0 deoptimizations while warming up, no root recompiled in a cycle).

### 8.4 Lane perf-baseline (2026-12-06): re-measurement and diagnosis

Master `7a4e7ef9`, no code changed. Host load 6–28 (a 3.75-core VM that is
always on, plus other lanes), graalgo not niced, `-Xmx2g
-XX:ActiveProcessorCount=4`, gc at `GOMAXPROCS=4`; every ratio is from one
interleaved run (3 reps default, 2 reps `--min-total 20`), so read ±25 %.
Suite: §4.1.

| Program | default ×gc (3 reps, 4 s) | long ×gc (2 reps, 20 s) | CPU ×gc (default) | time to peak (long) | 2026-11-25 (§8.2/8.3) |
|---|---:|---:|---:|---:|---|
| `jsonrt` | 9.8× | 5.5× | 5.9 | 4.2 s | 4.4× long (2026-11-23) |
| `regexscan` | 5.5× | 4.4× | 3.7 | 1.3 s | 4.5× long |
| `reqpipe` | 10.5× | 4.3× | 6.3 | 4.8 s | 4.0× long, 4.15× default |
| `tmplrender` | 5.1× | 4.9× | 5.1 | 2.5 s | 4.5× long |
| `deflate` | 5.8× | 4.7× | 4.9 | 2.2 s | 4.5× long |
| `textproc` | 1.8× | 1.2× | 3.4 | 1.6 s | 1.6× long, 1.56× default |
| `allocmix` | 1.6× | 1.35× | 1.4 | 0.5 s | 1.5× (2026-11-20) |
| `goroutines` | 24.8× (best 33×) | not run | 3.6 | 2.1 s | 57–98× (§8.3), 47× round (north-star §4.3) |
| geomean, 6 pipelines of §8.1 | 5.6× | **3.8×** | | | 3.7× long, 10.5× default |
| geomean, 8 programs | 5.8× (best 6.6×) | | | | 5.36–5.48× |
| geomean, 8 without `goroutines` | 4.7× | | | | 3.7× |

Flat against the previous numbers (the host is busier now); the 2026-11-23
long-run gain (21.8× → 3.7×) has not moved since. `goroutines`: spawn of
100,000 goroutines 0.75–1.3 s (gc 0.21 s), round 1.5–2.0 s (gc 0.05–0.08 s),
2.7 KB idle per goroutine in both.

Diagnosis (JFR 10 ms execution samples on `-Xmx2g -XX:ActiveProcessorCount=4`
runs of ≥ 25 s, samples after the first 12 s; 87–97 % of the samples are in
partial-evaluated roots, not the interpreter; `TraceCompilation` shows 0
failed compilations on every program):

1. **Pointer model in reflect code.** `jsonrt`: `Unsafe.*` frames are on 35 %
   of the stacks (`GoType.leafAt/layout/gcSize/gcOffOfLeaf/nRef/nByte` alone
   22 %); `tmplrender` 40 % (`Unsafes$ToPtr` 28 %); `reqpipe` 16 %. A
   counter on `ToPtr`'s slow path (instrumented build, reverted) over 10 s of
   `jsonrt` (6 M conversions through the boundary): `Flat→same` to `abi.Type`
   with the 4-entry `Hit` cache full 27 % (reflect's `toType`/`rtype.common`
   sees more than 4 referent types), `View→same` to `unsafeheader.Slice` 24 %
   and `View→Ptr` (allocating a `Ptr`) to `unsafe.Pointer`, `string`, `int`,
   `float64`, `bool` 40 %: `ToPtr` caches only an operand that is returned
   as is *and* is a `Flat` or `Ptr`
   ([Unsafes.java:38,96](../../internal/backend/truffle/src/main/java/graalgo/go/nodes/Unsafes.java));
   every `View` operand and every `Ptr`-producing conversion calls
   `Unsafe.convert` → `typed` → `coincides`/`leafAt` behind
   `@TruffleBoundary` ([Unsafe.java:135,164,191](../../internal/backend/truffle/src/main/java/graalgo/go/runtime/Unsafe.java))
   and `loadBits`/`storeBits` re-derive extents and leaves from the `GoType`
   on each access (:431). Violated invariant:
   playbook §6 (no boundary on a hot path) — a hot path that is a pure function of a type and an offset
   must be a PE constant or a cached node specialization, not a runtime
   walk. Fix: (a) cache the *result form* per site (referent type,
   offset class → "identity", "view", "ptr at leaf (p,r,b)") with an exploded
   `@Cached` list or a per-`GoType` memo read in PE code (`coincidesMemo` is
   already per layout type); (b) key the cache on the pair, not the
   operand's identity, so `Ptr` creation is a constructor call PEA can
   remove; (c) raise `HITS` or fall back to a non-boundary memo probe
   instead of the boundary when full. Expected: −15 to −30 % of `jsonrt`,
   `tmplrender` time (5× → ~3.8×), −10 % `reqpipe`.
2. **Scheduler tokens.** `goroutines` JFR, all threads: `graalgo-drainer`
   40 % of samples (`LinkedBlockingQueue.poll`, `Drainer.next` — one thread
   at 100 %), carriers 60 % of which 24 % of all samples sit in
   `sync/atomic.AddUint64` (`VarHandle` `getAndAdd`, the WaitGroup counter
   contended by 4 carriers,
   [AtomicIntrinsics.java:317](../../internal/backend/truffle/src/main/java/graalgo/go/intrinsics/AtomicIntrinsics.java)).
   A goroutine lifecycle offers INIT, PARKED, UNPARK, EXIT (+ RESUME, HANDOFF)
   tokens ([SchedulerCore.java:585,663,710,1110,1143](../../internal/backend/truffle/src/main/java/graalgo/sched/SchedulerCore.java)),
   each a boxed `ResumeToken` plus a queue node, processed by one thread under
   `synchronized (lock)` with `HashMap<Long,Long>`/`HashSet<Long>` updates
   (Drainer.java:132,148,162, deleted by ADR-0024):
   100,000 goroutines × ~4 tokens = ~400 k tokens per 1.5 s round = 3.8 µs
   per token, the drainer's capacity. Fix: take the accounting off the
   per-goroutine path — carrier-local run queues with steal, the in-flight
   cap enforced by the carrier count (the `cap` is the carrier count), the
   drainer kept only for parked/IO/timer/deadlock bookkeeping that is
   batched per carrier (a per-carrier token buffer flushed on idle) — and
   make the `AddUint64` line private to a carrier when uncontended. Expected:
   `goroutines` round 25× → ≤ 8×, `chanpingpong`/`workerpool` 4–6× → ≤ 2×;
   needs its own A/B at load < 8 to separate the drainer from the atomic.
   Done: §8.5.
3. **Allocation of value temporaries.** `structs` (7.6×): an A/B of
   source variants (same harness) isolates it — `p.pos = p.pos.add(p.vel)`
   (value method returning a struct, inlined: `main.step` Tier 2 `Inlined
   3Y 0N`) allocates 30 MB/round (100 B/iteration: a `Flat`, its `long[3]`
   and the `Ptr` of `p`) and takes 1.8 ms (gc 0.21 ms); the same update as
   a literal stored directly 9 MB/round, 1.2 ms; in place through pointer
   receivers 0.2 MB/round, 0.47 ms; field arithmetic alone 0.58 ms (gc
   0.18 ms). `nbody` (3.2×): no calls in `advance`; `bj := &bs[j]` in the
   inner loop costs 47 MB/round, and writing `bs[j].x` instead removes it
   (0.8 MB/round, 16.5 → 11.0 ms; gc 5.4 ms). The graph after the last
   `PartialEscapePhase` of `main.step` still has 12 `CommitAllocation` and
   10 invokes. Cause (to confirm in IGV, `-Djdk.graal.Dump=Truffle:2
   -Djdk.graal.PrintCanonicalGraphStrings=true` writes node-class text
   graphs): the `Ptr`/`Flat` a frame static slot holds across the loop
   back-edge (a phi of virtual objects with different shapes) and the
   result `Flat` of an inlined call (`Calls.FuncRoot.result`, the
   `Object` result slot, `Flat.copyFixed`/`subFixed`, Flat.java:76-99) are
   materialized at merges. Fix: represent a struct of ≤ 8 scalar fields as
   a generated class with fields (no `long[]`), pass a struct result
   through a caller-provided destination (`p.pos = f()` stores into the
   element in place), and re-materialize `&s[i]` as (slice, index) in the
   frame, never an object, until it escapes. Expected: `structs` 7.6× →
   ~2.5×, `nbody` 3.2× → ~2×, plus the hidden allocation in `sort` (10 MB
   per round) and `bytesops` (23 MB per round). First step (dead temporaries
   cleared at the back-edge) and the plan for the rest: §8.8.
4. **Call plumbing** (not top-3: measured gain is small). A/B with the entry
   poll and the stack-bound count removed through temporary system
   properties (reverted), `reqpipe` steady median, 2 interleaved reps,
   load 20: base 10.3, no stack count 10.3, poll without the slot
   lookup 10.0, neither 9.3 ms (−9 %): the `ContextThreadLocal` read, the
   epoch compare and the stack counter are not the 30 % the samples suggest;
   the remaining cost is the boxed call sequence
   ([Calls.java:646-681](../../internal/backend/truffle/src/main/java/graalgo/go/nodes/Calls.java):
   one `Object[]` per call, `DirectCallNode.call`, argument-type profiling).
   Raising the inlining budgets 5× made `reqpipe`/`jsonrt` ~1.8× slower in
   a 12 s window (compile time and code size), so inlining policy needs
   per-function treatment, not a global budget.

### 8.5 Lane perf-sched (2026-12-06): processors with local run queues

[ADR-0024](../dev/adr/ADR-0024-processor-run-queues.md) replaced the
drainer (§8.4 item 2) with gc's structure: a P per carrier with `runnext`
and a 256-entry ring, work stealing, one global queue, spinning carriers,
and deadlock detection on a watcher thread. A wake by a running goroutine
is now a write to its own P; no token, no allocation, no cross-thread hop.

Interleaved A/B, master `6ef2e683` vs the lane, 3 rounds each, alternating,
`suite.sh --reps 1` (`goroutines`: `--gc-env GOMAXPROCS=4`), host load
25–36 (shared host; medians are noisy, bests are the signal):

| Program | gc | master best (med) | lane best (med) | master ×gc | lane ×gc |
|---|---|---|---|---|---|
| `goroutines` round, ms | 42–63 | 1141–1776 (1212–2100) | 57.5–60.4 (66–85) | 25–41× | 0.9–1.1× |
| `goroutines` spawn of 100,000, ms | 145–181 | 860–1145 | 311–428 | 6× | 2.1× |
| `chanpingpong` | 0.303–0.307 | 1.00–1.14 (1.87–2.22) | 0.698–0.703 (1.26–1.74) | 3.3–3.8× | 2.3× |
| `workerpool` | 0.501–0.507 | 1.58–3.53 (8.9–10.5) | 0.282–0.295 (0.50–0.53) | 3.1–7.0× | 0.56× |

- `workerpool` beating gc and its median no longer swinging 3× with load
  answer the §8.4 question: the drainer, not the contended `AddUint64`
  (the WaitGroup counter), was the cost — with the hop gone the atomic is
  not visible at this scale.
- `chanpingpong` stays at 2.3× (target ≤ 2×): each hop is a continuation
  yield and remount on the same carrier through `runnext`; the remaining
  cost is the freeze/thaw, not scheduling.
- Memory: see §8.7 (the rise is cold-start stack-chunk size, not scheduler
  state).
- `chanpingpong` at 2.3×: see §8.7 (the freeze/thaw floor, measured).

### 8.6 Lane perf-unsafe (2026-12-06): pointer conversions without boundaries

Gap 1 of §8.4. `PtrConvCache` (one per conversion site: `Unsafes.ToPtr`,
`Mem.LoadRef` of a view) keeps up to 8 `PtrConv` plans, pure functions of
(shape of the operand, referent layout type, position): a fixed-size
object's answer is one constant outcome; a slice's backing store is keyed
by the position inside an element, for views and for interior pointers
(`&s[i]`), and reads its extent from the object (so
400 absolute offsets of one `jsonrt` backing store are one plan, and the
extent check of `typed` is re-derived on every call). The start of an
object whose type starts with the pointee (`*rtype`, `*abi.Type` over every
descriptor) is an identity with a one-type memo per site, no plan.
`Unsafe.add` inside the referent takes no boundary.
`GoType.leafAt`/`gcOffOfLeaf` are still boundaries but answer from lazy
per-type tables (up to 1024 bytes or leaves) without a walk. The generic
path stays the fallback, one boundary call per miss, and raises the
checkptr fatals.

- Boundary calls of `Unsafe.convert` over 12 s (instrumented build,
  reverted; the new runs did more rounds): `jsonrt` 6.3 M -> 0.38 M,
  `tmplrender` 30.5 M -> 2.4 M, `reqpipe` 16.1 M -> 2.0 M. `deflate`
  uses no pointer model (24 events): no change expected, none measured.
- Share of post-warm-up JFR samples with a pointer-model frame: `jsonrt`
  31 % -> 23 %, `tmplrender` 51 % -> 39 %, `reqpipe` 21 % -> 15 %. What is
  left is mostly the semantic work of loads and stores (header words,
  `typeWord`/`dataWord`/`makeIface`/`sliceOver`), not conversion.
- Wall and CPU, interleaved A/B on base vs new classes (host load 18-35, so
  noisy; medians): steady p25 round, 3 reps, 26 s runs: `jsonrt` 20.0 -> 18.1
  ms (-10 %), `tmplrender` 19.0 -> 17.8 (-7 %), `reqpipe` 9.9 -> 10.2 (noise).
  CPU per round of a quieter 2-rep run (before the identity rule):
  `jsonrt` 23.7 -> 18.4 (-22 %), `tmplrender` 18.7 -> 16.5 (-12 %),
  `reqpipe` 11.7 -> 10.2 (-13 %). The predicted -15..-30 % holds for CPU
  on `jsonrt` only; wall time gains less because the JIT threads and the
  drainer share the loaded host.
- Review follow-up (2026-12-07: plans for interior pointers into backing
  stores, one boundary call per miss): per round, boundary calls out of the
  cache are `jsonrt` 52.7k -> 49.7k, `tmplrender` 98.4k -> 78.8k, `reqpipe`
  20.8k -> 20.5k. Wall and CPU effect unmeasured (host too loaded for
  timings). Most calls left are identity conversions that miss the one-type
  memo (checked conversions per round: `jsonrt` 1.9k, `tmplrender` 19.5k,
  `reqpipe` none after warm-up).
- BUG-0260: the old identity cache keyed a backing store by layout type
  only, so a conversion's straddle check depended on call history; plans
  read the extent from the object (gate program
  `test/m1w13/checkptr/straddle_after_longer_store.go`).
- Not done (measured remainder): per-site view-access plans for
  `Mem.Load*`/`Store*`; `GoType.layout()`'s volatile read is 3-6 % self.

### 8.7 Lane sched-followup (2026-12-06): the memory rise and the ping-pong floor

**Memory.** `goroutines` (100,000 parked goroutines), interleaved A/B of the
drainer scheduler (`11b5618a`) and the processor scheduler (`876ae802`), 3
pairs, `-Xmx2g`, host load 22–41, `-Xlog:gc` full-GC live sizes (counters,
not wall time):

| | drainer | processors |
|---|---|---|
| peak RSS, MB | 1121–1277 | 1523–1565 |
| `idle_bytes_per_g` (RSS delta) | 3,731–4,806 | 5,857–6,668 |
| live heap after the idle full GC, MB | 192–253 | 351–355 |
| spawn of 100,000, ms | 774–1,538 | 296–337 |
| `StackChunk` per parked goroutine (`GC.class_histogram`) | 1,735 B | 3,133 B |
| `GoroutineHandle` | 176 B | 160 B |

The increase is real and is the continuation's frozen stack, not scheduler
state. One JVM running the same spawn-park-release cycle four times
(a scratch probe, not committed; `-Xlog:gc`): live heap at the idle full GC is 351 MB in
cycle 1 and 99, 119, 104 MB in cycles 2–4 (3.4 KB against about 1.0 KB per
goroutine). A goroutine that parks while its frames are still interpreted
freezes a stack chunk some three times the size of a compiled one, and the
processor scheduler spawns 100,000 goroutines in 0.3 s, before the code
that runs them is compiled; the drainer took 1–1.5 s and mostly froze
compiled frames. The same program gets the small chunks once warm. The
stale-slot lead was real but small: a taken ring entry stayed referenced
until its slot was overwritten (at most 256 handles per P; BUG-0300, fixed,
`PQueueTest.testTakenEntriesAreNotRetained`); it is not the 110 MB. The
2.90 GB peak of §8.5 was not reproduced (maximum 1,565 MB in 3 runs); peak
RSS here is G1 heap growth (`-Xmx2g`), which follows how much garbage the
faster spawn leaves, so it moves with load. Nothing to fix in the scheduler;
a cheaper cold park would need a smaller frozen stack (fewer frames between
the goroutine entry and the park), a Truffle-side question.

**`chanpingpong` floor.** 2,000 round trips (4,000 hops): processors 0.65–0.77
ms best of 10 (163–193 ns a hop), gc 0.305 ms (77 ns a hop). A bare
`jdk.internal.vm.Continuation` ping-pong on one thread (two continuations, a
trampoline, depth 20–40 frames; `ContFloor`, best of 8) costs 83–90 ns a hop
at the same load: the freeze and thaw are about half of graalgo's hop. A
JFR profile of 3,000,000 round trips puts the Java-side scheduler work at
`ThreadLocal` sets of the mount/unmount (9 % of samples: `currentHandle`,
`GOROUTINE_SCHEDULER`, `GoroutineState`), the status volatiles and CAS (7.5 %)
and the park-event bookkeeping (5 %); the channel operations and the
interpreter loop are the rest. Upper bound of removing every one of those
(a temporary build with the `GoroutineState` and `GOROUTINE_SCHEDULER`
thread-local writes and the JFR park fields removed, reverted): best 0.739 ms
(0.711–0.771) to 0.673 ms (0.645–0.699), −9 %, 4 interleaved pairs, load 40:
2.3× becomes about 2.1×. That is under the 15 % bar for a change touching
every reader of the current-goroutine thread-locals, so nothing was
implemented; there is no cheaper handoff than freeze and thaw on a carrier
(the JDK has no continuation-to-continuation switch). The way to ≤ 2× is a
single carrier-local context object replacing the three thread-locals
(about the 9 % above) together with a smaller frozen stack.

### 8.8 Lane perf-values (2026-12-08): dead temporaries at the loop back-edge

**Cause.** JFR allocation samples of the compiled benchmarks: `structs`
allocates `long[]` 41 %, `Ptr` 32 %, `Flat` 26 %, `nbody` `Ptr` 94 %. A probe
per construct (bytes allocated per element, 100 passes over 4,096 particles
after warm-up, `runtime.MemStats.TotalAlloc`) separates them: a value method's
struct result stored into an element (`p.pos = p.pos.add(p.vel)`) 104 B, a
composite literal stored the same way 32 B, a pointer-receiver call through
`p := &ps[i]` 120 B, `for _, p := range ps` 104 B, two pointer locals into
one slice across an inner loop (`nbody`'s `bi`, `bj`) 128 B; gc 0 for all.
The struct temporaries were not escaping: a reference slot still held the
previous iteration's object at the loop back-edge, so the loop header merged
it with the new virtual object and partial escape analysis materialized
both. Two kinds of slot did that, and neither was cleared:
the factory's statement temporaries (a spilled or ordered operand, the
`Flat` result of an inlined call; `NodeFactory.temp`), and the variables a
go1.22 `range` declares per iteration (`deadAfter` clears locals only after
the statement that declares them, here after the whole loop).

**Change.** Both are cleared (`N.ClearRefs`) where they die: a statement's
reference temporaries after the statement, merged into the `deadAfter` clear
of the enclosing statement list (one node per statement); the per-iteration
range variables in the loop's post statement, which `continue` also runs.
`graalgo.go.keepDeadSlots` turns all of it off. Probe after: 0.06–0.15 B per
element for every construct above except the two pointer locals (128 B,
below) and the pointer-receiver call when its callee is shared by several
call sites (88–120 B in some runs, 0.06 B in others: it follows which
caller compiles first).

| benchmark (ms, best of round; 3–5 interleaved reps, load 12–19) | gc | before | after |
|---|---:|---:|---:|
| `structs` best | 0.240 | 1.62–1.76 | 0.561–0.565 |
| `structs` steady median | 0.29–0.38 | 1.95–2.46 | 0.63–0.95 |
| `nbody` best | 4.77–4.82 | 10.45–11.65 | 9.95–11.48 |

`structs` 7.0× → 2.3× gc (3.0× faster; the spread of the bests is under 1 %
on both legs). `nbody` is unchanged within the noise (−5 % on the quieter
reps). A one-rep sweep of the other 26 suite programs (load 15) moved none
by more than the noise: best-of-round ratios after/before 0.91–1.04.

**Guards.** [peguard](../../test/jit/peguard/main.go) `guardValues` (a
value method's result stored into an element and a range over struct
values) prints whether 100 compiled passes allocate under a byte an element
(gc: none); [run_pe_guard.sh](../../test/jit/run_pe_guard.sh) also runs it
with `graalgo.go.keepDeadSlots`, which must print `false` (the base build
printed `false` as well). [value_aliasing.go](../../test/m1a/programs/value_aliasing.go)
holds gc's semantics for copies, aliases and per-iteration variables
(closures over range variables of every kind, labeled `continue`/`break`,
defer, recover, goroutines, interfaces, switch on a struct tag); a premature
clear of a range variable made it diverge.

**Tried and dropped: split pointer locals.** A pointer local only ever
dereferenced and defined by `p := &x` was held as (referent, offsets) in four
frame slots, never a `Ptr` (about 300 lines). It made the two-pointer shape
allocation-free (128 → 0.06 B) but bought no time: with the clearing in,
`structs` 0.56 (clearing only) vs 0.62 ms (both), `nbody` 9.8 vs 12.1 ms; in
a micro-variant of `nbody`'s loop the split inner pointer took 10.5 against
7.6 µs per call with near-identical low-tier graphs (same reads, writes and
bounds checks per iteration), so the difference is code layout, not work. No
measured gain, so not kept.

**Rest of the plan** (§8.4 item 3):

1. *`Ptr` without the canonical branch.* Done: §8.9.
2. *Result destinations.* A struct result written into a caller-provided
   location (`p.pos = f()` stores into the element) instead of a fresh `Flat`.
3. *Struct field classes.* A struct of ≤ 8 scalar fields as a generated class
   with fields instead of `long[]` (§8.4), which removes the array bounds
   checks that remain on every field access.
4. *Statement temporaries of a statement left by a jump* (`if f(v.g()) {
   continue }`) are not cleared before the back-edge (the clear follows the
   statement), nor are a `for` condition's; clearing a loop body's
   temporaries in its post statement too would cover them.
5. *Boxed float arguments at a call boundary.* `nbody`'s JFR profile with
   the `Ptr` gone (the split build above) shows `Double` (30 % of sampled bytes) from the `Object[]`
   arguments of not-yet-inlined calls (`advance(bs, 0.01)`): §8.4 item 4.

### 8.9 Lane perf-ptr (2026-12-08): a pointer at a run-time offset is always a `Ptr`

**Cause.** `Ptr.make` returned the `Flat` itself when all three offsets were
zero, so `&s[i]` with a run-time `i` was `phi(Flat, new Ptr)`. A merge of a
virtual object with a real one makes partial escape analysis materialize the
`Ptr` on every path, even where the offset is never zero (`nbody`'s `bj :=
&bs[j]`, `j ≥ 1`): 128 B a pair in `nbody`'s inner loop (§8.8). A single
pointer local in a loop escaped this (the merge was duplicated away); two
pointers live across an inner loop did not.

**Change.** A node that builds a pointer from run-time offsets
(`Mem.pointerAt`: `&s[i]`, `&a[i]`, `&p.f` through a `Ptr`, `(*[N]T)(s)`)
always builds a `Ptr`, also at an object's start. Where the offsets are
constants (`&x`, `&p.f` through a `Flat`) and in the runtime, `Ptr.make`
keeps the canonical form: its branch folds there. The start of an object
therefore has two representations, so pointer identity is the location
(referent and offsets), never the Java object, and it lives in `Ptr`:
`Ptr.same` (equality; it now matches a `Flat` with a zero `Ptr`),
`Unsafe.hashPointer` (hash), `Values.address` (`println` and panic
addresses; it was the identity of the `Ptr` instance, so two `&s[1]` printed
apart), and `Ptr.start` (the start-of-object fast paths of `Unsafe.add`,
`PtrConvCache`, `PtrConv.isIdentity` and `Descriptors.typeOf`). The record's
own `equals`/`hashCode` are structural. `graalgo.go.canonicalPtr` restores the
canonical form at those nodes (A/B, the guard's plant).

**Consumers audited** (all read a pointer by referent and offsets, or go
through `Ptr.same`/`hashPointer`): `==`/`!=`, `switch`, comparable type
parameters (`Arith`, `Values.equal`), interface equality and hashing, map
keys plain and inside struct/array/interface keys (`MapKeys`, `KeyPlan`),
`atomic.Pointer`/`atomic.Value` compare-and-swap, `uintptr`/`%p`/`reflect`
(`Unsafe.toInt`), unsafe conversions and their caches (`PtrConv` keys a zero
`Ptr` as a shape of its own), finalizers and cleanups (`Finalizers.locate`),
weak pointers (keyed by referent and offset), `sync`'s semaphores and notify
lists, timers, method receivers including promoted ones (`Receivers`),
crypto/chacha intrinsics, interop (`GoStruct` identity). A slice with a
length and no storage yet (a header written word by word through `unsafe`)
keeps the canonical answer on an interpreter-only branch.

| ms, best round (median of interleaved reps) | gc | canonical | `Ptr` always |
|---|---:|---:|---:|
| `nbody`, 5 reps, load 16→6 | 4.76 | 9.77 | 7.80 |
| `nbody`, 5 reps, load 24–27 | 4.89 | 10.35 | 8.47 |
| `structs`, 5 reps, load 16→6 | 0.240 | 0.561 | 0.526 |
| `structs`, 5 reps, load 24–27 | 0.246 | 0.899 | 0.545 |

`nbody` 2.1× → 1.6× gc (−20 %; the pre-change build measured 9.96 ms in
the same hour). `structs` −6 % on the quieter run; under
load the canonical leg degraded far more (0.84–1.07 ms) than the new one. A
one-rep sweep of the other 26 programs (load 9–11, then 27–31): best-round
ratios new/canonical 0.96–1.06 except `sliceappend` 1.28, `sort` 1.53 and
`strconv` 2.34 under the second half's load; re-run with 3 reps (load 27–30)
those three are 1.01, 0.83 and 0.93: noise, no regression.

The split pointer locals of §8.8 removed the same allocation and bought no
time; this change does, with the deref and address nodes unchanged — only
the merge is gone. (Why the split lost the gain was not diagnosed further:
it changed every pointer local's nodes and frame slots.)

**Guards.** [peguard](../../test/jit/peguard/main.go) `guardPtrs` (two
pointer locals across an inner loop, the start included) must be compiled
and allocate under a byte an element over 100 passes;
[run_pe_guard.sh](../../test/jit/run_pe_guard.sh) plants
`graalgo.go.canonicalPtr`, under which `guardPtrs` must allocate and
`guardValues` not (and `keepDeadSlots` separately for `guardValues`).
[ptr_identity.go](../../test/m1w13/programs/ptr_identity.go) (the m1w13
gate, gc as oracle) compares the two representations of one location through
every consumer above; a `Ptr.same` without the `Flat` arm diverges on most of
its lines. `ValueEqualityTest` checks `same`, `hashPointer`, `address` and
`start` over every representation (canonical, `Ptr`, view) of every location.

### 8.10 Lane perf-next (2026-12-09): package variables and loops that are not counted

**Baseline.** Master `1802a81dc`, suite of §4.1, 3 reps, host load 14.5 → 16
(`uptime`), graalgo at `nice -n 19` (suite.py), gc at 0, no pinning. Best
round ×gc: `ifacemega` 5.9, `striter` 5.1, `bytesops` 3.1, `chanpingpong`
2.3, `strbuild` 2.3, `structs` 2.2, `fannkuch` 1.8, `sort` 1.8, `fib` 1.7,
`strconv` 1.7, `nbody` 1.6, `matmul` 1.5; at or under gc: `loop` 0.2,
`mapint` 0.2, `bintrees` 0.6, `mapstr` 0.8, `arraymat` 0.9, `mutex` 0.9.
The lane took `striter`: scanning a string by byte and by rune is the inner
loop of every lexer, parser and protocol decoder, while `ifacemega` is one
megamorphic call site (§5 item 4).

**Diagnosis.** Probes of `striter`'s loops (ms, best; gc / graalgo): range
over a string's runes 0.43 / 3.5, the bytes of a package-level string
0.66 / 4.1 (of a local string 0.49). The Graal graphs of the compiled loops
(`-Djdk.graal.Dump=Truffle:2 -Dpolyglot.engine.CompileOnly=<fn>`) showed two
causes:
1. Every package-variable access loaded context → `process` (a **volatile**
   field) → `globals[pkg]` → the package's `Flat` → its `refs[]`. The
   volatile read is a barrier that orders every later read, so nothing
   after it was shared between iterations.
2. A loop that is not counted (range over a string, `for cond {}`) polled
   on every back-edge: the epoch's volatile read and the full poll's
   slow-path call are memory kills, so the string's fields were reloaded
   every iteration and nothing was hoisted. Counted loops were
   strip-mined (§3.1); these were not.

**Changes.**
1. *Folded process.* `GoContext` holds the run as a `@CompilationFinal`
   record of process and assumption; `GoProcess.globals` is
   `@CompilationFinal(dimensions = 1)`. Compiled code of a single-context
   engine folds the process, so a package's variable object is a constant.
   A new run invalidates the previous run's assumption; a context's second
   run switches to a volatile read for good, so a context invalidates once
   in its life, not on every run.
2. *Strips for every loop.* A loop that is not counted runs in compiled
   code as strips too (`Ctl.Repeat.stripWhile`): its condition tested every
   iteration, one poll per strip. The strip bound is node executions, and
   a node whose work grows with an operand (`Ctl.SizedWork`: copy, append of
   a slice or string, concatenation, string conversion, `make` of a slice,
   clear, print) counts as 2^11, so a strip runs at most 16 of them
   unpolled; a function doing one polls at entry, so a strip that calls
   such a leaf is bounded too. Element appends are amortized constant and
   stay unweighted.

**Tried and dropped** (interleaved A/B, all legs at `nice -n 10`, no
pinning, benchmarks run without the gate lock):
- An opaque read of the poll epoch instead of the volatile one (opaque is
  not ordered against other reads). With strips in place it adds nothing:
  geomean over the suite ×0.994 best, ×1.001 median (3 reps, load 6–21).
- A per-iteration epoch test in the while strip that ends the strip when
  the epoch moved (a quantum expiry or an exit noticed after one
  iteration whatever the body costs). It costs what the strip saves:
  `striter` +74 % with an opaque or volatile read (Graal treats both as
  kills), +12 % with a plain one, `workerpool` +35–50 % (5 reps, load
  6–18). The sized-work weight bounds the work instead.
- Weighting element appends as sized work: `sliceappend` +25 %.
- A conventions rule flagging every volatile read on a compiled path: on
  since §8.11 (S3).

**Result.** Master against the lane's tip over the whole suite: interleaved, 3 reps,
load 29 → 17, all legs at `nice -n 10`, benchmarks run without the gate lock.

| ms, best round | gc | master | lane | lane/master | lane ×gc |
|---|---:|---:|---:|---:|---:|
| `striter` | 1.372 | 6.749 | 2.644 | 0.39 | 1.93 |
| `bytesops` | 1.901 | 6.243 | 4.133 | 0.66 | 2.17 |
| `fannkuch` | 12.863 | 27.702 | 20.806 | 0.75 | 1.62 |
| `workerpool` | 0.504 | 0.510 | 0.383 | 0.75 | 0.76 |
| `chanpingpong` | 0.307 | 0.748 | 0.631 | 0.84 | 2.06 |
| `mandelbrot` | 2.133 | 2.618 | 2.361 | 0.90 | 1.11 |
| `bintrees` | 35.914 | 21.008 | 19.218 | 0.91 | 0.54 |
| `sort` | 7.785 | 13.741 | 13.120 | 0.95 | 1.69 |
| `strconv` | 1.139 | 1.993 | 1.874 | 0.94 | 1.65 |
| geomean, 28 programs | | | | 0.915 (median 0.929) | 1.30 → 1.19 |

The other 19 programs are within ±2 % on the best round (`fib` 1.02;
`ifacesplit` and `mutex` medians moved ±30 %, at noise level for those
sub-millisecond rounds). The ablation (3 reps, load 6–21) attributes the gain
mostly to the strips: `striter` ×0.56 with the folded process (and the
opaque read, dropped since) and ×0.37 with folding plus strips; `bytesops`
×0.76 and ×0.67; `fannkuch`, `workerpool` and `mandelbrot` move only with
the strips.

**Guards.**
- [peguard](../../test/jit/peguard/main.go) `guardGlobals` (a byte loop
  and a rune loop over a package string, a package counter) runs under
  `graalgo.go.assertConstantGlobals`, which fails the compilation unless
  the package's object is a PE constant. The plant
  `graalgo.go.dynamicProcess` reads the run out of line and must fail it.
- `guardWhile` runs while strips at trip counts across the strip lengths
  and through every exit (condition, `continue` at and off a strip's end,
  labelled `break`/`continue`, `goto`, `return`, a recovered panic). It
  runs hot and under CompileImmediately, with the output compared to gc.
- `StdioProbe`'s rerun scenario ([stdio.sh](../../test/m1r/stdio.sh)) runs
  a compiled package-variable increment in two runs of one context. Under
  the plant `graalgo.go.keepStaleRun` (the previous run stays valid) it
  must fail.
- [package_vars.go](../../test/m1a/programs/package_vars.go) (m1a, gc as
  oracle) covers package variables through pointers, closures, goroutines
  and initialization order.
- `EntryPollTest.testStripBoundsWork` is a seeded property over 2000
  random loop bodies: a strip runs at most 2^15 node executions and at
  most 16 sized operations. It fails with the weight removed. Two more
  tests check that sized work polls at entry and that the sized node kinds
  are marked.
- [preempt_spin.go](../../test/m1r/programs/preempt_spin.go) adds a
  `for !stop {}` spinner and a 1 MiB copy spinner.
- `NodeConventions` S2 now also flags a static field read through a
  `VarHandle`.

**Next.**
- `striter`'s remaining gap (1.9× gc) is not diagnosed yet.
- `bytesops` 2×, `fannkuch` 1.5× (`ifacemega`: §8.11).
- Known gaps of the sized-work weight: string comparisons (marking them
  would collapse every string `switch`'s strips) and value copies of large
  array types (they need a per-instance weight).

### 8.11 Lane perf-next2 (2026-12-09): interface inline caches, no volatile reads on compiled paths

**Baseline.** Master `3f7ebeecd`, suite of §4.1. The measurements were
interleaved, 3 reps unless stated otherwise, with host load between 6 and
20 (`uptime`; other sessions share the host). graalgo ran at `nice -n 19`
(suite.py) and gc at 0, with no pinning. The benchmarks ran without the
gate lock. The worst programs on the best round, ×gc: `ifacemega` 5.9,
`bytesops` 2.0, `chanpingpong` 2.1, `strbuild` 2.2, `structs` 2.2, `striter`
1.8. The best-round noise between legs of one jar is ±2 %; on
sub-millisecond programs the median noise is ±15 %. The lane took
`ifacemega` first, because a site that sees many dynamic types is what
`io.Reader`, `http.Handler`, `sort.Interface` and `error` look like in a
real program. It then took the volatile reads of §8.10's "Next".

**Diagnosis.**
1. `ifacemega`'s one call site sees 8 types. `IfaceDispatch`'s inline cache
   held 3, so every call took the megamorphic path: an itab lookup, the
   receiver adaptation, and an `IndirectCallNode` call. The JIT graph of
   that path shows the call as `OptimizedCallTarget.callIndirect`, which
   profiles the argument types (a loop over the `Object[]`) and crosses a
   call boundary into a compiled callee with its own prologue. It allocates
   an argument array per call that cannot be escape-analyzed away. That
   costs ~6–7 ns a call on a site past every cache (a 16-type probe:
   2.0–2.3 ms a round against gc's 0.38). In the profile, argument
   profiling is ~10 % and the receiver adaptation ~11 %; the rest is the
   call sequence itself.
2. The volatile fields `GoType.laidOut` and `under`, `Method.target` and
   `GoContext.current` were read on compiled paths (and `zeroRefs`, a plain
   array, was published without a happens-before edge). These reads are barriers, as §8.10 found
   for `process`. A volatile-free upper bound (the fields made plain,
   unsafely, as a probe only) moved no suite program beyond noise
   (geomean ×0.996 against master). These reads therefore cost nothing
   measurable today. The lane removed them anyway, for the memory-model
   fixes and for the S3 rule below that keeps them out.

**Changes.**
1. *An interface inline cache of 8 entries* (`Calls.IfaceDispatch.CACHE_LIMIT`,
   TruffleRuby's dispatch limit). A site with up to 8 dynamic types inlines
   each callee behind a type check. Past 8 it stays megamorphic as before.
   A library site sees the union of the program's types, so 3 was too few
   for `io.Writer`-like interfaces.
2. *Lazily initialized type state without volatile reads.*
   - `GoType`'s layout is an immutable `Layout` record and a struct field's
     offsets are an immutable `Offsets` record on the field, set when its
     struct is laid out. Both are read with plain loads; a racy read sees
     null or the whole record, by final-field semantics. They replace a
     volatile flag over mutable ints, under which an offset read through
     a `Field` had no happens-before edge to its writer.
   - `under` and `zeroRefs` (also a record now) are plain fields, and so
     are `Method.target` and `GoContext.current`.
   - None of these fields is `@CompilationFinal`: a folded null would send
     compiled code to the synchronized slow path on every execution.
   - A defined type's gc layout facts are recorded once and compared on
     every later mention.
3. *`NodeConventions` S3*: code reachable by partial evaluation must not
   read a volatile field. It ships with a planted violation and has no
   allowlist entry. Its blind spots are VarHandle volatile access modes
   (on compiled paths only the Go atomics intrinsics use them, by design)
   and reads inside JDK classes.

**Tried and dropped.**
- The function-value `Dispatch` cache at 8 as well: geomean ×0.941 against
  ×0.936 with only the interface cache, and `workerpool` +25 % (3 reps).
  No program needs it.
- `Method.target` in an immutable holder record: ifacemega16 +5 % (5 reps:
  2.39–2.41 ms against 2.27–2.29 for a plain field and 2.26–2.27 for the
  volatile one). The plain field is safe because the target reaches its
  root through a final field.

**Result.** The lane's tip against master over the whole suite:
interleaved, 3 reps, load 10 → 20, benchmarks run without the gate lock.

| ms, best round | gc | master | lane | lane/master | lane ×gc |
|---|---:|---:|---:|---:|---:|
| `ifacemega` | 0.380 | 2.253 | 0.423 | 0.19 | 1.11 |
| `ifacemega16` (new) | 0.380 | 2.261 | 2.27 | 1.00 | 5.97 |
| geomean, 28 programs | | | | 0.940 (median 0.961) | 1.21 → 1.14 |

The other 27 programs are within −5 % … +4 % on the best round (`matmul`
×0.95 best, ×1.03 median). Those above +2 %
(`bytesops` 1.04, `nbody` 1.03, `sliceappend` 1.03, `mutex` 1.03) measured
×0.997, 1.012, 1.004 and 1.020 in a 5-rep rerun against master, so they
are noise. `ifacemega16`'s lane figure is the 5-rep A/B of the final
`Method.target`. The realistic programs (§8, 3 reps, and 20 s windows for
`jsonrt`, `tmplrender`, `reqpipe` and `regexscan`) did not move beyond
their noise: in the 5 s windows best round ×0.82–1.07 (these programs
are still warming up there, and `jsonrt`'s and `reqpipe`'s medians move
±30 % between reps of one jar); in the 20 s windows ×0.95–1.02.

**Guards.**
- [peguard](../../test/jit/peguard/main.go) `guardIface8`: an 8-type
  interface site in a hot loop must be allocation-free when compiled (the
  smallest of 5 windows: BUG-0400). The plant `graalgo.go.ifaceCacheLimit=7`
  must make it allocate while `guardValues` stays allocation-free. Every
  allocation plant's failing guard must also have compiled.
- [iface_cache_growth.go](../../test/m1a/programs/iface_cache_growth.go)
  (m1a, gc as the oracle) grows two sites one type at a time past the
  cache, through every receiver kind: read-only and writing value
  receivers, large arrays, pointers, embedded values and pointers, a nil
  pointer receiver, and a promoted method through a nil embedded pointer
  that panics.
- `NodeConventions` S3 (above), with `Fixtures.ReadsVolatile` as its plant.

**Next.**
- A megamorphic site still costs ~6–7 ns a call (`ifacemega16` 6× gc): the
  `Object[]` calling convention, argument profiling and the indirect call
  (§5 item 4). Candidates are a per-site hashed cache of direct calls
  keyed by type id, and a receiver adaptation that the itab precomputes.
- `striter`'s rune loop (`StrDecode`) is 2.4× gc; `bytesops` 2×,
  `chanpingpong` 2×, `strbuild` and `structs` 2.2×.

### 8.12 Lane perf-next3 (2026-12-12): byte-load combining, dead slots in `goto` bodies

**Baseline.** Master `93588ae02`, the realistic programs in 20 s windows
(2 reps, interleaved; load 5 → 15). graalgo ran at `nice -n 19` and gc at
0, without the gate lock. Best round ×gc: `regexscan` 6.2, `jsonrt` 4.4,
`tmplrender` 4.5, `deflate` 4.4, `reqpipe` 3.5, `textproc` 1.3. The
lane took these instead of the micro-benchmarks, because a server is made
of them.

**Diagnosis** (§16 order: cpusampler after warm-up, then probes, then
graph dumps of the probe).
1. `deflate`: 55 % of the self time is `loadLE64`, compress/flate's
   `binary.LittleEndian.Uint64` shape: eight byte loads, eight bounds
   checks, shifts and ORs. A probe of that loop was 2.3× gc, and the same
   loop with two byte loads ran at parity. gc compiles the shape to one
   8-byte load (its `generic.rules` load combining). Graal does not
   combine loads from a `byte[]`.
2. `regexscan`: 69 % of the samples are `bitState.shouldVisit`, but a
   probe of `shouldVisit` alone ran at parity (0.28 ms vs gc 0.30). The
   sampler charges a callee's entry poll as its self time. The real cost
   is in `backtrack`, a `goto` loop. A probe of that shape (`gotovm`) was
   7.9× gc. Its graph after partial escape analysis held 14 allocations:
   - `p := &prog[pc]` and job values were materialized at the jump. Any
     function with a `goto` skipped dead-slot clearing (§8.3), so a slot
     still held the previous pass's object when control merged at the
     label. A loop body's locals were not cleared before `continue`
     either.
   - `append` of a struct literal copied the element's arrays
     (`Flat.store`'s `arraycopy` of a virtual array materializes it).
   - The `Slice` header written into a struct field each time
     (representation-inherent: below).
3. `rx` allocates ~2.8 KB per `FindStringSubmatch`: `Slice` headers
   43 %, `Str` 28 %, call argument arrays 17 % (JFR allocation samples).

**Changes.**
1. *Load combining* (`NodeFactory.wideLoad`, `Data.WideLoad`). An OR of
   2, 4 or 8 terms `T(b[k]) << s` becomes one node when all of these
   hold:
   - every term is a zero-extended `uint8` index of the same `[]byte` or
     string local, at constant indexes `k0 … k0+n-1`, each used once;
   - the shifts are `8·d` (little-endian) or `8·(n-1-d)` (big-endian);
   - the result type is at least `n` bytes wide.

   The node reads one word with `ByteArraySupport` when the operand
   holds `k0+n` bytes. Otherwise it runs the expression as written, so a
   short operand panics on the same first index. This covers
   `encoding/binary`'s `Uint16/32/64` in both byte orders and every hand
   copy of them (compress/flate, hash/crc, crypto, net). Stores
   (`PutUint*`) are not combined yet.
2. *Dead slots with `goto`*:
   - Label-free statement lists clear after each statement, as in any
     body.
   - A list with `goto` targets clears, at each jump to target `i`
     (`Ctl.GotoBlock`), the reference slots of the locals declared from
     `i` on, at any depth, and the nested-scope locals before `i`. None of
     them is live at the label: Go forbids jumping over a declaration
     into its scope.
   - A loop clears its body's declared reference slots after each pass,
     `continue` included (`NodeFactory.declaredRefSlots`).
3. *Struct `append` and composite-literal stores* copy element-wise
   (`Flat.storeFixed`), so a virtual literal stays virtual.

**Tried and dropped.**
- *No entry poll for a callee inlined into a compiled caller*
  (`inCompiledCode() && !inCompilationRoot()`): `rx` −5 % (0.66 →
  0.63 ms). It broke the strip bound of §8.10, where a call counted as
  bounded work because its callee polled at entry. §8.13 adopted it with
  the bound restored.
- *ParallelGC instead of G1*: `rx` 0.676/0.681 ms against 0.665/0.664 ms.
  No gain.

**Result.** Probes (best round, ms, interleaved with master's jar):

| probe | gc | master | lane |
|---|---:|---:|---:|
| `le64` (deflate's `loadLE64` loop) | 0.219 | 0.505 | 0.158 |
| `gotovm` (regexp backtracker shape) | 0.362 | 2.32 | 1.87 |
| `structvm` (struct `append` in a loop) | 0.403 | 1.53 | 1.14 |
| `rx` (`regexp` `FindStringSubmatch`) | 0.141 | 0.75 | 0.66 |

Realistic programs (20 s windows, 2 reps, interleaved, load 4.7 → 3.8):

| ms, best round | gc | master | lane | lane/master | lane ×gc |
|---|---:|---:|---:|---:|---:|
| `deflate` | 7.75 | 29.75 | 22.26 | 0.75 | 2.9 |
| `regexscan` | 2.02 | 12.65 | 11.12 | 0.88 | 5.5 |
| `reqpipe` | 1.43 | 5.11 | 4.98 | 0.97 | 3.5 |
| `jsonrt` | 2.12 | 9.11 | 9.16 | 1.01 | 4.3 |
| `tmplrender` | 2.13 | 9.55 | 9.55 | 1.00 | 4.5 |
| `textproc` | 4.38 | 6.79 | 6.81 | 1.00 | 1.6 |

The whole suite (29 programs, 2 reps, interleaved, load 2.8 → 7.4):
geomean best round lane/master 0.991 (median 1.008), ×gc 1.21 → 1.20.
`nbody` improved by 24 % (7.83 → 5.92 ms, 1.64× → 1.24× gc; 5 reps:
7.80 → 5.93). Its two pointer locals across the inner loop (§8.8's
leftover) are now cleared at the back-edge. `chanpingpong` was 0.90,
within its noise. The programs above +2 % were rerun with 5–7 reps:
- `fib` measured ×0.995 and `strconv` ×1.013.
- `ifacemega` (+5–7 %) and `ifacepoly` (+5–8 %) are a harness artifact.
  The same jar measured 0.420 ms best in suite.py's default `graalgo`
  leg and 0.350 ms in a `--gg-jar` leg (medians 0.444 and 0.434).
  `--gg-jar` legs of the lane's and master's jars measured 0.389 and
  0.394. When an A/B has a program near 1×, put both jars in `--gg-jar`
  legs.

**Guards.**
- [peguard](../../test/jit/peguard/main.go):
  - `guardGoto` (a `goto` loop holding `&prog[pc]` and a struct value
    per pass) and `guardCont` (a loop body left by `continue`) must be
    allocation-free when compiled (smallest of 5 windows: BUG-0400), and
    must allocate under the plant `graalgo.go.keepDeadSlots`.
  - On master both allocate 7–10 MB per 100 runs.
  - `guardWide` (`binary.LittleEndian/BigEndian.Uint64` in a loop): its
    Tier 2 root compilation must be at most 4/5 of the size of the one
    compiled with the plant `graalgo.go.noWideLoads` (measured 306 against
    421 nodes). Both compilations are synchronous and deterministic, and
    use the same flags apart from the plant.
- The allocation guards' instrument (BUG-0470). `runtime.ReadMemStats`
  allocated ~20 KB on the JVM side before it read `TotalAlloc`, so every
  window started with most of `guardPtrs`' 25.6 KB bound already used, and
  a pre-land at load 14 failed it. `TotalAlloc` now leaves that allocation
  out, which brings the floor down to 7–8.5 KB (the Go-side `MemStats`
  value). peguard checks the floor is under 12 KB; it was over on master.
- [WideLoadTest](../../internal/backend/truffle/src/test/java/graalgo/go/nodes/WideLoadTest.java):
  20,000 seeded cases of slices and strings at random offsets, lengths,
  start indexes, widths and byte orders, checked against a bytewise
  reference. The fallback must run exactly when the operand is short.
- [wide_loads.go](../../test/m1a/programs/wide_loads.go) (m1a, gc as the
  oracle): every width and byte order, signed and wider results, strings,
  shuffled terms, a captured slice, near misses that must not combine,
  and the panics of short operands.
- [goto_slots.go](../../test/m1a/programs/goto_slots.go) (m1a, gc as the
  oracle): a backtracker, locals before and after a label, closures and
  pointers across backward jumps, re-entered loops, `continue` and
  labeled `continue`, clause locals (`switch`, type switch, `select`),
  `defer`, and a three-clause loop's per-iteration copy of its variable
  beside a captured body local. Clearing the locals
  declared before a target fails it.

**Next.**
- *Slice and string headers in struct fields.* Storing a `[]T` or a
  `string` into a field allocates a `Slice` or `Str` each time: 71 % of
  `rx`'s bytes. Flattening the header into the `Flat`'s slots (pointer in
  `refs`, offset/len/cap in `prims`) would remove the allocation. It is
  the next structural item for `regexp`, `bufio`, `bytes.Buffer` and
  `strings.Builder`.
- Store combining for `PutUint*` (gc's rules combine stores too).
- `Ctl.Repeat.stripLength` also counts a `WideLoad`'s fallback tree,
  which compiled code does not run. Strips of loops with combined loads
  are therefore shorter than they need to be. This is conservative, but
  not free.
- `jsonrt` and `tmplrender` (4.3–4.5×) are dominated by `reflect` and the
  `encoding/json` arshalers' closures (`makeStringArshaler.func2` 26 %).
  Their cost is the calls themselves (§5 item 4).

### 8.13 Lane perf-next4 (2026-12-12): polls on compiled paths

**Baseline.** Master `e6197c602`, the realistic programs in 20 s windows
(2 reps, interleaved; load 17 → 20, without the gate lock). Best round
×gc: `regexscan` 5.5, `tmplrender` 4.5, `jsonrt` 4.3, `deflate` 3.7,
`reqpipe` 3.4, `textproc` 1.4.

**Diagnosis** (§16 order; JFR execution samples, which attribute to
nodes, then the cpusampler).
1. The entry poll of an inlined callee (`FuncRoot.pollEntry`,
   `SchedulerCore.pollEpoch`, `countCall`) is 10–14 % of the self time of
   `jsonrt`, `reqpipe`, `tmplrender` and `regexscan`. The cost is not the
   load: the poll's volatile read is a memory barrier, so the compiler
   cannot share loads across an inlined call.
2. In `regexscan`, `GotoBlock` (the backtracker's `goto` loop) is 35 % of
   the samples, and its poll at every jump 12 %. That poll also kept
   partial escape analysis from keeping the pass's values virtual (§8.12's
   `guardGoto`).
3. `PtrConvCache.generic` → `PtrConv.isIdentity` → `GoType.startsWith` is
   7–14 % of the `reflect`-heavy programs. Their identity check was not the
   cost (below).
4. The call sequence of calls that stay calls
   (`OptimizedDirectCallNode.call`, `doInvoke`) is ~10 % (§5 item 4).

**Changes.**
1. *No entry poll in an inlined callee* (`Calls.FuncRoot`; HotSpot polls
   no inlined method either). The entry polls as a compilation root and in
   the interpreter. Inlined, it polls only when its body does sized work
   (`Ctl.SizedWork`: a copy, an append, a concatenation). What the entry
   poll bounded stays bounded:
   - a recursion cycle leaves the compilation at the call it does not
     inline, whose callee polls;
   - the callee's loops poll themselves;
   - a loop strip charges each Go call `Ctl.Repeat.CALL_NODES` = 32
     (`STRIP_NODES / STRIP_MAX`), so a strip runs at most `STRIP_MAX`
     calls. Their own inlined callees are not charged. A strip's
     unpolled work is therefore up to `STRIP_MAX` times the inlined call
     tree's straight-line code (bounded by the inlining budget), plus the
     iterations its loops run short of a strip of their own, and the
     unmarked work of Next (string comparisons, string-key hashing). That is
     the bound a loop nested in place already had (§8.10).
   - an intrinsic whose work grows with an operand is marked `+sized` in
     [registry.txt](../../internal/toolexec/intrinsics/registry.txt)
     (`bytealg`, `memequal`/`memhash`, `typedmemmove`, `math/big`'s vector
     ops, `crc32`, `runtime.callers`, …) and polls at its own entry, since
     its inlined Go wrapper (`bytes.IndexByte`, `strings.Compare`) no longer
     does. `TestSizedSlices` requires every entry that takes a slice to be
     `+sized` or listed with the reason its work is constant; entries whose
     work grows with a string or map operand are marked by review only
     (string-keyed map access is not: Next);
   - a function's defer chain (`DeferRoot`) polls once per record.
2. *A goto loop polls once per strip of backward jumps* (`Ctl.GotoBlock`):
   the strip is `stripOf` the block's weight, as for a loop
   (`Repeat.weight`). Each statement runs at most once between two
   backward jumps, so the strip bound is a loop's. Forward jumps do not
   poll. The interpreter polls at every backward jump. The count lives in
   a frame slot (`NodeFactory` allocates a `tempLong`), so a block
   re-entered by an enclosing loop continues its strip.

**Tried and dropped.**
- *The goto counter as a Java local.* Under `MERGE_EXPLODE` it is a
  partial-evaluation constant that changes at every jump, so the
  explosion never merges ("too many loop explosion iterations"):
  `regexscan` became 20–30× slower and `backtrack` failed to compile.
  Laundering the local through a non-final field fails the same way.
- *`CALL_NODES` = 256* (a strip of at most 128 calls). `deflate` lost
  5–10 % (5 reps, load 20–30: best 23.0 ms with a charge of 1, 23.6 with
  32, 26–30 with 256, master 23.7). 32 measured as 1.
- *An inline identity check in `PtrConvCache`* (the `isIdentity` path of
  diagnosis 3, before the generic plan): no measurable gain.

**Result.** Realistic programs (best round, ms, 20 s windows, 3 reps,
interleaved, both jars as `--gg-jar` legs, load 22 → 23, without the
gate lock). The baseline jar is master with this lane's intrinsic registry
(a bundle carries the registry's hash, and `+sized` changes it):

| ms, best round | gc | master | lane | lane/master | median lane/master | lane ×gc |
|---|---:|---:|---:|---:|---:|---:|
| `regexscan` | 2.06 | 11.67 | 9.79 | 0.84 | 0.88 | 4.8 |
| `jsonrt` | 2.18 | 9.87 | 9.19 | 0.93 | 0.97 | 4.2 |
| `tmplrender` | 2.15 | 9.85 | 9.63 | 0.98 | 0.79 | 4.5 |
| `reqpipe` | 1.47 | 5.35 | 4.57 | 0.85 | 1.04 | 3.1 |
| `deflate` | 7.89 | 25.57 | 26.96 | 1.05 | 0.92 | 3.4 |
| `textproc` | 4.10 | 7.21 | 6.94 | 0.96 | 1.00 | 1.7 |

`deflate`'s best round is within its noise at this load (median 0.92; the
CALL_NODES sweep at 5 reps put 32 level with master: 23.6 against 23.7 ms).

The whole suite (29 programs, 3 reps, interleaved, both jars as
`--gg-jar` legs, load 23 → 27): geomean lane/master 0.987 best round,
0.947 median. Above +5 % on the best round: `ifacesplit` (0.04 ms; median
1.09), `ifacemega` (median 0.95) and `mapstr` (1.05; median 1.23); all
three are under 1 ms per run, at a load of 23–27.

**Guards.**
- [peguard](../../test/jit/peguard/main.go):
  - `guardPoll` (a loop over a chain of four inlined callees): its Tier 2
    graph must be at most 4/5 of the one compiled with the plant
    `graalgo.go.pollInlined` (measured 232 against 521 nodes).
  - `guardJumps` (a `goto` loop taking forward jumps): at most 4/5 of the
    graph with `graalgo.go.gotoPolls=all`, a poll at every jump (193
    against 341).
  - `guardGoto` must not allocate even under `graalgo.go.keepDeadSlots`:
    with the strip, only the poll's rare path materializes the kept slot's
    values. With `graalgo.go.gotoPolls=back` as well (a poll at every
    backward jump, the strip lost) it allocates, so the check can fail.
- [EntryPollTest](../../internal/backend/truffle/src/test/java/graalgo/go/nodes/EntryPollTest.java):
  which bodies poll when inlined, and over seeded random loop bodies and
  goto blocks (calls, sized work, assignments) a strip runs at most
  `STRIP_NODES` of its own node executions, `STRIP_MAX` calls and 16 sized
  operations, whatever a call is charged; and a small body's strip runs more
  than `STRIP_MAX/8` calls (a charge of 256 fails it).
- `TestSized` (internal/toolexec/intrinsics): a `+sized` entry's root polls
  at entry, no other does, and the registry hash covers the bit.
- [preempt_spin.go](../../test/m1r/programs/preempt_spin.go): at
  `GOMAXPROCS(1)`, spinners in a goto loop, in a loop over inlined calls,
  and in one over inlined callees that copy. It checks liveness only: a
  missing poll hangs it, a longer unpolled stretch does not.
- [poll_paths.go](../../test/m1r/programs/poll_paths.go) (gc as the
  oracle): goto loops past many strips, re-entered, recursive and left by
  a recovered panic; inlined callees that call, defer, recover, copy and
  append; wrappers of sized intrinsics in a hot loop; a defer chain built
  in a loop, with a range-over-func body; goroutines handing off at
  `GOMAXPROCS(1)`, the defer chain and the intrinsics beside a CPU-bound
  goroutine, so their polls may yield (at quantum expiry: `sized` very
  likely does, the defer chain by chance). It matches gc by default and under
  `CompileImmediately`.

**For the owner.** GG-SCHED-0007 (locked) names the poll sites as "loop
back-edges and function entries in the Truffle AST". Compiled code has
polled once per strip of back-edges since §8.10, and no longer polls at
inlined entries or forward jumps. A suggested rewording: "at poll sites
placed so that compiled code runs a bounded stretch between two polls
(loop strips, function entries outside inlined code, sized work)". The
requirement is locked, so the wording is the owner's decision.

**Next.**
- `PtrConvCache`: the conversion of a `reflect` pointer goes through
  `generic` → `isIdentity` → `GoType.startsWith` on megamorphic sites
  (7–14 % of `jsonrt`). A per-site type cache keyed on the descriptor
  would let the identity case fold.
- The call sequence of calls that stay calls (~10 %, §5 item 4).
- Slice and string headers in struct fields, and store combining for
  `PutUint*` (§8.12).
- String comparisons are not sized work (§8.10's gap, kept so that string
  `switch` strips do not collapse), nor is hashing a string key
  (`reflect.mapaccess_faststr` and its kin are not `+sized`). Since inlined
  callees do not poll at entry, a strip can run `STRIP_MAX` times those of
  its inlined call tree.
- A loop that ends before its strip does not poll on the way out
  (`stripWhile` returning on its condition, a `break`). An exit poll once
  the iterations since the last poll pass a threshold would tighten the
  bound above.
