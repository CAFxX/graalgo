package calc

import (
	"flag"
	"fmt"
	"os"
	"runtime/debug"
	"sort"
	"sync/atomic"
	"testing"
)

var verbosity = flag.Int("calc.level", 1, "level")

var setup string

func TestMain(m *testing.M) {
	flag.Parse()
	setup = fmt.Sprintf("level=%d", *verbosity)
	code := m.Run()
	os.Exit(code)
}

func TestAdd(t *testing.T) {
	for _, c := range []struct{ a, b, want int }{{1, 2, 3}, {-1, 1, 0}, {100, 200, 300}} {
		t.Run(fmt.Sprintf("%d+%d", c.a, c.b), func(t *testing.T) {
			if got := Add(c.a, c.b); got != c.want {
				t.Errorf("got %d want %d", got, c.want)
			}
		})
	}
}

func TestSetup(t *testing.T) { t.Log("setup", setup) }

func TestParallel(t *testing.T) {
	var n atomic.Int32
	t.Run("group", func(t *testing.T) {
		for i := range 4 {
			t.Run(fmt.Sprint(i), func(t *testing.T) {
				t.Parallel()
				n.Add(1)
			})
		}
	})
	if n.Load() != 4 {
		t.Fatalf("ran %d", n.Load())
	}
}

func TestData(t *testing.T) {
	b, err := os.ReadFile("testdata/words.txt")
	if err != nil {
		t.Fatal(err)
	}
	if w := Words(string(b)); len(w) != 3 {
		t.Fatal(w)
	}
}

func TestSkip(t *testing.T) {
	if testing.Short() {
		t.Skip("short mode")
	}
	t.Skipf("always %s", "skipped")
}

func TestEnv(t *testing.T) {
	t.Setenv("CALC_X", "1")
	d := t.TempDir()
	t.Cleanup(func() { t.Log("cleanup ran") })
	if err := os.WriteFile(d+"/f", []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	if os.Getenv("CALC_X") != "1" {
		t.Fatal("env")
	}
}

func helper(t *testing.T, s string) {
	t.Helper()
	t.Logf("helper says %s", s)
}

func TestHelper(t *testing.T) {
	helper(t, "hi")
	t.Log(sort.IntsAreSorted([]int{1, 2}))
}

func TestBuildInfo(t *testing.T) {
	bi, ok := debug.ReadBuildInfo()
	if !ok {
		t.Fatal("no build info")
	}
	t.Log(bi.Path, bi.Main.Path)
}

func BenchmarkAdd(b *testing.B) {
	s := 0
	for i := 0; i < b.N; i++ {
		s += Add(i, 1)
	}
	_ = s
}

func BenchmarkLoop(b *testing.B) {
	for b.Loop() {
		Add(1, 1)
	}
}

// FuzzAdd runs its seed corpus as a test (go test without -fuzz).
func FuzzAdd(f *testing.F) {
	f.Add(1, "a b")
	f.Add(-7, "")
	f.Fuzz(func(t *testing.T, n int, s string) {
		if Add(n, len(s)) != n+len(s) {
			t.Error("not a sum")
		}
		t.Log(n, len(Words(s)))
	})
}
