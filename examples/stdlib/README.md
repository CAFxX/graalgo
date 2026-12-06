# stdlib

A slice of the standard library that real programs use, compiled from
upstream's source (graalgo never reimplements it): `encoding/json` (decode,
indent, an error message), `text/template`, `regexp`, `time` (arithmetic and
formatting at fixed instants), `os` file errors and `errors.Is` through `%w`.

## Run

With `graalgo` on the PATH (`make graalgo` builds it into `out/graalgo/bin`):

```sh
cd examples/stdlib
graalgo run .
```

## Expected output

```
{
  "id": 7,
  "item": "widget",
  "qty": 3,
  "due": "2026-12-24T10:30:00Z",
  "notes": [
    "fragile",
    "gift"
  ]
}
due weekday: Thursday in 36h: Fri, 25 Dec 2026 22:30:00 UTC
order 7: 3 x WIDGET [fragile], [gift]
mail example:ann or test:bob
loading config: open /nonexistent/file: no such file or directory true
json: cannot unmarshal string into Go struct field Order.id of type int
```

Gate: `make test-regression` runs this example under gc and graalgo and compares both with [expected/](expected/) ([test/examples/run.sh](../../test/examples/run.sh)).
