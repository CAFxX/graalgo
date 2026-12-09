// The second library of test/m1r/interop.sh (graalgo.launcher.InteropProbe):
// it does not import graalgo/polyglot, so it has no Value type, and a host
// value with no natural Go type cannot cross into its interface parameter
// (ADR-0026 §1) — the host gets an IllegalArgumentException.
package main

// Kind names how x crossed into an any.
func Kind(x any) string {
	if _, ok := x.(int); ok {
		return "int"
	}
	return "other"
}

func main() {}
