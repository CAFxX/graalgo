# ADR-0024 — Processors with local run queues replace the drainer

**Date:** 2026-12-06
**Status:** accepted (lane perf-sched, perf gap #2 of
[performance.md](../../arch/performance.md) §8.4). Supersedes the drainer
parts of [ADR-0016](ADR-0016-direct-handoff.md) (handoff tokens, handoff
spin) and decision 1 of [ADR-0018](ADR-0018-carrier-goroutines.md) (the
drainer's admission above one FIFO carrier queue). Requirements: the drainer-worded texts of `GG-SCHED-0001`, `GG-SCHED-0002`,
`GG-SCHED-0003`, `GG-WAKE-0001`, `GG-WAKE-0003` and `GG-FAIR-0003` were superseded
(`req supersede`, then `req lock`; lane sched-followup, maintainer-approved) by
[GG-SCHED-0007 to 0009, GG-WAKE-0004 and 0005, GG-FAIR-0004](#requirements). The
Go-visible obligations they carry hold unchanged.
**Scope:** `graalgo.sched` (`SchedulerCore`, `Carriers`, `Procs`, `P`,
`GoroutineHandle`; `Drainer` and `ResumeToken` deleted), SPEC §3.5.

## Context

`goroutines` ran 25–33× gc, `chanpingpong` 4.5×, `workerpool` 6–10×
(§8.4). Every goroutine lifecycle sent ~4 boxed tokens (INIT, PARKED,
UNPARK, EXIT; RESUME, HANDOFF) through one `graalgo-drainer` platform
thread that routed them under a lock into `HashMap`/`HashSet` records and
admitted goroutines one at a time: 3.8 µs per token, one core at 100 %, and
every wake a cross-thread hop. The drainer's job — at most `cap` goroutines
running, wake before new before preempted, no lost wake-up, deadlock
detection — is what gc does with processors (Ps) and no central thread.

## Decision

1. **Processors.** The scheduler owns `ncpu` Ps; the first `cap =
   min(GOMAXPROCS, ncpu)` are usable. Running Go code requires holding a P:
   a carrier holds one while it runs continuations (carrier mode); a
   goroutine's own thread holds one while it runs (thread mode); a P is
   held by at most one thread. So the cap is structural — no counter to
   assert — and the per-goroutine path touches no shared word.
2. **Run queues (gc's).** Per P: `runnext` (one slot, owner-only) and a
   bounded 256-entry ring (owner pushes at the tail, owner and thieves take
   at the head by CAS). One global FIFO (intrusive list under the scheduler
   lock). A goroutine readied by a goroutine goes to its P's `runnext` (the
   previous one moves to the ring tail); a new goroutine to the spawner's
   ring tail; external wakes (timers, netpoller, other threads), quantum
   expiry, `Gosched`, `ioExit` without an idle P and ring overflow (half
   the ring) to the global queue.
3. **Scheduling order.** A P runs `runnext` (inheriting the remaining
   slice), then its ring, then the global queue (a batch), then steals half
   of another P's ring; every 61st pick takes the global queue first. Wake
   > new > preempted holds per P, and nothing waits behind an unbounded
   stream (the 1/61 global check, bounded rings).
4. **Wake-up protocol.** Park/unpark is a per-goroutine permit plus a
   status (`RUNNING, PARKING, WAITING, RUNNABLE, YIELDING, SYSCALL, DEAD`), both in
   one atomic word; one CAS `WAITING`-with-permit `→ RUNNABLE` decides who
   enqueues and consumes the permit. One word because `WAITING` recurs: a
   CAS on the status alone let a waker or carrier that read the permit and
   then stalled enqueue the goroutine's *next* wait (BUG-0350). Work placed where another P
   could run it calls `wakep`: an idle P goes to a *spinning* carrier
   (at most one new spinner at a time, gc's `nmspinning`); a spinner that
   finds nothing gives its P back, decrements the spinner count and then
   re-checks every queue (Dekker against the pusher's push-then-check); only
   a carrier that was spinning re-checks and spins again, so spinners stay
   within findRunnable's bound (half the busy Ps, BUG-0307). A yield's
   global put wakes a P too (gc `goschedImpl`, BUG-0302). The park contract
   (gc `gopark`/`goready`): a goroutine registers its wait where exactly
   one waker finds it, then parks; the waker unparks exactly once, and a
   park never returns spuriously — a second unpark while the permit is
   pending fails fast (BUG-0303). A failed carrier start gives the P back
   idle and requeues the goroutine it was to run (BUG-0304/0305).
5. **Goroutines that cannot unmount** (thread mode; a pinned park, an
   `ioEnter`…`ioExit` bracket or a pinned yield in carrier mode) wait
   *bound* to their thread: they release their P (`handoffP`: the P keeps
   running other work on another carrier) and are queued as bound; the P
   that dequeues one *grants* itself to it (publish, then unpark) and its
   carrier looks for another P. The grant is a handshake (CAS on the
   waiter's slot): a waiter that unwinds (teardown, cancellation) abandons
   it first, so a P is never handed to a goroutine that is gone. `ioExit`
   takes an idle P directly when one exists and the process is not
   exiting. A P released or retired after a `GOMAXPROCS` change re-reads
   the cap under the lock: above it the P retires, below it it idles.
6. **Deadlock detection (gc `checkdead`)** runs on a watcher thread
   (`graalgo-checkdead`, started with the main goroutine), requested —
   without a lock, never blocking — by the thread that makes the last held
   P idle and by the timer heap when it retires its last timer: no P held,
   no queued work, every live goroutine `WAITING` with no permit and not
   netpoller-wakeable, no timer pending; the timer probe is bracketed by
   two reads of a P-acquisition epoch so a goroutine that ran in between
   (and may have armed a timer) voids the check. On its own thread the
   check never takes the timer heap's lock or prints under a caller's.
7. **Deleted:** `Drainer`, `ResumeToken`, the park generations
   (`armed`/`acked`), the handoff tokens, flag and spin, `freeSlots`. The
   direct handoff of ADR-0016 is `runnext`; its 20 µs flush window stays,
   restarted by every new occupant, and a handoff wake makes the waker
   thread's next poll full, so the window does not wait for the next poll
   tick (BUG-0301).

## Alternatives

- **Batch the drainer's tokens per carrier** (flush on idle): keeps one
  serial consumer and the lock; halves the token cost at best, and the
  wake latency of a batch is worse. Rejected.
- **Carriers on one shared MPMC queue, cap = carrier count** (no local
  queues): simplest, but one contended head/tail for every wake and spawn
  and no `runnext` locality; and thread mode would still need an admission
  queue. Rejected for gc's structure, which serves both modes.
- **`ForkJoinPool` as the carrier pool** (Loom's own): no GOMAXPROCS
  control, no wake/new/preempted order, no deadlock detection, no
  `runnext`. Rejected (GG-0074 already treats it as untrusted).

## Invariants

| Invariant | Mechanism | Test |
|---|---|---|
| Go code runs only on a thread holding a P; ≤ `cap` such threads | P ownership; `Procs.acquireIdle` only hands out ids `< cap`; `GOMAXPROCS` lowering retires excess Ps at their next schedule point | `SchedulerCoreTest` (cap under load, GOMAXPROCS toggling), `PQueueTest` (release above / retire below a changed cap), `IoSlotsTest`, `CarriersTest`; pin-smoke runs them in thread mode |
| No lost wake-up, no spurious one | permit + status in one word, the claim CAS requires the permit (BUG-0350: `SchedulerCoreTest` every interleaving of two waits); parker re-reads the permit after publishing `WAITING`; bound waiters re-read the grant before parking (BUG-0191) | `WakeupRaceStressTest`, `SchedulerCoreTest` unpark-before-park, `CarriersTest` (BUG-0050/0055/0056/0191 forced interleavings), torture battery |
| No runnable goroutine stranded while a P idles (beyond its P holder's next schedule point: a busy P's ring may wait for its holder, as in gc) | push-then-`wakep` vs spinner's release-then-recheck (both sequentially consistent); a yield wakes a P; a failed carrier start loses no P or goroutine (and while the program ends, a refused start is absorbed) | `PQueueTest` (handshake under every interleaving the threads produce, refused starts, spinner bound), `SchedulerCoreTest.testYieldWakesAnIdleP`; every differential gate (a stranded goroutine hangs its program) |
| A park returns only for its own wait's one unpark | waker unparks once per registered wait; a second unpark with the permit pending fails fast (teardown exempt) | `SchedulerCoreTest.testSecondUnparkForOneWaitFailsFast`, `TimerTest` (a failing wake neither kills the timer thread nor goes unreported) |
| Ring never loses or duplicates an entry | owner-only tail; head CAS; thief copies before its CAS | `PQueueTest` model and steal properties (printed seed) |
| Wake > new > preempted; no starvation | `runnext`, ring FIFO, global FIFO, 1/61 global check; a deferred wake leaves `runnext` at the waker's first poll after 20 µs | `PQueueTest` pick order against a model and runnext replacement; `SchedulerCoreTest` quantum, Gosched and deferred-wake flush tests |
| Deadlock reported iff all user goroutines wait with no timer, I/O or netpoller wake possible | `checkdead` on the last idle P and on timer retirement, epoch-bracketed timer probe | `PQueueTest.testQuiescenceEpochSeesAcquisitionsAndWork`, `LifecycleTest`, m1a/m1r deadlock programs; `IoSlotsTest` (exit inside `ioEnter`…`ioExit` is a crash) |
| Process exit stops scheduling; terminate unwinds every goroutine | no dispatch while exiting unless terminated; bound waits throw on `terminated` | `LifecycleTest`, `TeardownContextTest`, `CarriersTest` teardown tests (a bound waiter at GOMAXPROCS=1 keeps the P) |
| Cancellation reaches every blocked thread (playbook §10) | idle carriers and bound waits are Truffle-blocked | `TeardownContextTest`, pin-smoke |

## Requirements

Superseded (same parents; the texts live in `requirements/`, the verification
plans name the tests above):

| Old | New | Title |
|---|---|---|
| `GG-SCHED-0001` | GG-SCHED-0007 | Quantum yield on Safepoint.poll expiry: the yield goes to the global queue's tail (or keeps the P with a fresh slice when nothing else could run); a pinned section never yields (BUG-0270) |
| `GG-SCHED-0002` | GG-SCHED-0008 | Processor run queues: 256-entry ring, `runnext`, one global FIFO, order, 1/61 global check, no central thread |
| `GG-SCHED-0003` | GG-SCHED-0009 | In-flight cap equals GOMAXPROCS: P ownership, ids below the cap, retirement at the next decision |
| `GG-WAKE-0001` | GG-WAKE-0004 | Park/unpark pairing safety: permit plus status, enqueue by the `WAITING` to `RUNNABLE` CAS, publish before re-reading the permit |
| `GG-WAKE-0003` | GG-WAKE-0005 | Wake and spawn placement: `runnext` (20 us handoff window), spawner's ring tail, global queue for outside wakes, `wakep` |
| `GG-FAIR-0003` | GG-FAIR-0004 | Starvation freedom at scale: FIFO queues, global tail for preempted work, 1/61 global check, inherited slice; the 10,000-spinner probe |

Review against the code corrected the first proposal in three places: the
`runnext` wake moves to the ring after the 20 us handoff window
(`SchedulerCore.pollIfGoroutine`), a parker's own re-check of a permit that
arrived while it was `PARKING` also enqueues (`Carriers.run`), and the cap is
`min(GOMAXPROCS, ncpu)` with retirement at the holder's next decision *or
quantum poll*.

## Consequences

- No scheduler thread; a wake by a running goroutine is a field write on
  its own P. Measurements: [performance.md](../../arch/performance.md) §8.5.
- The scheduling order differs from the drainer's global lanes (per-P
  order, stealing): Go specifies none; the differential gates compare
  outputs that do not depend on it.
- Revisit if a workload shows global-queue lock contention (external
  wakes at high rate: a netpoller storm) — gc's answer is the same lock.
