# Real Reflect: Value Data-Path Memory Primitives

Design for Phase 3 item 5 (real-reflect-plan.md): typed load/store/add through
`unsafe.Pointer` for real reflect's `Value` data path. Grounded 2026-10-16.

## Problem

Real reflect's `value.go` performs 152 `unsafe.Pointer` operations on the
`Value.ptr` data pointer:

- Typed loads: `*(*T)(v.ptr)` for T in bool, int/uint widths, float32/64,
  complex64/128, string, uintptr, unsafe.Pointer (24 sites), plus
  `*(*unsafeheader.Slice)(v.ptr)`, `*(*unsafeheader.String)(v.ptr)`,
  `*(*abi.EmptyInterface)(v.ptr)`, `*(*any)(target)`.
- Typed stores: `*(*T)(v.ptr) = x` (notably the full `SetZero` switch:
  `*(*bool)(v.ptr)=false`, `*(*int)(v.ptr)=0`, …,
  `*(*string)(v.ptr)=""`, `*(*unsafeheader.Slice)(v.ptr)=Slice{}`,
  `*(*abi.EmptyInterface)(v.ptr)=EmptyInterface{}`,
  `*(*unsafe.Pointer)(v.ptr)=nil`; Array/Struct via `typedmemclr`).
- Pointer arithmetic: `add(ptr, offset, whySafe)` (reflect/type.go:1011,
  `//go:linkname add` with body `unsafe.Pointer(uintptr(p)+x)`); field
  access (`Value.Field`), array/slice indexing, `Method` receiver
  computation all route through it.
- Descriptor downcasts: `(*arrayType)(unsafe.Pointer(t))`,
  `(*funcType)(unsafe.Pointer(t))`, `(*interfaceType)(unsafe.Pointer(t))`
  (type.go) — handled by most-derived materialization + the existing
  `unsafetooptr` path (plan item 3), NOT by these primitives.
- Interface-word reads: `*(*abi.EmptyInterface)(unsafe.Pointer(&i))`
  (abi.TypeOf) — separate interception (plan item 4).

The generic path (`unsafetooptr` → `deref`) cannot serve the data path:
`UnsafeAddNode` always traps (D5/GG-0015 — handles admit no byte
arithmetic), and `reflect.add`'s body (`uintptr(p)` conversion) hits the D5
`unsafe.Pointer → uintptr` trap. Hence dedicated primitives, scoped to
packages `reflect` and `internal/abi` (the plan's endorsed "primitives only"
interception, same mechanism as the existing `__reflect_*` intrinsics).

## Wire nodes

Reuses the existing `reflectop` node (backend `ReflectOpNode` dispatches on
`op`); three new ops:

- `memload`: fields `ptr` (handle expr), `type` (result type-table id, the
  T in `*(*T)(ptr)`). Returns the T-typed value.
- `memstore`: fields `ptr` (handle expr), `val` (value expr), `type`
  (the T in `*(*T)(ptr) = val`). Returns nothing (statement position).
- `memadd`: fields `ptr` (handle expr), `off` (byte-offset expr),
  `type` (the `unsafe.Pointer` result type id). Returns a new handle.

Frontend interception points (`internal/frontend/reflect_mem.go`):

- `exportDeref` / `exportDerefAssignable`: when the current package is
  `reflect` or `internal/abi` and `s.X` is a conversion `(*T)(y)` with
  `y : unsafe.Pointer` and T a data type (basic kind, `unsafe.Pointer`,
  `unsafeheader.Slice`, `unsafeheader.String`, `abi.EmptyInterface`,
  `any`), emit `reflectop{op: memload/memstore}` instead of
  `deref{unsafetooptr{…}}`. The `type` field carries T's type-table id;
  the backend resolves the handle and reads/writes per T.
- `reflect.add` calls (free function in reflect/type.go): intercept at the
  call site (same hook as `exportReflectIntrinsic`, before `funcByObj`
  lookup) and emit `reflectop{op: memadd}`. This bypasses `add`'s body
  (whose `uintptr(p)` conversion traps under D5).

Descriptor downcasts (`(*arrayType)(unsafe.Pointer(t))` etc.) are
deliberately NOT intercepted here: with most-derived materialization the
existing `unsafetooptr` round-trips the same object and field reads go
through the referent's most-derived descriptor (plan item 3).

## Backend: typed handle referents

New Java class `graalgo.p3reflect.ReflectData` (built against the frozen
`UnsafeTable` contract — no changes to `UnsafeTable` itself):

```java
/** A reflect data-pointer referent: the storage plus its type token. */
public final class ReflectData {
    /** Storage: a GoCell (addressable variable) or a boxed value. */
    public final Object storage;
    /** The graalgo type-table token of the pointed-to type. */
    public final long typeTok;
}
```

`FieldRef` for interior struct pointers (needed because `memadd` on a
struct must yield a mutable field reference, not a copy):

```java
/** Interior pointer to a struct field: struct + field index + field type. */
public record FieldRef(GoStruct struct, int fieldIndex, long fieldTypeTok) {}
```

`UnsafeTable.intern` / `resolve` carry these as ordinary referents
(handles keep them alive, `==` compares handle identity — gc parity).

### `memload{ptr, type=T}`

1. `ref = UnsafeTable.current().resolve(ptrHandle)`.
2. Match referent:
   - `GoCell cell` → `v = cell.get()`; convert to T.
   - `ReflectData{storage: GoCell cell, …}` → `v = cell.get()`; convert to T.
   - `ReflectData{storage: boxed, …}` → `v = boxed`; convert to T.
   - `FieldRef(struct, i, _)` → `v = struct.fields[i]`; convert to T.
   - `ArrayRef(array, off)` → `v = array[off]`; convert to T.
   - Java primitive array (`byte[]`, …) → `v = array[0]`; convert to T.
3. Conversion to T is by the result type id: the D5 boxing for T
   (`Integer`/`Long`/`Float`/`Double`/`Boolean`/`GoString`/handle for
   pointer kinds). Mismatched referent shape → `FrontendException`
   (fail loud, never silent).

### `memstore{ptr, val, type=T}`

Mirror of load: resolve, match referent, write `val` (unboxed from D5
form per T) into the cell / struct field / array element. Stores to a
`ReflectData` with boxed (non-cell) storage update the box — unreachable
for well-typed reflect code (`Set*` checks `mustBeAssignable` first, which
panics on unaddressable values), but harmless.

### `memadd{ptr, off}`

1. `ref = resolve(ptrHandle)`; `off` bytes.
2. Match referent:
   - `ReflectData{storage, typeTok}`:
     - storage is `GoStruct` (or cell holding one), typeTok is a struct
       type → look up the field whose `[offset, offset+size)` contains
       `off` via `ReflectTypes` field offsets; return
       `intern(FieldRef(struct, fieldIdx, fieldTok))`. `off` must equal
       the field's offset exactly (reflect only ever adds exact field
       offsets); otherwise `FrontendException`.
     - storage is `ArrayRef(array, base)` (or a Java array), typeTok is
       array/slice → `elemSize = ReflectTypes.size(elemTok)`;
       `off` must be a multiple of `elemSize`;
       return `intern(ArrayRef(array, base + off/elemSize))`.
     - storage is `GoCell` holding a scalar and `off == 0` → return the
       same handle (degenerate; gc's `add` on a scalar address with 0).
   - `FieldRef(struct, i, fieldTok)` where the field is itself a struct
     or array → recurse into the field value with `off`.
   - Anything else → `FrontendException` (fail loud).
3. Alignment/past-the-end: `off` beyond the referent's size →
   `FrontendException`. (gc would produce an invalid pointer; reflect
   never does this on valid Values.)

## `ValueOf` / `TypeOf` hooks

The existing `valueof`/`typeof` `reflectop` ops (Phase 2) return synthetic
representations. For real reflect they must construct REAL
`reflect.Value` structs:

```go
type Value struct {
    typ_ *abi.Type
    ptr  unsafe.Pointer
    flag flag
}
```

- `valueof(x)`: `typ_` = materialized most-derived `*abi.Type` for x's
  type (cached per token); `ptr` = `intern(ReflectData{storage, tok})`
  where storage is x's `GoCell` if x is a variable, else the boxed value;
  `flag` = kind bits (+ `flagIndir` when the boxed form is indirect —
  mirrors gc's `ifaceIndir` decision via `t.IsDirectIface()`).
- `typeof(x)`: returns the materialized `*abi.Type` as a `reflect.Type`
  (interface holding `*rtype`; `rtype` embeds `abi.Type` — the
  materialized most-derived struct IS the `rtype` when allocated as
  `reflect.rtype`).

`flag` constants mirror gc (`flagKindMask`, `flagStickyRO`,
`flagEmbedRO`, `flagIndir`, `flagAddr`, `flagMethod`, `flagMethodShift`).

## Runtime linknames (Phase 4)

Register in `LinknameIntrinsics` (backend `graalgo.p3link`):

- `runtime.reflectcall` ← reflect's `call` (`//go:linkname call
  runtime.reflectcall`): `func call(stackArgsType *abi.Type, f,
  stackArgs unsafe.Pointer, stackArgsSize, stackRetOffset, frameSize
  uint32, regArgs *abi.RegArgs)`. Implementation: resolve `f` via the
  `FuncIds` registry (the `abifuncpc` node already mints stable ids —
  plan Phase 1), marshal `stackArgs`/`regArgs` per `stackArgsType`'s
  layout from `ReflectTypes`, invoke through the `GoCalls` protocol,
  write back return values. (Full ABI marshaling; the `abi.RegArgs`
  struct is compiled from real `internal/abi` — field access via the
  most-derived materialization.)
- `runtime.getStaticuint64s`: return a handle to a shared 256-element
  `long[]` (0..255). `reflect.getStaticuint64s() *[256]uint64` — the
  linkname node returns the handle; the caller converts to `*[256]uint64`
  via the existing `unsafetooptr` path over a Java array referent.
- `runtime.zeroVal`: `var zeroVal [1024]byte` (`//go:linkname zeroVal
  runtime.zeroVal`). Var linknames: the frontend currently only handles
  `//go:linkname` on funcdecls. Extend the globals path: a bodyless
  global with a linkname directive emits a `linkname` global node; the
  backend binds it to a shared zeroed `byte[1024]` referent. Reads via
  `&zeroVal[0]` → `unsafefromptr` → handle to the array; `memload`
  through it works via the Java-array case.

## Verification

- Differential corpus additions under `test/differential/corpus/`:
  `48_reflect_value_basics` (TypeOf/ValueOf/Kind/String/Int/Uint/Float/
  Bool/Interface/SetZero/New/Elem/Addr), `49_reflect_memadd`
  (struct field add/offsets, array indexing through Value),
  each byte-identical vs gc 1.27.1.
- `check_no_bridges.py` after every `.go` change (from the worktree,
  never the main tree).
- Reflect package tests (Phase 5): run the real `reflect` package's
  test suite via `graalgo test` once the primitives land.

## Non-goals (explicit)

- `UnsafeAddNode` stays trapping (D5/GG-0015): general byte arithmetic
  on handles is still unsupported; only reflect's typed `memadd`
  (offset interpreted via `ReflectTypes`) is provided.
- `UnsafeTable` is untouched (frozen contract).
- No gc-layout flat memory for descriptors (plan: NOT pursued).
