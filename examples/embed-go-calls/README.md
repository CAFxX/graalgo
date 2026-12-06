# embed-go-calls (planned)

**Not runnable yet; there is no code here on purpose.** Embedding Go in another
language and calling both ways: a Java host (and a JavaScript host through the
same polyglot API) obtains a Go function from a program, calls it with Java
values, and the Go code calls back a host function it was handed. The
contract is [SPEC section 4.3](../../docs/arch/SPEC.md) (strings copy, slices
and maps are proxies, `func` is executable, a host exception is a Go `error`).

## Blocked on

- [BUG-0241](../../docs/dev/bugs.md): a Go program evaluates to its exit status
  and exposes nothing. No Go value exports `InteropLibrary`, the language has
  no `getScope`, Go `nil` is Java `null`. The work package is
  WP-TR-AUDIT-13 ([truffle-audit](../../docs/arch/truffle-audit.md), F-11:
  `nil` singleton, strings, slices and structs as array elements and members,
  maps as hash entries, `Closure` as executable, the module object, then the
  TCK).
- [BUG-0240](../../docs/dev/bugs.md): a host that calls into a Go program
  also wants the program's output on the host's streams.
- [BUG-0243](../../docs/dev/bugs.md): the JavaScript host variant needs a
  guest-language distribution; the Java host does not.

What runs today is [embed-go-in-java](../embed-go-in-java/README.md).

## Shape of the example once unblocked

The Java side below is illustrative, not working code.

```java
try (Context ctx = ...build...) {
    Value mod = ctx.eval(goSource);              // the program's exports
    Value add = mod.getMember("Add");            // a Go func is executable
    int sum = add.execute(2, 3).asInt();         // Java -> Go
    mod.getMember("OnEvent").execute((ProxyExecutable) a -> ...); // Go -> Java
}
```

The gate would be the same as the other examples: expected output committed,
planted break fails it.
