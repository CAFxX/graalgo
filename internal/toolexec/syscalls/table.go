// Package syscalls is the syscall role table of graalgo's executor
// (docs/arch/toolexec-design.md §5.6, W8a; abi-spike.md §2.3): table.txt
// is the single source of truth; this package parses it, generates the Java
// table from it (`go generate ./syscalls`) and checks it against the
// argument roles derived from the standard library's own call sites (Scan,
// Check) — the R15 gate: a wrong entry is memory-unsafe.
package syscalls

//go:generate go run ./gen

import (
	_ "embed"
	"fmt"
	"sort"
	"strconv"
	"strings"
)

//go:embed table.txt
var tableText string

// Kind is a role's kind.
type Kind int

const (
	Val Kind = iota
	CStr
	Bytes
	// Struct: a pointer to one pointer-free Go value of a named type and a
	// fixed size (an Rlimit, a Timespec): copied in, and back after a
	// successful call when the kernel writes it.
	Struct
	// Sel: an integer that selects what the call's other words mean (the
	// command of fcntl): only the listed values are executed, with the
	// roles of the entry; any other value is a fatal error.
	Sel
	// Iov: a pointer to an array of syscall.Iovec ({Base *byte; Len uint64},
	// 16 bytes) whose count is argument LenArg; every element's base points
	// into a Go object of its own. Dir says whether the kernel writes the
	// buffers (readv, recvmsg).
	Iov
	// Msghdr: a pointer to a syscall.Msghdr (56 bytes): a name, an iovec
	// array and control data, each a pointer into a Go object, with their
	// lengths in the header. Dir says whether the kernel writes the buffers
	// and the header's lengths and flags (recvmsg).
	Msghdr
)

// Dir is the direction of a buffer.
type Dir int

const (
	In Dir = iota
	Out
)

func (d Dir) String() string {
	if d == Out {
		return "out"
	}
	return "in"
}

// Role is what one argument word is.
type Role struct {
	Kind Kind
	// Bytes: the 0-based index of the length argument, the direction and,
	// for Out, whether the kernel fills only r1 bytes.
	LenArg       int
	Dir          Dir
	FilledResult bool
	// OnEINTR: an out struct the kernel writes also when the call fails
	// with EINTR (nanosleep's remaining time).
	OnEINTR bool
	// LenIndirect: the length is not the value of argument LenArg but the
	// 32-bit value the pointer at that argument designates (getsockopt's
	// optlen); that argument is a struct role of 4 bytes.
	LenIndirect bool
	// Struct: the pointee type as the scan names it ("syscall.Rlimit") and
	// its size in bytes; Dir is the direction. A Bytes role with Scale > 0 is
	// an array of Type, Scale bytes each (getgroups' []Gid_t): its length is
	// the element count in argument LenArg.
	Type  string
	Size  int64
	Scale int64
	// FD: a Val that is a descriptor of the program (a dirfd too; AT_FDCWD
	// passes through): the executor tells descriptors from other integers by
	// it, and a site may take one from a caller's uintptr parameter
	// (os.File.Fd() is a uintptr).
	FD bool
	// Sel: the values the executor accepts.
	Values []int64
}

func (r Role) String() string {
	switch r.Kind {
	case CStr:
		return "cstr"
	case Val:
		if r.FD {
			return "fd"
		}
		return "val"
	case Sel:
		v := make([]string, len(r.Values))
		for i, x := range r.Values {
			v[i] = strconv.FormatInt(x, 10)
		}
		return "sel(" + strings.Join(v, ",") + ")"
	case Struct:
		eintr := ""
		if r.OnEINTR {
			eintr = ",eintr"
		}
		return fmt.Sprintf("struct(%s,%d,%s%s)", r.Type, r.Size, r.Dir, eintr)
	case Iov:
		return fmt.Sprintf("iov(%d,%s)", r.LenArg+1, r.Dir)
	case Msghdr:
		return fmt.Sprintf("msghdr(%s)", r.Dir)
	case Bytes:
		if r.Scale > 0 {
			return fmt.Sprintf("array(%d,%s,%d,%s)", r.LenArg+1, r.Type, r.Scale, r.Dir)
		}
		star := ""
		if r.LenIndirect {
			star = "*"
		}
		if r.Dir == In {
			return fmt.Sprintf("bytes(%s%d,in)", star, r.LenArg+1)
		}
		f := "all"
		if r.FilledResult {
			f = "result"
		}
		return fmt.Sprintf("bytes(%s%d,out,%s)", star, r.LenArg+1, f)
	}
	return "val"
}

// Entry is one system call.
type Entry struct {
	Nr   int
	Name string
	// ENOSYS: graalgo does not implement the call; the executor answers it
	// with errno ENOSYS without entering the kernel. The entry has no roles.
	ENOSYS   bool
	MayBlock bool
	// Ready: for a may-block call on the descriptor a1, the readiness that
	// makes it return without waiting — 'r' (readable) or 'w' (writable);
	// 0 when the entry names none.
	Ready byte
	Roles []Role
	// ABI: the entry (a selector variant) is the kernel's ABI as no call of
	// the standard library exercises it (a terminal ioctl, prctl): the gate
	// derives nothing for it from source and only checks that no site
	// contradicts it. See table.txt.
	ABI bool
}

// Selector is the 0-based index of the entry's sel role, or -1. Entries of
// one number are variants: each has a sel role at the same index with
// disjoint values, and the call's other words mean what the variant says.
func (e Entry) Selector() int {
	for i, r := range e.Roles {
		if r.Kind == Sel {
			return i
		}
	}
	return -1
}

// Table is a parsed role table, sorted by number.
type Table struct {
	Entries []Entry
	// Child lists the functions (go/types full names) whose system calls
	// run only after a fork succeeded: their sites are not checked (see
	// table.txt, "afterfork").
	Child []string
	// Via maps the name of a variable that holds a system call number
	// (syscall.fcntl64Syscall) to the number: calls through it are sites of
	// that entry ("site NAME NR" in table.txt).
	Via map[string]int
}

// Default is the table compiled into this binary.
var Default = mustParse(tableText)

func mustParse(text string) *Table {
	t, err := Parse(text)
	if err != nil {
		panic(err)
	}
	return t
}

// Parse parses the table format of table.txt.
func Parse(text string) (*Table, error) {
	t := &Table{}
	seenNr := map[int]bool{}
	seenName := map[string]bool{}
	for i, line := range strings.Split(text, "\n") {
		if j := strings.IndexByte(line, '#'); j >= 0 {
			line = line[:j]
		}
		f := strings.Fields(line)
		if len(f) == 0 {
			continue
		}
		bad := func(format string, a ...any) error {
			return fmt.Errorf("table.txt:%d: %s", i+1, fmt.Sprintf(format, a...))
		}
		if f[0] == "site" {
			nr, err := strconv.Atoi(f[len(f)-1])
			if len(f) != 3 || err != nil || nr < 0 {
				return nil, bad("want site NAME NR")
			}
			if t.Via == nil {
				t.Via = map[string]int{}
			}
			t.Via[strings.ToLower(f[1])] = nr
			continue
		}
		if f[0] == "afterfork" {
			if len(f) != 2 {
				return nil, bad("want afterfork FUNC")
			}
			t.Child = append(t.Child, f[1])
			continue
		}
		if len(f) < 3 {
			return nil, bad("want NR NAME BLOCK ROLE...")
		}
		nr, err := strconv.Atoi(f[0])
		if err != nil || nr < 0 {
			return nil, bad("bad number %q", f[0])
		}
		e := Entry{Nr: nr, Name: f[1]}
		switch f[2] {
		case "block":
			e.MayBlock = true
		case "rd", "wr":
			e.MayBlock = true
			e.Ready = f[2][0]
		case "-":
		case "enosys":
			if len(f) != 3 {
				return nil, bad("%s: an enosys entry declares no roles", e.Name)
			}
			e.ENOSYS = true
		default:
			return nil, bad("BLOCK is %q, want block, rd, wr, - or enosys", f[2])
		}
		words := f[3:]
		if n := len(words); n > 0 && words[n-1] == "abi" {
			e.ABI = true
			words = words[:n-1]
		}
		if len(words) > 6 {
			return nil, bad("more than six roles")
		}
		for _, r := range words {
			role, err := parseRole(r)
			if err != nil {
				return nil, bad("%v", err)
			}
			e.Roles = append(e.Roles, role)
		}
		for k, r := range e.Roles {
			if r.Kind == Iov {
				if r.LenArg >= len(e.Roles) || r.LenArg == k || e.Roles[r.LenArg].Kind != Val || e.Roles[r.LenArg].FD {
					return nil, bad("%s: count argument %d is not a val role of the entry", r, r.LenArg+1)
				}
			}
			if r.Kind != Bytes {
				continue
			}
			if r.LenArg >= len(e.Roles) || r.LenArg == k {
				return nil, bad("%s: length argument %d is not a role of the entry", r, r.LenArg+1)
			}
			if lr := e.Roles[r.LenArg]; r.LenIndirect && (lr.Kind != Struct || lr.Size != 4) {
				return nil, bad("%s: length argument %d is not a 4-byte struct role", r, r.LenArg+1)
			} else if !r.LenIndirect && (lr.Kind != Val || lr.FD) {
				return nil, bad("%s: length argument %d is not a val role of the entry", r, r.LenArg+1)
			}
		}
		if e.Ready != 0 && (len(e.Roles) == 0 || !e.Roles[0].FD) {
			// a1 is the descriptor that is polled; the transfer length, when
			// the call has one, is the first buffer's (a write the pipe has
			// room for does not wait).
			return nil, bad("%s: rd/wr needs a descriptor at a1", e.Name)
		}
		if e.ABI && e.ENOSYS {
			return nil, bad("%s: an enosys entry has no layout to be the kernel's", e.Name)
		}
		if seenNr[nr] || seenName[e.Name] {
			if err := t.addVariant(e); err != nil {
				return nil, bad("%v", err)
			}
			continue
		}
		seenNr[nr], seenName[e.Name] = true, true
		t.Entries = append(t.Entries, e)
	}
	sort.SliceStable(t.Entries, func(i, j int) bool { return t.Entries[i].Nr < t.Entries[j].Nr })
	return t, nil
}

// addVariant adds e, the second or later line of its number: lines of one
// number are variants selected by one sel role, at the same index in all of
// them, with disjoint values (the first line must have one, too).
func (t *Table) addVariant(e Entry) error {
	sel := e.Selector()
	found := false
	for _, o := range t.Entries {
		if o.Nr != e.Nr {
			continue
		}
		found = true
		switch {
		case o.Name != e.Name:
			return fmt.Errorf("duplicate entry %d %s (%s)", e.Nr, e.Name, o.Name)
		case sel < 0 || o.Selector() != sel:
			return fmt.Errorf("%s: the variants of a number select by a sel role at one index", e.Name)
		}
		for _, v := range e.Roles[sel].Values {
			for _, w := range o.Roles[sel].Values {
				if v == w {
					return fmt.Errorf("%s: selector value %d is in two variants", e.Name, v)
				}
			}
		}
	}
	if !found {
		return fmt.Errorf("duplicate entry %d %s", e.Nr, e.Name)
	}
	t.Entries = append(t.Entries, e)
	return nil
}

func parseRole(s string) (Role, error) {
	switch s {
	case "val":
		return Role{Kind: Val}, nil
	case "fd":
		return Role{Kind: Val, FD: true}, nil
	case "cstr":
		return Role{Kind: CStr}, nil
	}
	if strings.HasPrefix(s, "sel(") && strings.HasSuffix(s, ")") {
		r := Role{Kind: Sel}
		for _, v := range strings.Split(s[len("sel("):len(s)-1], ",") {
			n, err := strconv.ParseInt(v, 0, 64)
			if err != nil {
				return Role{}, fmt.Errorf("%s: want sel(VALUE,...)", s)
			}
			r.Values = append(r.Values, n)
		}
		return r, nil
	}
	if strings.HasPrefix(s, "struct(") && strings.HasSuffix(s, ")") {
		p := strings.Split(s[len("struct("):len(s)-1], ",")
		bad := fmt.Errorf("%s: want struct(TYPE,SIZE,in), struct(TYPE,SIZE,out) or struct(TYPE,SIZE,out,eintr)", s)
		eintr := len(p) == 4 && p[2] == "out" && p[3] == "eintr"
		if (len(p) != 3 && !eintr) || p[0] == "" || strings.ContainsAny(p[0], " ()") {
			return Role{}, bad
		}
		n, err := strconv.ParseInt(p[1], 10, 64)
		if err != nil || n < 1 || n > 4096 {
			return Role{}, fmt.Errorf("%s: bad size", s)
		}
		r := Role{Kind: Struct, Type: p[0], Size: n, OnEINTR: eintr}
		switch p[2] {
		case "in":
		case "out":
			r.Dir = Out
		default:
			return Role{}, bad
		}
		return r, nil
	}
	if s == "msghdr(in)" || s == "msghdr(out)" {
		r := Role{Kind: Msghdr}
		if s == "msghdr(out)" {
			r.Dir = Out
		}
		return r, nil
	}
	if strings.HasPrefix(s, "iov(") && strings.HasSuffix(s, ")") {
		p := strings.Split(s[len("iov("):len(s)-1], ",")
		n, err := strconv.Atoi(p[0])
		if len(p) != 2 || err != nil || n < 1 || n > 6 || (p[1] != "in" && p[1] != "out") {
			return Role{}, fmt.Errorf("%s: want iov(COUNT,in) or iov(COUNT,out)", s)
		}
		r := Role{Kind: Iov, LenArg: n - 1}
		if p[1] == "out" {
			r.Dir = Out
		}
		return r, nil
	}
	if strings.HasPrefix(s, "array(") && strings.HasSuffix(s, ")") {
		p := strings.Split(s[len("array("):len(s)-1], ",")
		n, err := strconv.Atoi(p[0])
		bad := fmt.Errorf("%s: want array(COUNT,TYPE,SIZE,in) or array(COUNT,TYPE,SIZE,out)", s)
		if len(p) != 4 || err != nil || n < 1 || n > 6 || p[1] == "" || strings.ContainsAny(p[1], " ()") || (p[3] != "in" && p[3] != "out") {
			return Role{}, bad
		}
		size, err := strconv.ParseInt(p[2], 10, 64)
		if err != nil || size < 2 || size > 4096 {
			return Role{}, bad
		}
		r := Role{Kind: Bytes, LenArg: n - 1, Type: p[1], Scale: size}
		if p[3] == "out" {
			r.Dir = Out
		}
		return r, nil
	}
	if !strings.HasPrefix(s, "bytes(") || !strings.HasSuffix(s, ")") {
		return Role{}, fmt.Errorf("unknown role %q", s)
	}
	p := strings.Split(s[len("bytes("):len(s)-1], ",")
	indirect := strings.HasPrefix(p[0], "*")
	n, err := strconv.Atoi(strings.TrimPrefix(p[0], "*"))
	if err != nil || n < 1 || n > 6 {
		return Role{}, fmt.Errorf("%s: bad length argument", s)
	}
	r := Role{Kind: Bytes, LenArg: n - 1, LenIndirect: indirect}
	switch {
	case len(p) == 2 && p[1] == "in":
		r.Dir = In
	case len(p) == 3 && p[1] == "out" && (p[2] == "result" || p[2] == "all"):
		r.Dir = Out
		r.FilledResult = p[2] == "result"
	default:
		return Role{}, fmt.Errorf("%s: want bytes(LEN,in), bytes(LEN,out,result) or bytes(LEN,out,all), LEN optionally *LEN", s)
	}
	return r, nil
}
