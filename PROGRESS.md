# PROGRESS.md — real-nethttp lane

**Lane:** real-nethttp (real Go 1.27.1 `net/http`, no bridges)
**Worktree:** `~/workspace/worktrees/graalgo/real-nethttp`
**Branch:** `wt/f7467b85-7da6-4da0-b9ec-94631a60dafe/real-nethttp`
**Updated:** 2026-10-15 ~23:00 UTC

## Goal
Make the REAL Go stdlib `net/http` package compile and run under graalgo.
No synthetic net/http, no special-casing. This is the path to the Caddy HTTP demo.

## Current status
Driving the export-probe loop: `gofrontend test/corpus/wave3/net/http/00_pipe_roundtrip.go`
must export clean. Each cycle surfaces one gap; fixes are general mechanisms.

**Export progress (as of tip 3e71fe56):**
- `net/http/internal/http2` type-checks (past `strings.SplitSeq`, `tls.ConnectionState`,
  `tls.Dialer`, `net.Dialer.DialContext`, `tls.Conn.NetConn` gaps).
- Now in `net/http/transport.go` → `golang.org/x/net/http/httpproxy`
  (past `net.IPNet.Contains` gap; export blocked on build-cache contention,
  retry pending).

## Commits this session (tip 9bf5b400)
1. `22fb52ba` — previous worker's nil-guards (committed after cleanup)
2. `d76c4794` — merged master 704932ce
3. `724c44e8` — `fmt.Append/Appendf/Appendln` exact signatures; `netFD.setDeadline`
4. `08a1bf38` — `tls.Conn` deadline methods → `time.Time`
5. `bb49f5cf` + `8c06f907` — `mime/multipart` faithful types via generator
6. `32adf197` — blank `_` results in MR disk stubs
7. `1fcfc5bd` — `net.ErrClosed = poll.ErrNetClosing`
8. `c9a699e3` — `strings.SplitSeq` (iter.Seq)
9. `aa8ec37c` — `tls.ConnectionState` gc-faithful fields + `tls.Dialer`
10. `37bf6170` — `textproto.Reader` port (incl. linkname `readMIMEHeader`)
11. `9d605333` — `net.Dialer.DialContext` + linkname stub→provider alias mechanism
12. `47393f5a` — `validHeaderValueByte` gc-exact
13. `92f83ee3` — drop unused io import
14. `f4a07554` — `tls.Conn.NetConn`
15. `9bf5b400` — `net.IPNet.Contains` + `IPv4len/IPv6len`

## Key mechanisms added
- **Linkname stub→provider alias** (export.go): a `//go:linkname` consumer stub
  whose symbol resolves via `synthFuncIDs` aliases to the provider funcdecl.
  Calls lower to direct provider calls, enabling multi-result linkname targets
  (e.g. `net/textproto.readMIMEHeader`) via the pair convention. General, not
  package-keyed.
- **Range-over-func**: frontend exports it (emits "range" node); backend does NOT
  yet execute func operands. A frontend closure desugar would be incorrect for
  bodies containing `return` (e.g. cookie.go's readCookies). Backend
  implementation is the correct layer — tracked as runtime-phase work.

## Remaining
1. Continue export-probe loop until `00_pipe_roundtrip.go` exports clean.
2. Backend: range-over-func execution (RangeFuncNode or equivalent).
3. Backend: verify linkname alias calls dispatch correctly at runtime.
4. Run pipe leg via backend (`graalgo run`), differential vs gc 1.27.1.
5. Loopback legs (client+server).

## Notes
- No-bridges gate passes on all changes (edits to grandfathered synth files only,
  plus general mechanisms in export.go/mrdesugar_m5.go).
- Build contention: multiple lanes share the Go build cache; serialize heavy builds.
- Heartbeat updated regularly via `wt.py heartbeat`.
