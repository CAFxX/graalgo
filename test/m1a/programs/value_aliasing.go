package main

// Aliasing under Go's value semantics: what copy elision and split pointer
// locals must preserve. Each check runs in a loop long enough to compile, so
// interpreted and compiled code are both held to gc's output.

type vec struct{ x, y, z int }

func (v vec) add(w vec) vec   { return vec{v.x + w.x, v.y + w.y, v.z + w.z} }
func (v vec) swap() vec       { return vec{v.y, v.x, v.z} }
func (v vec) bump() vec       { v.x += 100; return v }
func (v *vec) scale(k int)    { v.x *= k; v.y *= k; v.z *= k }
func (v vec) sum() int        { return v.x + v.y + v.z }
func (v vec) withX(x int) vec { v.x = x; return v }

type particle struct {
	pos, vel vec
	tag      [2]byte
	name     string
}

type box struct {
	arr [4]vec
	ps  []particle
}

type summer interface{ sum() int }

const rounds = 3000

// A pointer local into a slice element aliases the element, before and after
// writes through either name.
func elemAlias(ps []particle, i int) int {
	p := &ps[i]
	p.pos.x += 1
	ps[i].pos.y += 2
	p.vel = p.vel.add(p.pos)
	ps[i].vel.z -= p.pos.y
	p.tag[1]++
	return p.pos.x + p.pos.y + ps[i].vel.sum() + int(ps[i].tag[1])
}

// The pointer keeps the old backing array when append reallocates.
func appendDetach(n int) int {
	s := make([]vec, 1, 1)
	p := &s[0]
	s = append(s, vec{n, n, n})
	p.x = 7
	s[0].x = 9
	return p.x*10 + s[0].x + s[1].x
}

// A pointer into a local array sees later whole-array assignments.
func arrayOverwrite(k int) int {
	var a [4]vec
	p := &a[k&3]
	a = [4]vec{{1, 2, 3}, {4, 5, 6}, {7, 8, 9}, {10, 11, 12}}
	v := *p
	p.y = -1
	return v.sum() + a[k&3].y + p.z
}

// A pointer into a local struct field, the struct reassigned through a call
// result that reads the old value.
func fieldReassign(k int) int {
	q := particle{pos: vec{k, 1, 2}}
	p := &q.pos
	q = particle{pos: q.vel, vel: q.pos}
	p.z = 5
	return q.pos.sum()*1000 + q.vel.sum() + p.x
}

// A pointer local reassigned in a loop, and value copies taken through it.
func reassignLoop(ps []particle) int {
	t := 0
	p := &ps[0]
	for j := range ps {
		c := *p
		p = &ps[j]
		c.pos.x = 1000
		t += p.pos.x + c.pos.y
	}
	return t
}

// Through pointers: an interior pointer of an interior pointer.
func throughPtr(b *box, i int) int {
	p := &b.arr[i&3]
	q := &b.ps[i%len(b.ps)].vel
	p.x++
	q.y += p.x
	r := &p.y
	*r = q.y
	return b.arr[i&3].y + b.ps[i%len(b.ps)].vel.y
}

// A struct result stored into the struct it was computed from.
func selfStore(ps []particle, i int) int {
	ps[i].pos = ps[i].pos.swap()
	p := &ps[i]
	p.pos = p.pos.add(p.pos)
	p.vel = p.pos.swap().add(p.vel)
	return p.pos.sum() + p.vel.x
}

// Value receivers get copies; swaps read both sides first.
func receiversAndSwaps(ps []particle, i, j int) int {
	b := ps[i].pos.bump()
	a, c := ps[i].pos, ps[j].pos
	a, c = c, a
	ps[i], ps[j] = ps[j], ps[i]
	ps[i].pos.scale(2)
	return b.x - ps[i].pos.x + a.x - c.x + ps[j].pos.withX(1).x
}

// Closures capture variables, not values; a copy taken before is unaffected.
func closures(k int) int {
	v := vec{k, 2, 3}
	w := v
	f := func() int { return v.x }
	g := func() int { return w.x }
	v.x = 50
	w2 := v
	v = v.add(w2)
	return f()*1000 + g()*10 + w2.x
}

// Per-iteration range variables captured by closures outlive their iteration;
// a struct one copied out of the array is not the element.
func capturedRange(k int) int {
	arr := [3]vec{{k, 1, 2}, {3, 4, 5}, {6, 7, 8}}
	var fs []func() int
	for i, v := range arr {
		if i == 1 {
			continue
		}
		fs = append(fs, func() int { v.y += i; return v.x + v.y })
		arr[i].x = -1
	}
	n := 0
	for _, f := range fs {
		n = n*31 + f() + f()
	}
	return n + arr[0].x + arr[2].x
}

// The same over a slice, a map and a channel of structs, with labeled
// continue and break of the outer loop: each per-iteration variable is its
// own, also when the iteration is left early.
func capturedKinds(k int) int {
	s := []vec{{k, 1, 1}, {2, k, 2}, {3, 3, k}}
	m := map[int]vec{0: {k, 0, 0}, 1: {0, k, 0}}
	ch := make(chan vec, 3)
	for _, v := range s {
		ch <- v
	}
	close(ch)
	var fs []func() int
outer:
	for i, v := range s {
		for j, w := range s {
			if j > i {
				continue outer
			}
			if v.x == 3 && j == 1 {
				break outer
			}
			fs = append(fs, func() int { v.x++; return v.x*10 + w.y })
		}
	}
	for key, v := range m {
		if key == 1 {
			continue
		}
		fs = append(fs, func() int { v.y += 5; return v.y })
	}
	for v := range ch {
		fs = append(fs, func() int { v.z *= 2; return v.z })
		s[0].z = -7 // the channel received copies
	}
	n := 0
	for _, f := range fs {
		n = n*7 + f() + f()
	}
	return n%100003 + s[0].x + s[0].z
}

// Spilled struct and string operands: a switch on a struct tag and a map
// op-assignment whose key comes from a call.
func spilled(k int) int {
	n := 0
	key := func(i int) string { return string(rune('a' + i%3)) }
	m := map[string]int{}
	for i := 0; i < 6; i++ {
		v := vec{i % 3, k % 2, 0}
		switch v.add(vec{0, 0, 0}) {
		case vec{0, 0, 0}, vec{1, 1, 0}:
			n += 10
		case vec{2, k % 2, 0}:
			n += 100
		default:
			n++
		}
		m[key(i)] += v.x + i
	}
	return n*1000 + m["a"]*100 + m["b"]*10 + m["c"]
}

func show(v vec, out *int) { *out += v.x }

// Deferred calls evaluate their arguments at the defer statement.
func deferred(k int) (out int) {
	v := vec{k, 0, 0}
	defer show(v, &out)
	p := &v
	p.x = 99
	defer show(*p, &out)
	v.x = 1
	return 0
}

// Ranging over an array value ranges over a copy; over a pointer, the array.
func ranges(k int) int {
	arr := [3]vec{{1, 0, 0}, {2, 0, 0}, {3, 0, 0}}
	t := 0
	for i, e := range arr {
		arr[2].x = 100 + k
		t += e.x * (i + 1)
	}
	for i, e := range &arr {
		arr[2].x = 200 + k
		t += e.x * (i + 1)
	}
	for i := range arr {
		p := &arr[i]
		p.y = t
	}
	return t + arr[1].y
}

// An interface holds a copy of the struct.
func ifaces(k int) int {
	v := vec{k, 1, 1}
	var s summer = v
	var a any = v
	p := &v
	p.x = 1000
	u := a.(vec)
	u.y = 77
	return s.sum() + a.(vec).y + u.y + v.x
}

// A goroutine receives copies of its arguments.
func goroutine(k int, ch chan int) int {
	v := vec{k, 0, 0}
	arr := [2]vec{v, v}
	go func(v vec, arr [2]vec) {
		ch <- v.x + arr[1].x
	}(v, arr)
	p := &arr[1]
	p.x = 500
	v.x = 600
	return <-ch
}

// A recovered panic value is a copy made at the panic.
func recovered(k int) (r int) {
	v := vec{k, 0, 0}
	defer func() {
		p := &v
		p.x = -1
		e := recover()
		r = e.(vec).x*10 + v.x
	}()
	panic(v)
}

// The address of an element past the end panics before anything is stored.
func outOfRange(ps []particle, i int) (msg string) {
	defer func() {
		if e := recover(); e != nil {
			msg = e.(error).Error()
		}
	}()
	p := &ps[i]
	p.pos.x = 1
	return "no panic"
}

// A nil pointer's field address panics.
func nilField(b *box) (msg string) {
	defer func() {
		if e := recover(); e != nil {
			msg = e.(error).Error()
		}
	}()
	p := &b.arr[1]
	p.x = 1
	return "no panic"
}

// Pointer identity of element addresses is preserved as map keys.
func identities(ps []particle) int {
	m := map[*particle]int{}
	for i := range ps {
		m[&ps[i]] = i
	}
	n := 0
	for i := range ps {
		if m[&ps[i]] == i {
			n++
		}
	}
	q := &ps[0]
	return n*10 + len(m) + m[q]
}

func main() {
	ps := make([]particle, 8)
	for i := range ps {
		ps[i] = particle{vec{i, i * 2, i * 3}, vec{1, -1, 2}, [2]byte{byte(i), 0}, "p"}
	}
	b := &box{ps: ps[:5]}
	ch := make(chan int)
	var t [16]int
	for k := 0; k < rounds; k++ {
		i := k & 7
		t[0] += elemAlias(ps, i)
		t[1] += appendDetach(k)
		t[2] += arrayOverwrite(k)
		t[3] += fieldReassign(k)
		t[4] += reassignLoop(ps)
		t[5] += throughPtr(b, k)
		t[6] += selfStore(ps, i)
		t[7] += receiversAndSwaps(ps, i, (i+3)&7)
		t[8] += closures(k)
		t[9] += deferred(k)
		t[10] += ranges(k)
		t[11] += ifaces(k)
		t[12] += recovered(k)
		t[13] += identities(ps)
		t[15] += capturedRange(k)%1000 + capturedKinds(k)%1000 + spilled(k)
		if k%100 == 0 {
			t[14] += goroutine(k, ch)
		}
		// Keep the values bounded: the checks are about aliasing, not overflow.
		for j := range ps {
			ps[j].pos = ps[j].pos.withX(ps[j].pos.x % 1000)
			ps[j].pos.y %= 1000
			ps[j].pos.z %= 1000
			ps[j].vel = vec{ps[j].vel.x % 100, ps[j].vel.y % 100, ps[j].vel.z % 100}
		}
	}
	for i, v := range t {
		println(i, v)
	}
	println(outOfRange(ps, 8))
	println(nilField(nil))
	println(ps[3].pos.x, ps[3].pos.y, ps[3].vel.z, ps[3].tag[1], ps[3].name)
}
