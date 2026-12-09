package main

// Package variables on hot paths: compiled code reads a package's variables
// through an object it holds as a constant (performance.md §8.10), so every
// read must still see the latest write — its own, a callee's, a pointer's, a
// closure's, another goroutine's after a handoff. Each check runs in a loop
// long enough that its code may compile (not guaranteed under background
// compilation: test/jit/peguard's guardGlobals is the compiled check), and
// the output is held to gc's.

type point struct{ x, y int }

var (
	text    = "héllo, wörld ✓ "
	table   = [8]int{3, 1, 4, 1, 5, 9, 2, 6}
	origin  = point{1, 2}
	nums    = []int{10, 20, 30}
	counts  = map[string]int{}
	ptr     *point
	boxed   = any(7)
	fn      = func(a int) int { return a + 1 }
	total   int
	derived = base * 2 // initialized after base: dependency order, not source order
	base    = initBase()
)

func initBase() int { return len(text) }

// scan reads the string variable by byte and by rune.
func scan() int {
	t := 0
	for i := 0; i < len(text); i++ {
		if text[i] == ' ' {
			t += table[i&7]
		}
	}
	for _, r := range text {
		t += int(r) & 15
	}
	return t
}

// retext reassigns the string the caller's loop is reading.
func retext(i int) {
	if i%3 == 0 {
		text = "ab "
	} else {
		text = "héllo, wörld ✓ "
	}
}

// rereads: a loop whose callee writes the variable it reads must see each write.
func rereads() int {
	t := 0
	for i := 0; i < 30; i++ {
		t += len(text)
		retext(i)
		t += len(text) * 3
	}
	return t
}

// throughPointers writes package variables through pointers and reads them directly.
func throughPointers(k int) int {
	p := &origin
	q := &table[k&7]
	s := &nums[k%len(nums)]
	p.x += k
	*q += 1
	*s -= 2
	ptr = p
	return origin.x + table[k&7] + nums[k%len(nums)] + ptr.y
}

// closures capture nothing: they name package variables.
func closures(k int) int {
	inc := func() { total += k }
	get := func() int { return total }
	inc()
	inc()
	old := fn
	fn = func(a int) int { return old(a) * 2 }
	r := fn(k) + get()
	fn = old
	return r
}

// handoff: a goroutine writes package variables; the channel receive orders them.
func handoff(k int) int {
	done := make(chan bool)
	go func() {
		counts["g"] += k
		boxed = k * 3
		origin.y = k
		done <- true
	}()
	<-done
	return counts["g"] + boxed.(int) + origin.y
}

func main() {
	println("init", base, derived)
	h := 0
	for round := 0; round < 2000; round++ {
		h = h*31 + scan()
		h = h*31 + rereads()
		h = h*31 + throughPointers(round)
		h = h*31 + closures(round)
		h = h*31 + handoff(round)
	}
	println("hash", h)
	println("text", text, "origin", origin.x, origin.y, "table", table[0], table[7])
	println("nums", nums[0], nums[1], nums[2], "total", total, "counts", counts["g"], "any", boxed.(int))
	println("fn", fn(1), "ptr", ptr == &origin)
}
