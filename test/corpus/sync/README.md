# P3-M2b `sync` corpus

Go programs exercising `sync` (ADR-0002), differential vs stock gc 1.27.1.

## Programs

| Program | Covers |
|---|---|
| `sy00_construction.go` | all construction forms (`var`, `:=`, `&`, `new`), package-level var, `defer` + `syncop` |
| `sy01_mutex_exclusion.go` | 32 goroutines × 1000 increments; exact final counter |
| `sy02_mutex_defer.go` | deferred unlock across goroutines |
| `sy03_mutex_unlock_misuse.go` | unlock-of-unlocked: gc's fatal error |
| `sy04_rwmutex.go` | 16 readers × 500 + 2 writers × 100; exact value, no torn reads |
| `sy05_rwmutex_runlock_misuse.go` | RUnlock-of-unlocked: gc's fatal error |
| `sy06_waitgroup.go` | 50 workers + `Wait`; exact count |
| `sy07_waitgroup_reuse.go` | `Add`/`Done`/`Wait` reuse across 3 rounds |
| `sy08_waitgroup_negative.go` | negative counter: `panic: sync: negative WaitGroup counter` (full gc parity) |
| `sy09_waitgroup_zero_wait.go` | zero-counter `Wait` returns immediately |
| `sy10_once.go` | 32 racers; exactly-once + no re-run |
| `sy11_once_panic_done.go` | panicking `Do` func counts as done; panic propagates and is recoverable |
| `sy12_defer_recv_reassign.go` | `defer m.Unlock()` uses `&m`: reassigned receiver unlocks the current (unlocked) object → misuse panic |
