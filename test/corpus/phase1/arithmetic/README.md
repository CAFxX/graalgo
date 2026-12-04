# Arithmetic corpus (M3)

Differential corpus for the WS C/D expression surface: every program is a
single `func main` with no imports.
Run vs gc by `make test-m1a` (the import-free programs; its
[transform.py](../../../m1a/transform.py) prints the `// observe:` variables).

## Scope

- Every int/uint width (`int8`…`int64`, `uint8`…`uint64`, `int`, `uint`,
  `uintptr`) × `{+,-,*,/,%,<<,>>,&,|,^,&^}`, unary `-`/`^`, overflow
  wraparound, division edge cases (`minint/-1` wraps, no trap).
- `float32`/`float64`: arithmetic, `0.1+0.2` precision, `16777217`
  round-half-even, `±Inf` propagation, underflow-to-zero.
- `complex64`/`complex128` (PKG-026, `ar18`): `+ - * /`, unary `-`,
  untyped-constant operands (`c * 2`, `1 + c`, `c / 2.5`), `complex64`
  from `float32` parts, `complex128(c)` widening, `++`/`--`/`+=`/`-=`.
  Semantics are gc's,
  not the naive formulas: `*` on `complex64` widens to `float64`
  ("minimize cancellation error"), `/` is Smith-1962 robust division
  (`runtime.complex128div`, with C99 `Inf`/`NaN` edge corrections) —
  verified bit-exact against stock gc, including overflow/underflow
  divisors where the naive formula diverges.
- All conversion pairs: int↔uint (all widths, sign/zero extension,
  truncation), int/uint↔float32/64 (correct rounding, `uint64→float64`
  precision loss, truncation toward zero, gc's out-of-range mirrors),
  int→string (rune conversion incl. `U+FFFD` cases), float32↔float64.
- Comparisons at every kind (signed, unsigned high-bit, float, `Inf`,
  string lexicographic, bool) and logical `&&`/`||`/`!`.
- Shift counts ≥ width at every width (Go: `<<`→0, unsigned `>>`→0,
  signed `>>`→sign extension — Java's count masking must never leak).

`string↔[]byte` conversions are NOT covered (outside the straight-line scope of WS D).
NaN cannot be produced without imports, so NaN comparison semantics are
not covered (documented gap; the nodes implement IEEE semantics, matching
gc by construction).

## Conventions

Same base conventions as `corpus/straightline/README.md`: gofmt-clean,
`// observe:` trailer (last line), every variable used (`x = x` no-op
idiom), deterministic, `GOTOOLCHAIN=local GOMAXPROCS=1`.

## Edge cases pinned

- `ar13`: `w := float64(-(1 << 70))` — an untyped constant wider than 64
  bits through a non-folded unary reaches the float conversion via the
  exact-decimal protocol (`-1.1805916207174113e+21`, gc-verified). This
  caught two real bugs during M3: a `ConstNode` cast on non-folded unary
  children, and `parseGoIntConst` rejecting >64-bit magnitudes.
- `ar14`: `q := string(-(1 << 70))` — gc accepts it (→ U+FFFD); the
  conversion must not truncate the magnitude to 64 bits first.
- `float32(2^24+1)` rounds half-even to `2^24` (gc-verified).

## Files

`ar01_int8` · `ar02_int16` · `ar03_int32` · `ar04_int64` · `ar05_uint8` ·
`ar06_uint16` · `ar07_uint32` · `ar08_uint64` · `ar09_int_uint` ·
`ar10_float32` · `ar11_float64` · `ar12_conv_int` · `ar13_conv_float` ·
`ar14_conv_string` · `ar15_compare` · `ar16_bool_logic` ·
`ar17_shifts_widths`.
