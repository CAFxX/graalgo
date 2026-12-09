package polyglot_test

import (
	"errors"
	"fmt"
	"graalgo/polyglot"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"testing"
)

// Callbacks (ADR-0026 §4, §5): a Go func passed out and called back by the
// foreign code, on the calling goroutine when the call is the caller's own,
// on a goroutine of its own from another thread; what crosses the foreign
// frames on the way out; and As into func types.

// goid is the calling goroutine's id, from its stack header.
func goid() int {
	buf := make([]byte, 64)
	buf = buf[:runtime.Stack(buf, false)]
	f := strings.Fields(string(buf))
	if len(f) < 2 || f[0] != "goroutine" {
		panic("no goroutine header: " + string(buf))
	}
	id, err := strconv.Atoi(f[1])
	if err != nil {
		panic(err)
	}
	return id
}

// TestCallbackSameGoroutine: forEach calls back on the goroutine that called
// it, once per element in order, and the callback may park (a channel
// receive) and call out again (nested Go → Java → Go → Java).
func TestCallbackSameGoroutine(t *testing.T) {
	t.Parallel()
	must := checker(t)
	l := newList(t, 1, 2, 3)
	inner := newList(t, "a", "b")
	me := goid()
	ch := make(chan int)
	go func() {
		for i := 0; i < 3; i++ {
			ch <- 10 * (i + 1)
		}
	}()
	var got []string
	_, err := l.Invoke("forEach", func(x any) {
		if id := goid(); id != me {
			t.Errorf("callback on goroutine %d, the caller is %d", id, me)
		}
		n := <-ch
		size := as[int](t, must(inner.Invoke("size")))
		_, err := inner.Invoke("forEach", func(y any) {
			got = append(got, fmt.Sprintf("%v %v %v %v", x, y, n, size))
		})
		if err != nil {
			t.Errorf("nested forEach: %v", err)
		}
	})
	if err != nil {
		t.Fatalf("forEach: %v", err)
	}
	want := "1 a 10 2,1 b 10 2,2 a 20 2,2 b 20 2,3 a 30 2,3 b 30 2"
	if s := strings.Join(got, ","); s != want {
		t.Errorf("callbacks: %s, want %s", s, want)
	}
}

type boom struct{ n int }

// TestCallbackPanic: a panic in a callback crosses the Java frames (forEach
// does not catch it) and resumes in the caller with its own value; a
// recover in the callback's own frames stops it there.
func TestCallbackPanic(t *testing.T) {
	t.Parallel()
	l := newList(t, 1, 2, 3)
	v := &boom{7}
	calls := 0
	func() {
		defer func() {
			if r := recover(); r != v {
				t.Errorf("recovered %v (%T), want the panic's own value", r, r)
			}
		}()
		l.Invoke("forEach", func(x any) {
			calls++
			if x.(int) == 2 {
				panic(v)
			}
		})
		t.Errorf("forEach returned after its callback panicked")
	}()
	if calls != 2 {
		t.Errorf("%d callbacks, want 2 (the panic stops forEach)", calls)
	}
	_, err := l.Invoke("forEach", func(x any) {
		defer func() { recover() }()
		panic(v)
	})
	if err != nil {
		t.Errorf("a panic recovered in the callback: %v", err)
	}
	// A runtime error panics through Java the same way.
	func() {
		defer func() {
			if e, ok := recover().(runtime.Error); !ok || !strings.Contains(e.Error(), "index out of range") {
				t.Errorf("recovered %v, want the runtime error", e)
			}
		}()
		var xs []int
		l.Invoke("forEach", func(x any) { _ = xs[x.(int)] })
	}()
}

// TestCallbackPanicHandled: Java that catches the callback's exception
// (FutureTask.run records it) handled the panic: the call returns, and the
// exception is the cause of what get() throws, carrying the panic's text.
func TestCallbackPanicHandled(t *testing.T) {
	t.Parallel()
	must := checker(t)
	task := must(class(t, "java.util.concurrent.FutureTask").New(func() any { panic("handled by Java") }))
	if _, err := task.Invoke("run"); err != nil {
		t.Fatalf("run: %v", err)
	}
	_, err := task.Invoke("get")
	var e *polyglot.Error
	if !errors.As(err, &e) || e.Type != "java.util.concurrent.ExecutionException" {
		t.Fatalf("get: %v, want an ExecutionException", err)
	}
	var cause *polyglot.Error
	if !errors.As(errors.Unwrap(err), &cause) || !strings.Contains(cause.Message, "handled by Java") {
		t.Errorf("its cause: %v, want the panic's exception", errors.Unwrap(err))
	}
}

// TestCallbackGoexit: runtime.Goexit in a callback crosses Java and ends
// the calling goroutine, its defers run, even when Java catches it.
func TestCallbackGoexit(t *testing.T) {
	t.Parallel()
	must := checker(t)
	for _, via := range []string{"forEach", "FutureTask.run"} {
		var deferred, after bool
		done := make(chan struct{})
		go func() {
			defer close(done)
			defer func() { deferred = true }()
			exit := func() any { runtime.Goexit(); return nil }
			if via == "forEach" {
				newList(t, 1).Invoke("forEach", func(any) { exit() })
			} else {
				must(class(t, "java.util.concurrent.FutureTask").New(exit)).Invoke("run")
			}
			after = true
		}()
		<-done
		if !deferred || after {
			t.Errorf("%s: deferred %v, ran on %v; want the goroutine ended", via, deferred, after)
		}
	}
}

var errCallback = errors.New("the callback's error")

// TestCallbackError: a callback's non-nil trailing error crosses Java as an
// exception; back in Go it is an *Error that unwraps to that very error.
func TestCallbackError(t *testing.T) {
	t.Parallel()
	l := newList(t, 1, 2)
	wrapped := fmt.Errorf("wrapped: %w", errCallback)
	_, err := l.Invoke("forEach", func(x any) error {
		if x.(int) == 2 {
			return wrapped
		}
		return nil
	})
	var e *polyglot.Error
	if !errors.As(err, &e) || errors.Unwrap(err) != wrapped || !errors.Is(err, errCallback) {
		t.Fatalf("forEach: %v (%T), want an *Error unwrapping to the callback's error", err, err)
	}
	if e.Message != wrapped.Error() {
		t.Errorf("Message %q, want %q", e.Message, wrapped.Error())
	}
	if _, err := l.Invoke("forEach", func(any) error { return nil }); err != nil {
		t.Errorf("a nil error: %v", err)
	}
}

// TestCallbackOtherThread: a callback from a Java thread that is not the
// caller's (an executor's) runs on a goroutine of its own while the caller
// waits in join, which must give its P up for the callback to run
// (GOMAXPROCS=1). The executor runs several tasks on one thread.
func TestCallbackOtherThread(t *testing.T) {
	defer runtime.GOMAXPROCS(runtime.GOMAXPROCS(1))
	must := checker(t)
	pool := must(class(t, "java.util.concurrent.Executors").Invoke("newFixedThreadPool", 1))
	defer pool.Invoke("shutdown")
	me := goid()
	for i := 0; i < 3; i++ {
		ran := make(chan int, 1)
		f := must(class(t, "java.util.concurrent.CompletableFuture").Invoke("runAsync", func() { ran <- goid() }, pool))
		if _, err := f.Invoke("join"); err != nil {
			t.Fatalf("join %d: %v", i, err)
		}
		if id := <-ran; id == me {
			t.Errorf("the other thread's callback ran on the caller's goroutine %d", id)
		}
	}
}

// TestCallbackCommonPool: the same from the JDK's common pool, whose workers
// lose their thread locals after each task — Truffle's per-thread state among
// them (BUG-0430): every task's callback runs.
func TestCallbackCommonPool(t *testing.T) {
	must := checker(t)
	cf := class(t, "java.util.concurrent.CompletableFuture")
	for i := 0; i < 8; i++ {
		ran := make(chan int, 1)
		f := must(cf.Invoke("runAsync", func() { ran <- i }))
		if _, err := f.Invoke("join"); err != nil {
			t.Fatalf("join %d: %v", i, err)
		}
		if got := <-ran; got != i {
			t.Errorf("task %d ran %d", i, got)
		}
	}
}

// TestCallbackStress: many goroutines make calls that call back, park and
// call out, at GOMAXPROCS=2; every callback runs once, on its caller.
func TestCallbackStress(t *testing.T) {
	defer runtime.GOMAXPROCS(runtime.GOMAXPROCS(2))
	const goroutines, rounds = 32, 20
	var wg sync.WaitGroup
	tick := make(chan struct{})
	go func() {
		for i := 0; i < goroutines*rounds*3; i++ {
			tick <- struct{}{}
		}
	}()
	counts := make([]int, goroutines)
	for g := 0; g < goroutines; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			me := goid()
			l := newList(t, 1, 2, 3)
			for r := 0; r < rounds; r++ {
				_, err := l.Invoke("forEach", func(any) {
					<-tick
					if goid() != me {
						t.Errorf("a callback moved goroutines")
					}
					counts[g]++
					runtime.Gosched()
				})
				if err != nil {
					t.Errorf("forEach: %v", err)
					return
				}
			}
		}()
	}
	wg.Wait()
	for g, n := range counts {
		if n != rounds*3 {
			t.Errorf("goroutine %d: %d callbacks, want %d", g, n, rounds*3)
		}
	}
}

// TestAsFunc: As into a func type adapts an executable: arguments convert
// as Execute's (a variadic tail element by element), one result is the
// whole result and several an array's elements; a failure is the trailing
// error, or a panic with it.
func TestAsFunc(t *testing.T) {
	t.Parallel()
	must := checker(t)
	format := as[func(string, ...any) string](t, must(class(t, "java.lang.String").Get("format")))
	if s := format("%s-%d", "a", 3); s != "a-3" {
		t.Errorf("format = %q", s)
	}
	l := newList(t, 7, "x")
	pair := as[func() (int, string)](t, must(l.Get("toArray")))
	if n, s := pair(); n != 7 || s != "x" {
		t.Errorf("toArray as (int, string) = %d, %q", n, s)
	}
	get := as[func(int) (any, error)](t, must(l.Get("get")))
	if x, err := get(0); err != nil || x != 7 {
		t.Errorf("get(0) = %v, %v", x, err)
	}
	var e *polyglot.Error
	if _, err := get(9); !errors.As(err, &e) || e.Type != "java.lang.IndexOutOfBoundsException" {
		t.Errorf("get(9): %v, want the exception as the trailing error", err)
	}
	add := as[func(any)](t, must(l.Get("add")))
	add("y")
	if n := as[int](t, must(l.Invoke("size"))); n != 3 {
		t.Errorf("size after add = %d", n)
	}
	mustGet := as[func(int) any](t, must(l.Get("get")))
	func() {
		defer func() {
			if err, ok := recover().(error); !ok || !errors.As(err, &e) {
				t.Errorf("a failure without a trailing error panicked with %v", err)
			}
		}()
		mustGet(9)
	}()
	// Several results need an array of exactly that many elements.
	triple := as[func() (int, string, any)](t, must(l.Get("toArray")))
	if _, _, x := triple(); x != "y" {
		t.Errorf("toArray as three results: third %v", x)
	}
	short := as[func() (int, string)](t, must(l.Get("toArray")))
	func() {
		defer func() {
			if err, ok := recover().(error); !ok || !errors.Is(err, polyglot.ErrType) {
				t.Errorf("3 elements for 2 results: %v, want ErrType", err)
			}
		}()
		short()
	}()
	if _, err := polyglot.As[func()](newList(t)); !errors.Is(err, polyglot.ErrType) {
		t.Errorf("As[func()] of a non-executable: %v, want ErrType", err)
	}
}

// panicky is an error whose Error method panics.
type panicky struct{}

func (panicky) Error() string { panic("no text") }

// exiting is an error whose Error method ends its goroutine.
type exiting struct{}

func (exiting) Error() string { runtime.Goexit(); return "" }

// TestCallbackErrorText: Java reads the text of a callback's error (an
// ExecutionException formats its cause) on the calling goroutine, inside
// the foreign call; an Error method that panics gives a text saying so,
// never a panic in the Java frames; one that calls runtime.Goexit likewise.
func TestCallbackErrorText(t *testing.T) {
	t.Parallel()
	must := checker(t)
	for _, c := range []struct {
		err  error
		want string
	}{
		{errCallback, errCallback.Error()},
		{panicky{}, "message unavailable"},
		{exiting{}, "message unavailable"},
	} {
		task := must(class(t, "java.util.concurrent.FutureTask").New(func() (any, error) { return nil, c.err }))
		if _, err := task.Invoke("run"); err != nil {
			t.Fatalf("run: %v", err)
		}
		_, err := task.Invoke("get")
		var e *polyglot.Error
		if !errors.As(err, &e) || e.Type != "java.util.concurrent.ExecutionException" || !strings.Contains(e.Message, c.want) {
			t.Errorf("get: %v, want an ExecutionException whose message has %q", err, c.want)
		}
	}
}
