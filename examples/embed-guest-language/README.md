# embed-guest-language (planned)

**Not runnable yet; there is no code here on purpose.** Embedding another
GraalVM language in a Go program and calling both ways: a Go program evaluates
a JavaScript (or Python) snippet, calls a function it defines with Go values,
and the snippet calls back a Go function it was handed.

## Blocked on

- [BUG-0242](../../docs/dev/bugs.md): a Go program has no way out of its own
  language. There is no `graalgo/java` or polyglot package (SPEC section 4.3
  decides it: allow-listed host access, never `allowAllAccess`), the launchers
  build the context for the `go` language alone (`GoPolyglot.newContextBuilder`
  names only it) and with no polyglot access, and no intrinsic reaches the
  context's `Env`.
- [BUG-0241](../../docs/dev/bugs.md): Go values cross the boundary only
  through interop exports; none exist.
- [BUG-0243](../../docs/dev/bugs.md): no guest language other than Go is
  pinned or installed (the GraalVM JDK here has no `languages/` directory; the
  pinned jars are the Truffle API, the SDK, tools and the TCK).

## Shape of the example once unblocked

Illustrative, not working code:

```go
import "graalgo/polyglot"

ctx := polyglot.New("js")
defer ctx.Close()
f := ctx.Eval("js", "(a, b) => a + b")        // a JS function
fmt.Println(f.Call(2, 3))                      // Go -> JS: 5
ctx.Bind("greet", func(s string) string { return "hi " + s })
fmt.Println(ctx.Eval("js", "greet('js')"))     // JS -> Go: hi js
```
