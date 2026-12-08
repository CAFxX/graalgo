# P3-M3 `iface` corpus

Go programs exercising interface dispatch (ADR-0003), differential vs stock
gc 1.27.1.

## Programs

| Program | Covers |
|---|---|
| `if00_basic_dispatch.go` | value-receiver and pointer-receiver types through one interface; concrete passed where the interface is expected |
| `if01_multi_writer.go` | io.Writer-shaped (single-result) with 3 implementations; Fprintf-style compose-then-write |
| `if02_sort_iface.go` | sort.Interface, with the interface and the sort inlined; bimorphic call sites |
| `if03_error_iface.go` | custom error types, `Error()` dispatch, nil error in interface |
| `if04_assert_iface.go` | empty-interface boxing, type assertion to a non-empty interface (single and comma-ok), then dispatch |
| `if05_megamorphic.go` | ONE call site fed 4 distinct concrete types → PIC (limit 3) overflows into the megamorphic hash fallback |
| `if06_nil_panic.go` | nil interface method call → panic, exit 2 |
| `if07_typed_nil.go` | typed nil (`(*Buf)(nil)`) in a Writer → method runs with nil receiver |
| `if08_embedded_promotion.go` | `struct{ *Buf }` satisfying Writer purely by promotion (receiver adaptation via the wire `index` path); value-embedding + value-receiver promotion |
| `if09_iface_embedding.go` | `interface{ Writer; Closer }` — flattened embedded method set |
| `if10_iface_param.go` | interface-typed parameters: concrete arg to a plain function (factory adaptation) and to an interface method (P3 builder replica) |

Programs are single-goroutine.
