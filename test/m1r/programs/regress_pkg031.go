// PKG-031 (graalgo test encoding/pem hung), both repros: (1) *strings.Builder
// written through io.Writer and io.StringWriter interface dispatch (as
// encoding/pem's TestLineBreaker does) accumulates the right content; (2)
// strings.Repeat of the CVE-2022-24675 trigger unit 5,000,000 times (60 MB,
// encoding/pem's TestCVE202224675) is O(n) and correct at the first, middle
// and last unit (a quadratic Repeat hangs here; the gate's per-run timeout
// fails it — no in-program timer, as in the original, cf. PKG-048). Prints
// the observed values and exits 1 on a mismatch. Converted from
// test/regression/pkg031 (m3-plan decision 3).
package main

import (
	"fmt"
	"io"
	"os"
	"strings"
)

func fail(format string, args ...any) {
	fmt.Printf("FAIL "+format+"\n", args...)
	os.Exit(1)
}

func builderWriteViaInterface() {
	var b strings.Builder
	var w io.Writer = &b
	for i := 0; i < 8; i++ {
		if n, err := w.Write([]byte("0123456789")); err != nil || n != 10 {
			fail("io.Writer.Write = %d, %v", n, err)
		}
	}
	var sw io.StringWriter = &b
	if n, err := sw.WriteString("abcdefgh"); err != nil || n != 8 {
		fail("io.StringWriter.WriteString = %d, %v", n, err)
	}
	want := "0123456789012345678901234567890123456789012345678901234567890123456789" +
		"0123456789" + "abcdefgh"
	got := b.String()
	fmt.Printf("builder via interface: %q\n", got)
	if got != want {
		fail("Builder via interface = %q, want %q", got, want)
	}
}

func repeatLargeCount() {
	const (
		unit  = "-----BEGIN \n" // 12 bytes: the CVE-2022-24675 trigger unit
		count = 5000000         // 60 MB total
	)
	s := strings.Repeat(unit, count)
	fmt.Println("Repeat length:", len(s))
	if len(s) != len(unit)*count {
		fail("Repeat length = %d, want %d", len(s), len(unit)*count)
	}
	for _, u := range []int{0, count / 2, count - 1} {
		off := u * len(unit)
		ok := s[off:off+len(unit)] == unit
		fmt.Println("unit", u, "ok:", ok)
		if !ok {
			fail("Repeat content mismatch at unit %d (offset %d)", u, off)
		}
	}
}

func main() {
	builderWriteViaInterface()
	repeatLargeCount()
}
