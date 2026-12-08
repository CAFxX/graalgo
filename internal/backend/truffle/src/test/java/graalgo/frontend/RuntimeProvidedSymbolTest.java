package graalgo.frontend;

/**
 * Regression tests for pkgpath-exact runtime provision (r91 review
 * FX3): {@code NodeFactory.runtimeProvidedSymbol} must match the
 * funcdecl {@code pkgpath} exactly, with NO fallback to the document
 * package name. Pre-fixup, a user package merely NAMED
 * {@code reflect} (pkgpath {@code example.com/reflect}) defining
 * {@code mapIterStart} was silently hijacked by the runtime
 * provision — wrong code with no signature check.
 */
public final class RuntimeProvidedSymbolTest {

    private static Json.Object fields(String json) {
        Json.Value v = Json.parse(json);
        if (!(v instanceof Json.Object obj)) {
            throw new AssertionError("fixture must be a JSON object: " + json);
        }
        return obj;
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
        }
    }

    public void testStdlibReflectMatchesExactly() {
        assertEq("reflect.mapIterStart",
                NodeFactory.runtimeProvidedSymbol(
                        fields("{\"pkgpath\":\"reflect\"}"), "mapIterStart"),
                "stdlib reflect.mapIterStart");
        assertEq("reflect.mapIterNext",
                NodeFactory.runtimeProvidedSymbol(
                        fields("{\"pkgpath\":\"reflect\"}"), "mapIterNext"),
                "stdlib reflect.mapIterNext");
        // Other reflect functions build their Go bodies normally.
        assertEq(null,
                NodeFactory.runtimeProvidedSymbol(
                        fields("{\"pkgpath\":\"reflect\"}"), "ValueOf"),
                "reflect.ValueOf is not runtime-provided");
    }

    public void testUserPackageNamedReflectNotHijacked() {
        // The collision: same package NAME, different pkgpath.
        assertEq(null,
                NodeFactory.runtimeProvidedSymbol(
                        fields("{\"pkgpath\":\"example.com/reflect\"}"), "mapIterStart"),
                "user example.com/reflect.mapIterStart must build its own body");
        assertEq(null,
                NodeFactory.runtimeProvidedSymbol(
                        fields("{\"pkgpath\":\"example.com/reflect\"}"), "mapIterNext"),
                "user example.com/reflect.mapIterNext must build its own body");
        assertEq(null,
                NodeFactory.runtimeProvidedSymbol(
                        fields("{\"pkgpath\":\"reflectx\"}"), "mapIterStart"),
                "reflectx is not reflect");
    }

    public void testMissingPkgpathNeverMatches() {
        // No pkgpath field (old fixtures): null, never a throw, and
        // never a package-name guess.
        assertEq(null,
                NodeFactory.runtimeProvidedSymbol(fields("{}"), "mapIterStart"),
                "missing pkgpath");
        assertEq(null,
                NodeFactory.runtimeProvidedSymbol(
                        fields("{\"pkgpath\":\"\"}"), "mapIterStart"),
                "empty pkgpath");
    }
}
