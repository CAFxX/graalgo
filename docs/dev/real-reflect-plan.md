# Real Reflect Implementation Plan

Per Carlo's 2026-10-14 orders:
- Zero duplication of stdlib logic anywhere
- Real `reflect` package compiles unmodified; graalgo provides runtime hooks
- Do NOT reimplement reflect's logic — provide the low-level primitives it needs

## Architecture

The real `reflect` package accesses type info via:
1. `unsafe` casts on interface values → `*rtype` (CANNOT work on Truffle backend)
2. `internal/abi` types (pure Go, CAN compile)
3. 3 runtime linknames: `reflectcall`, `zeroVal`, `getStaticuint64s`

Strategy: compile real `reflect` + `internal/abi` unmodified. Provide runtime
hooks for the unsafe-based primitives via frontend interception (same mechanism
as existing `__reflect_*` intrinsics, but ONLY for the primitives — all logic
comes from real reflect).

## Phases

### Phase 1: `internal/abi` compilation
- [x] Probe real internal/abi under graalgo (2026-10-15): loads from GOROOT
      disk importer, but fails: `func FuncPCABI0 without body` — funcpc.go's
      two functions are gc compile intrinsics (asm-implemented). Everything
      else in the package is pure Go. Needed: frontend intrinsics
      `__abi_FuncPCABI0` / `__abi_FuncPCABIInternal` returning opaque stable
      func ids (used by reflect/makefunc.go, map.go race hooks, type.go
      embeddedIfaceMethStub).
- [x] Provide the two FuncPC* intrinsics (frontend + runtime) — 2026-10-15:
      frontend intercepts calls (`exportAbiFuncPCIntrinsic` → `abifuncpc`
      wire node); bodyless decls emit a synthesized funcdecl whose body is
      the wire node (dense func table, value position via normal func-value
      path); backend `AbiFuncPCNode` (p3abi) returns `FuncIds` registry ids
      (target-keyed, stable, non-zero; nil → 0). Verified: stability,
      distinctness, nil→0, value position, closure entry-PC semantics.
      Differential vs gc 1.27.1: probe (internal/abi FuncPCABIInternal on
      top-level func, closures, method value, value position) byte-identical
      2026-10-15. NOTE: gc panics on a nil func arg; graalgo returns 0 —
      deliberate, unreachable from real reflect (which never passes nil).
- [x] `&(*T)(unsafe.Pointer(t)).u` descriptor-downcast addressability
      (Type.Uncommon): `isAddressable` extended — unsafe.Pointer↔*T casts
      reinterpret (not copy), consistent with unsafefromptr/unsafetooptr.
- [x] Backend `ReflectTypes.readMethods` cycle fix: promoted-method wrapper
      signature now built from the WIRE signature, not `funcType.ins` —
      `func(t *Type) int` while building `*Type` is a true cycle and the
      shell has empty ins/outs (was: subList(1,0) crash).

### Phase 2: Type descriptor bridge
- [x] Runtime hook: construct `abi.Type` from graalgo's wire type table (via ReflectTypes)
- [x] Frontend: intercept `reflect.TypeOf` → runtime hook (already existed)
- [x] Frontend: intercept `reflect.ValueOf` → runtime hook (already existed)
- [x] Iter family: Type.Methods/Fields/Ins/Outs/CanSeq/CanSeq2, Value.Seq/Seq2/Methods/Fields (commit 7b02e11)
- [x] Type constructors: ArrayOf/SliceOf/MapOf/ChanOf/PtrTo (commit 7b02e11)
- [x] Type constructors: FuncOf, StructOf (slice-arg coercions in ReflectOpNode;
      Go-side validation mirrors gc panic messages; commit pending)
      Bugs fixed along the way (2026-10-15):
      - structOf token-index: newTok computed before promoteMethods appended
        wrapper func types -> struct landed at wrong index, typeString
        recursed forever. Fixed by reserving the index first.
      - basicSize(STRING) was 8, must be 16 (gc ABI) — field offsets/sizes.
      - reflectElem POINTER case: New(T).Elem() CCE'd on Cell-unwrapped
        referent (pre-existing, named structs too) — keep original handle.
      - zeroFor: nested struct fields were null — recursive zeroStruct.
      - invokeMakeFunc: result slice element read (was array cast).
- Differential: test/differential/corpus/47_reflect_funcof_structof/main.go
  byte-identical vs gc 1.27.1 (FuncOf/StructOf basics, panics, embedding
  promotion + calls, MakeFunc, New/Elem/Set, offsets/sizes/tags).

### Phase 3: Real reflect package (DESIGN, grounded 2026-10-15)
- [ ] Remove synthetic reflect, use real reflect source
- [ ] Keep interceptions ONLY for unsafe-based primitives
- [ ] All other reflect code runs unmodified

Design (empirically grounded):
1. `internal/abi` loads from GOROOT today; only blocker is the two
   FuncPC* compile intrinsics (Phase 1 finding above).
2. Cast interception point exists: `exportUnsafeConversion` in
   `internal/frontend/synth_unsafe.go` (`unsafefromptr`/`unsafetooptr`
   wire nodes). Scoped rule: inside packages reflect/internal-abi,
   `(*T)(unsafe.Pointer(x))` where T is a descriptor type lowers to a
   `__reflect_cast` intrinsic instead of the generic path.
3. Materialized descriptors: runtime keeps token -> materialized *abi.Type,
   allocated as the MOST-DERIVED Go struct (abi.StructType for structs,
   abi.FuncType for funcs, ...). Then `(*structType)(unsafe.Pointer(t))`
   is a valid downcast: unsafefromptr/unsafetooptr round-trip the same
   object (handle-based pointer model, UnsafeToPtrNode), and field reads
   go through the referent's most-derived descriptor. All pure-Go methods
   on *abi.Type (Kind, Elem, Field, ...) then work unmodified.
4. Interface-word reads: `*(*abi.EmptyInterface)(unsafe.Pointer(&i))` in
   abi.TypeOf -> intercept to (typeTok, data) from the graalgo `any`;
   materialize *abi.Type from the token (cached). NoEscape -> identity.
5. Value data path: real reflect's Value methods do `*(*T)(v.ptr)` loads,
   stores, and `add` pointer arithmetic on the DATA pointer (152
   unsafe.Pointer uses in value.go). These need memory primitives, not
   logic reimplementation: typed load/store through unsafe.Pointer +
   add. Enumerate the pattern set; each becomes an intrinsic. The TYPE
   side (all of type.go) needs no value-memory support.
6. Linknames (Phase 4): runtime.reflectcall (Value.Call),
   runtime.zeroVal, runtime.getStaticuint64s.

NOT pursued: real gc-layout flat memory for descriptors (backend has no
flat memory model; p3unsafe is handle/object-based — verified 2026-10-15).

### Phase 4: Runtime linknames
- [x] Implement `runtime.getStaticuint64s` (static data) — registered
      2026-10-16: shared 256-element uint64 array (0..255), GoPointer via
      UnsafeTable (LinknameIntrinsics.java).
- [x] `runtime.zeroVal` — works via zero-initialized global; no special
      handling needed (verified 2026-10-16).
- [ ] Implement `runtime.reflectcall` (for Value.Call) — STUBBED
      2026-10-16: throws UnsupportedOperationException. Full Value.Call
      on the Truffle backend is the remaining Phase 4 work.

### Phase 5: Verification
- [ ] Run reflect package tests
- [ ] Verify fmt works with real reflect
- [ ] Kill backend Fmt.java/FmtScan.java duplications

## Merge 2026-10-16 (resume worker): master 886ffb51 merged

Commit ae830483 (proper merge, parents: lane HEAD + 886ffb51). The prior
resume agent had staged the resolution as uncommitted changes; this worker
audited it, restored 5 master test files the prior agent had deleted
(functype_fixes_test.go, isaddressable_nilobj_test.go,
pkg081_selector_addrof_test.go, typeassert_addrof_test.go,
vardecl_multispec_test.go), fixed gofmt, and committed as a merge.

Master-side adoptions: export.go (master's exportVarGenDecl/exportVarSpec
per-spec vardecl; exportLinknameDecl uniformly handles bodyless imported
decls per PKG-079/080, replacing the lane's exportIntrinsicTrapDecl
panic-trap); synth_machinery.go (master's syntheticSources); 
validate_frontend_v1.py (funclit/defer/gostmt/builtin-ident kinds);
regenerated pkgvar_mrarg.json.gz golden.

Lane-side retentions: reflect_mem.go + hooks (Phase 3); mrdesugar_m5.go
real-reflect fork; synth_machinery.go real-reflect deltas; export.go
promotedResolvable + P3-M9 determinism fix.

Dropped (master has neither; owned elsewhere): rangefunc.go +
rangefunc_export_test.go (range-over-func desugar) — the real-nethttp
lane owns range-over-func/non-local return.

Verification 2026-10-16: frontend builds; TestGolden passes; gofmt clean
on touched files. Two test failures (TestMRFuncValueSyntheticAccept,
TestMRFuncValueFailFastKept) are PRE-EXISTING on master — verified failing
on 886ffb51 (merge base) and on current master 75d6ac52. Not lane
regressions; owned by red-master lanes.

Remaining: runtime.reflectcall implementation (Value.Call), reflect
package tests, fmt verification, Fmt.java/FmtScan.java removal. Blockers:
selector-addrof fixed on master (PKG-081 test present); range-over-func
gap owned by real-nethttp lane.

## Current State

- Synthetic reflect: `internal/frontend/synth_reflect.go` (2477 lines, 254 panics)
- Java runtime: `internal/backend/interop/src/main/java/graalgo/p3reflect/` (~4000 lines)
- `GoTypeDescriptor`: `internal/backend/truffle/src/main/java/graalgo/values/GoTypeDescriptor.java`
- `ReflectTypes` table: built from wire type table, has field/method info

## Merge 2026-10-15 (replacement worker): master 704932ce merged

Conflict resolutions (all in frontend; gofmt-clean, build pending load):
- `internal/frontend/export.go`:
  - Kept the lane's general var-block fix (one vardecl per ValueSpec via
    `exportVarSpec`; fixes values/objs length mismatch on mixed specs) —
    master lacks it (still accumulates all specs into one vardecl).
  - Dropped the retired P3-M4 sync-overlay machinery (`typeIsSync`,
    `syntheticPrimitiveNamed`, `syncnew` emission): master deleted it
    (f0cc582e; sync/sync-atomic now resolve from disk, real zero values
    are usable, backend factory manufactures field zeros).
  - Adopted master's `syntheticSources` map lookup replacing the
    package-name-keyed qualified-ident chain (review-n1); verified every
    chain package is in the merged map or disk-imported (incl. our
    `internal/cpu`).
- `internal/frontend/mrdesugar_m5.go`:
  - Adopted master's 7-field m7 table entries (`ifaceFallback` bool) and
    the new `classifyM7MultiResultCallIfaceFallback` + recvName retry.
  - Kept the lane's removal of the 7 stale synthetic-reflect entries
    (disk-imported reflect uses mrReflectTypelinks/mrReflectRuntime +
    the WS G disk interface path instead).
- `internal/frontend/synth_machinery.go` auto-merged: keeps master's
  sync/sync-atomic retirement and our reflect removal + `internal/cpu`.
- Master deleted the root REFLECT_PLAN.md (root-debris cleanup); the plan
  now lives here per the no-debris rule.

Still to do (Phase 3→5): reflect package tests, fmt verification, and
killing the Fmt.java/FmtScan.java duplications.

2026-10-16 (real-reflect2 lane): Value data-path memory primitives
IMPLEMENTED (frontend + backend, both compile):
- Frontend (`internal/frontend/reflect_mem.go`): `*(*T)(ptr)` loads/stores
  in reflect/internal-abi lower to `reflectop{op:memload/memstore}`;
  `reflect.add` calls lower to `reflectop{op:memadd}`;
  `*(*abi.EmptyInterface)(unsafe.Pointer(&i))` lowers to
  `reflectop{op:efaceof}`. Design: `docs/dev/real-reflect-mem-primitives.md`.
- Backend (`p3reflect`): `ReflectData` typed referent; `memLoad`/`memStore`
  via `ReflectRefs` (Cell/FieldRef/ArrayElemRef) + `byte[]` support for
  `&zeroVal[0]`; `memAdd` interprets offsets via `ReflectTypes` (struct
  fields → FieldRef, array → ArrayElemRef); `efaceof` materializes
  `abi.EmptyInterface{Type,Data}`.
- Linknames registered: `runtime.getStaticuint64s` (shared 256 uint64s);
  `runtime.reflectcall` (stub, throws — Value.Call not yet implemented).
  `runtime.zeroVal` works via zero-initialized global (no special handling).
- `abifuncpc` registered in `P3KindRegistrations` (was only in P3SyncMain;
  main launcher couldn't build real reflect).
- BLOCKER (pre-existing, out of scope): `internal/sync.HashTrieMap.iter`
  range-over-array fails in backend with "cannot range over FUNC" —
  the untracked rangefunc desugar doesn't handle generic method array
  ranges. Blocks end-to-end testing of real reflect (reflect imports sync).
  Verified pre-existing (fails with pre-change binary too).

2026-10-17 (real-reflect2 lane): reflect.TypeOf works end-to-end!
- Full descriptor materialization: `ReflectTypes.materialize()` populates
  all 11 `abi.Type` fields from wire TypeInfo with gc-exact `abi.Kind`
  numeric values (gc 1.27.1 reference).
- `efaceof`: EmptyInterface.Type now holds *abi.Type (was *rtype). The
  toRType conversion wraps it in a proper reflect.rtype struct.
- New `reflectop{op:tortype}`: frontend intercepts `reflect.toRType` calls;
  backend creates the rtype GoStruct ({ t abi.Type }) wrapping the
  materialized descriptor. Fixes promoted field access (t.Kind_ with
  selpath [0,6] vs [6]).
- `UnsafeFromPtrNode`: GoStruct interning for descriptor downcast
  (plan item 3's most-derived allocation round-trip).
- `abi.NoEscape`: identity lowering (body traps under D5).
- Verified: `reflect.TypeOf(42)` returns non-nil `reflect.Type`
  (probe prints 'true').
- REMAINING: `t.Kind()` interface dispatch fails with
  "method FieldByName missing for dynamic type *reflect.rtype" —
  the IfaceMethodTable snapshot lacks FieldByName for *rtype.
  The *rtype methods may not be exported in the wire method tables.
  Also needed: name table for String() (resolveNameOff stub),
  derived descriptors (abi.StructType etc.) for Elem()/Field().

2026-10-17 (real-reflect2 lane, respawn): root-caused the dispatch
blocker + fixed a merge break.
- Merge break (c88ca44f): the lane's mrdesugar_m5.go dropped master's
  `m7HelperPkgOverride` definition but kept the two classifier usages
  → frontend did not build. Fixed by restoring the definition as an
  empty map (lane has no reflect M7 entries; mechanism kept for future
  use). Note: the merge also brought master's m7_override_iface_test.go,
  which assumes the synthetic reflect_m7 design the lane removed —
  incompatible, needs lane-specific handling.
- Root cause (verified by wire probe): the *reflect.rtype wire table
  HAS all 46 methods including FieldByName (obj=1991). But doc.Funcs
  lacks bodies for the 3 multi-result methods (FieldByName,
  FieldByNameFunc, MethodByName) — exportFuncDecl skips multi-result
  disk stubs, and the lane removed the M7 __-helpers. The backend's
  IfaceMethodTables.resolve SKIPPED bodyless methods, so the installed
  table lacked FieldByName → itab build failed.
- Fix (backend, structural): IfaceMethodTables.resolve now installs
  bodyless methods as UNSUPPORTED targets (null func, null recvPath)
  instead of skipping; IfaceDispatchNode fails fast with "has no
  compiled body (not implemented)" only if such a method is actually
  dispatched. t.Kind() (has body) now dispatches; t.FieldByName()
  fails fast with a clear message. Uses the existing R2 P2-7
  unsupported-target mechanism.
- Files: internal/backend/interop/src/main/java/graalgo/iface/
  IfaceMethodTables.java, IfaceDispatchNode.java.
- Verification pending: backend rebuild + end-to-end t.Kind() probe
  (blocked on box load; backoff active).

2026-10-17 (real-reflect2 lane, cont.): t.Kind() works end-to-end,
byte-identical with gc!
- Verified: `reflect.TypeOf(42).Kind()` returns 2 (reflect.Int),
  matching gc 1.27.1 exactly (probe: non-nil=true, kind=2).
- Differential bug fixed: GoKind has no INT/UINT (int is INT64 on
  64-bit), but reflect.Kind distinguishes Int=2 from Int64=6.
  ReflectTypes.abiKind now uses TypeInfo.basicName ("int" vs "int64")
  for the mapping. Was returning 6 (Int64) for int; now 2 (Int).
- The itab fix (unsupported targets for bodyless methods) is verified
  working: warnings show "installed as unsupported", and t.Kind()
  dispatches correctly while t.FieldByName would fail fast with
  "has no compiled body" if called.
- Next: String() (name table/resolveNameOff), Elem()/Field() (derived
  descriptors), Value.Call (reflectcall), reflect package tests.

2026-10-17 (real-reflect2 lane, cont.): String() stubbed (not implemented).
- reflect.resolveNameOff calls now lower to reflectop{op:resolvenameoff};
  backend throws "not yet implemented" (fail-fast, clear message).
- Full name-table implementation (gc name format, rtype->name resolution)
  is future work. t.String() fails fast; t.Kind() works byte-identical.
- Committed: 43019ecd.

2026-10-17 (real-reflect2 lane, respawn): String() IMPLEMENTED (name table).
- Backend `resolveNameOff` no longer throws: rtype GoStruct -> "t" field ->
  materialized abi.Type -> reverse token map (new ReflectTypes.tokenOf) ->
  gc-exact name via typeString -> gc name-format bytes (flags + varint len
  + UTF-8, internal/abi.NewName layout) interned as UnsafeTable.ArrayRef.
- Frontend: internal/abi.addChecked now lowers to reflectop{op:memadd}
  (same D5 trap as reflect.add); backend memAdd handles ArrayRef-over-
  byte[] views (advances the view offset, bounds-checked). memLoad already
  handled ArrayRef-over-byte[]; unsafe.String already handled it.
- Result: real reflect's pure-Go abi.Name methods (Data/DataChecked/
  ReadVarint/Name/IsExported) + unsafe.String work unmodified;
  t.String() should now be gc-exact for all kinds.
- Exported-bit rule: named types with uppercase unqualified name only.
- Known gap: non-empty interfaces render "interface {}" (typeString
  limitation — interface method names not retained in TypeInfo); gc says
  "interface { M() }". Affects String() only for interface types with
  methods.
- Out of scope (fail fast, clear errors): PkgPath/uncommonType
  (t.uncommon does memadd on the rtype struct -> clear FrontendException),
  Value.Call/reflectcall (stubbed), Elem()/Field() derived descriptors.
- Verification pending: backend rebuild + t.String() differential probe
  vs gc 1.27.1 (blocked on box load; backoff active).
