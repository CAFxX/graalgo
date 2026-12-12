// Dead frame slots in bodies with goto and across continue (performance.md
// §8.12): a statement list with goto targets clears, at each jump, the
// locals the jump leaves or that the code from the target declares again; a
// loop clears its body's locals after each pass, continue included; lists
// without targets clear as in any body. Every local here is read where it is
// still live — after a backward goto, after a label it was declared before,
// through closures and pointers made on earlier passes — so a premature clear
// shows as a wrong value or a nil dereference.
package main

type inst struct {
	op, out, arg int
	r            byte
}

type job struct {
	pc, pos int
	alt     bool
}

type vec struct{ x, y int }

// A backtracker in regexp's shape: jobs on a stack, goto between labels, a
// pointer into the program held across the jump.
func backtrack(prog []inst, s string) (int, int) {
	jobs := []job{{0, 0, false}}
	visits := 0
	for len(jobs) > 0 {
		l := len(jobs) - 1
		pc, pos, alt := jobs[l].pc, jobs[l].pos, jobs[l].alt
		jobs = jobs[:l]
		goto Skip
	Check:
		visits++
		if visits > 10000 {
			return -1, visits
		}
	Skip:
		in := &prog[pc]
		switch in.op {
		case 0: // alternative
			if alt {
				alt = false
				pc = in.arg
				goto Check
			}
			jobs = append(jobs, job{pc, pos, true})
			pc = in.out
			goto Check
		case 1: // byte
			if pos >= len(s) || s[pos] != in.r {
				continue
			}
			pos++
			pc = in.out
			goto Check
		case 2: // match
			return pos, visits
		}
	}
	return -2, visits
}

// Locals declared before and after a label, a nested scope, struct values and
// closures across backward gotos.
func passes() (int, []func() int) {
	var fs []func() int
	total := 0
	n := 0
	acc := vec{1, 2}
Again:
	v := vec{n, n * n} // declared after the label: a new variable each pass
	p := &v
	fs = append(fs, func() int { return p.x*100 + p.y })
	if n%2 == 0 {
		w := vec{acc.x + v.x, acc.y + v.y} // nested scope
		acc = w
	}
	total += p.x + acc.y
	n++
	if n < 6 {
		goto Again
	}
	return total + acc.x, fs
}

// A forward goto past a nested block and a backward one into a loop's
// enclosing list (re-entering the loop).
func reenter(xs []vec) int {
	sum := 0
	round := 0
Top:
	for i := range xs {
		e := xs[i] // per pass
		q := &xs[i]
		if e.x < 0 {
			goto Out
		}
		q.y += e.x
		sum += q.y
	}
	round++
	if round < 3 {
		goto Top
	}
Out:
	return sum + round
}

// continue past the clears that follow statements; labeled continue from an
// inner loop; per-iteration range variables captured with goto in the body.
func cont(xs []vec) (int, []func() vec) {
	var keep []func() vec
	sum := 0
outer:
	for i, v := range xs {
		p := &xs[i]
		k := vec{v.x * 2, v.y}
		keep = append(keep, func() vec { return k })
		if v.x%3 == 0 {
			continue
		}
		for j := 0; j < 3; j++ {
			t := vec{j, p.x}
			if t.y > 5 && j == 1 {
				continue outer
			}
			sum += t.x + t.y
		}
		if v.y == 7 {
			goto skip
		}
		sum += k.x
	skip:
		sum += p.y
	}
	return sum, keep
}

// A switch with clause locals and a defer inside a goto loop.
func clauses(n int) (r int) {
	i := 0
loop:
	switch m := i % 3; m {
	case 0:
		a := vec{i, m}
		defer func() { r += a.x }()
	case 1:
		b := &vec{i, i}
		r += b.y
	default:
		r -= m
	}
	i++
	if i < n {
		goto loop
	}
	return r
}

func main() {
	prog := []inst{
		{op: 0, out: 1, arg: 3}, // 0: alt(1, 3)
		{op: 1, out: 0, r: 'a'}, // 1: 'a' -> 0
		{op: 2},                 // 2: match
		{op: 1, out: 2, r: 'b'}, // 3: 'b' -> match
	}
	for _, s := range []string{"aab", "b", "aaac", "", "ab"} {
		pos, visits := backtrack(prog, s)
		println("backtrack", s, pos, visits)
	}
	// Hot: the loops compile, and the same answers must come out.
	h := 0
	for r := 0; r < 4000; r++ {
		p, v := backtrack(prog, "aaaaaaaaab")
		h += p + v
	}
	println("hot", h)

	t, fs := passes()
	println("passes", t)
	for _, f := range fs {
		print(f(), " ")
	}
	println()

	xs := []vec{{1, 2}, {3, 4}, {5, 6}}
	println("reenter", reenter(xs), xs[0].y, xs[2].y)
	println("reenter neg", reenter([]vec{{1, 1}, {-1, 0}, {2, 2}}))

	ys := []vec{{1, 7}, {3, 1}, {4, 7}, {6, 2}, {7, 3}}
	s, keep := cont(ys)
	println("cont", s)
	for _, f := range keep {
		k := f()
		print(k.x, ",", k.y, " ")
	}
	println()
	c := 0
	for r := 0; r < 3000; r++ {
		v, _ := cont(ys)
		c += v + clauses(r%10)
	}
	println("hot2", c, clauses(7))
}
