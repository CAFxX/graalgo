package main

// defer recover(): run at its function's normal exit it acts as called by
// that function, so it recovers when that function is itself the deferred
// call a panic runs; run by a panic unwinding its function it is a no-op
// (gc; GOROOT/test/recover1.go).
// verifies: GG-0070 (recover only when called directly by a deferred function)

func mustNotRecover(tag string) {
	if v := recover(); v != nil {
		println(tag, "spurious recover", v.(int))
	}
}

func mustRecover(tag string, want int) {
	v := recover()
	if v == nil || v.(int) != want {
		println(tag, "missing recover", want)
		return
	}
	println(tag, "recovered", want)
}

func oneDeferredCall() {
	defer mustNotRecover("single")
	defer func() {
		defer recover()
	}()
	panic(5)
}

func sequential() {
	defer mustNotRecover("sequential")
	defer func() {
		defer recover() // runs after mustRecover stops panic 3: recovers 2
		defer mustRecover("sequential-inner", 3)
		panic(3)
	}()
	panic(2)
}

func swapped() {
	defer mustRecover("swapped-outer", 2)
	defer func() {
		defer mustRecover("swapped-inner", 3)
		defer recover() // run by panic 3: a no-op
		panic(3)
	}()
	panic(2)
}

func notDeferredCaller() (r any) {
	defer func() {
		if v := recover(); v != nil {
			r = v
		}
	}()
	defer recover() // the function is not a panic's deferred call: a no-op
	return "normal"
}

func main() {
	oneDeferredCall()
	sequential()
	swapped()
	println(notDeferredCaller().(string))
	println("done")
}
