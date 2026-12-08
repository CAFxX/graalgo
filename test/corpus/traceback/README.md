# P3-M4 traceback corpus

Go programs exercising panic stack rendering (GG-0020), differential
vs stock gc 1.27.1.

## Programs

| Program | Covers |
|---|---|
| `tb00_simple.go` | Single-frame panic: message, `goroutine 1 [running]`, `main.main()`, file:line |
| `tb01_nested.go` | 4-deep call chain: every frame at gc's line numbers (call sites) |
| `tb02_values.go` | Panic with a formatted struct value: `panic: code=42 msg=broken` |
| `tb03_defer.go` | Deferred call runs before the panic trace; trace still complete |

The import-free ones run in `make test-m1a`, the rest in `make stdlib-gate`.
