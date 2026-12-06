// Regression (BUG-0171): a program that has used up its file descriptors
// keeps running, as under gc. The runner loads its classes lazily; from a
// directory class path the first load after EMFILE needs a descriptor and the
// process died with "graalgo: fatal fd exhaustion ... NoClassDefFoundError".
//
// The test lowers its own descriptor limit (the same `ulimit -n` of the
// report, measured from inside), opens /dev/null until EMFILE, and then takes
// paths that load classes a test binary has not touched yet: a runtime panic
// recovered, errors wrapped and formatted, a sort and a map of strings.
package fdexhaustion

import (
	"errors"
	"fmt"
	"os"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"testing"
)

func TestKeepsRunningWithoutFileDescriptors(t *testing.T) {
	var lim syscall.Rlimit
	if err := syscall.Getrlimit(syscall.RLIMIT_NOFILE, &lim); err != nil {
		t.Fatal(err)
	}
	old := lim
	lim.Cur = min(lim.Cur, 300)
	if err := syscall.Setrlimit(syscall.RLIMIT_NOFILE, &lim); err != nil {
		t.Fatal(err)
	}
	var held []*os.File
	defer func() {
		for _, f := range held {
			f.Close()
		}
		syscall.Setrlimit(syscall.RLIMIT_NOFILE, &old)
	}()
	var openErr error
	for {
		f, err := os.Open("/dev/null")
		if err != nil {
			openErr = err
			break
		}
		held = append(held, f)
	}
	if !errors.Is(openErr, syscall.EMFILE) {
		t.Fatalf("open failed with %v, want EMFILE", openErr)
	}

	var recovered any
	func() {
		defer func() { recovered = recover() }()
		var m map[string]int
		m["x"] = 1
	}()
	if recovered == nil {
		t.Fatal("assignment to a nil map did not panic")
	}
	_, perr := strconv.Atoi("not a number")
	msg := fmt.Sprintf("%v | %v | %v", fmt.Errorf("open: %w", openErr), perr, recovered)
	for _, want := range []string{"too many open files", "invalid syntax", "nil map"} {
		if !strings.Contains(msg, want) {
			t.Errorf("%q does not mention %q", msg, want)
		}
	}
	words := strings.Fields("lazy class loading still works without descriptors")
	sort.Strings(words)
	if got := strings.Join(words, " "); got != "class descriptors lazy loading still without works" {
		t.Errorf("sorted words: %q", got)
	}
}
