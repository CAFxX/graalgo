package syscalls

import (
	"fmt"
	"strconv"
	"strings"
)

// Check verifies t against the standard library's call sites (Scan) and
// returns one line per problem (none: the table is consistent with the
// source). The rules, each guarding a memory-safety property of the
// executor (risk R15):
//
//   - every entry has at least one site with its number, and every such
//     site names the entry's SYS_ constant (a wrong number would apply the
//     roles to another system call);
//   - at every argument position of every site, the site passes what the
//     entry declares: val for val (a word declared as a value but passed
//     a pointer would reach the kernel as a handle integer; a sel role is
//     a value the executor also restricts to the listed ones), cstr for
//     cstr, a byte buffer for bytes;
//   - a bytes role's length argument is uintptr(len(b)) of the very slice
//     the pointer points into (a length taken from elsewhere could run past
//     the Go object); a caller's pointer (*byte or unsafe.Pointer parameter)
//     has a caller's length, a value, which the executor checks against the
//     Go object at run time;
//   - a struct role's pointer is uintptr(unsafe.Pointer(x)) with x of
//     type *T, T the declared type, holding no pointer, of the declared
//     size on gc linux/amd64 (the executor copies exactly that many bytes:
//     a wrong size would read or write past the Go value);
//   - a site's argument beyond the entry's roles is a value;
//   - an enosys entry never reaches the kernel, so only its number and name
//     are checked against the sites, not their arguments;
//   - an iov role's pointer is &v[0] of a []syscall.Iovec (16 bytes an
//     element) counted by uintptr(len(v)), a msghdr role's is a
//     *syscall.Msghdr (56 bytes), an array role's a *T (or &v[0], counted
//     by len(v)) with T of the declared size: the layouts the executor
//     reads words from by offset;
//   - a number with several lines selects between them by one sel role: a
//     site that passes a constant selector must satisfy the variant that
//     lists it (a constant no variant lists is a request the executor
//     refuses), any other site some variant, and every variant must have an
//     accepted site unless it says abi (the kernel's layout, which no
//     standard-library call exercises: an entry of abi variants only needs
//     no site at all);
//   - a "site NAME NR" line makes the calls through a variable NAME (fcntl's
//     FcntlFlock) the sites of NR;
//   - a word the standard library's source calls a descriptor
//     ([descriptorName]) is fd in every entry and variant of its number: the
//     executor routes a context's standard descriptors by that role alone;
//   - sites inside the table's afterfork functions are skipped, which is sound
//     only while the table has no fork entry (checked), and every afterfork
//     exemption still has sites (checked: no stale exemption).
func Check(t *Table, sites []Site) []string {
	var problems []string
	child := map[string]int{}
	for _, f := range t.Child {
		child[f] = 0
	}
	byNr := map[int64][]Site{}
	for _, s := range sites {
		if n, ok := child[s.Func]; ok {
			child[s.Func] = n + 1
			continue
		}
		if nr, ok := t.Via[s.Name]; ok && s.Nr < 0 {
			s.Nr = int64(nr)
			s.Name = "" // named by the entry below
		}
		byNr[s.Nr] = append(byNr[s.Nr], s)
	}
	for _, f := range t.Child {
		if child[f] == 0 {
			problems = append(problems, fmt.Sprintf("afterfork %s: no raw system call site in that function (stale exemption)", f))
		}
	}
	if len(t.Child) > 0 {
		// The exemption is sound only while no process can be forked: a
		// child function's sites are reached after clone/vfork, which then
		// fail loudly as numbers missing from the table.
		for _, e := range t.Entries {
			switch e.Name {
			case "clone", "clone3", "vfork", "fork":
				problems = append(problems, fmt.Sprintf("%d %s: a fork entry with afterfork exemptions in the table: the exempted sites become reachable", e.Nr, e.Name))
			}
		}
	}
	bad := func(e Entry, format string, a ...any) {
		problems = append(problems, fmt.Sprintf("%d %s: %s", e.Nr, e.Name, fmt.Sprintf(format, a...)))
	}
	for i := 0; i < len(t.Entries); {
		j := i + 1
		for j < len(t.Entries) && t.Entries[j].Nr == t.Entries[i].Nr {
			j++
		}
		group := t.Entries[i:j]
		i = j
		e := group[0]
		ss := byNr[int64(e.Nr)]
		if len(ss) == 0 && !allABI(group) {
			bad(e, "no call site in the standard library issues system call %d: the entry is not derived from source", e.Nr)
			continue
		}
		accepted := make([]int, len(group))
		for _, s := range ss {
			// internal/syscall/unix names its numbers fooTrap; the kernel's name
			// may carry a prefix the Go constant drops (fstatatTrap is newfstatat).
			trap, isTrap := strings.CutSuffix(s.Name, "trap")
			if s.Name != "" && s.Name != e.Name && !(isTrap && trap != "" && strings.HasSuffix(strings.ReplaceAll(e.Name, "_", ""), strings.ReplaceAll(trap, "_", ""))) {
				bad(e, "%s issues %d as SYS_%s, not %s", s.Pos, e.Nr, s.Name, e.Name)
			}
			if e.ENOSYS {
				continue
			}
			var first []string
			ok := false
			for k, v := range group {
				if !offers(v, s) {
					continue
				}
				msgs := matchSite(v, s)
				if len(msgs) == 0 {
					accepted[k]++
					ok = true
					continue
				}
				if first == nil {
					first = msgs
				}
			}
			if !ok && first != nil {
				for _, m := range first {
					bad(e, "%s", m)
				}
			}
		}
		problems = append(problems, valDescriptors(group, ss)...)
		if len(group) > 1 {
			for k, v := range group {
				if accepted[k] == 0 && !v.ABI {
					bad(v, "variant %s has no call site in the standard library that it accepts: not derived from source (say abi if it is the kernel's layout)", v.Roles[v.Selector()])
				}
			}
		}
	}
	return problems
}

// valDescriptors reports the entries of one number that declare val a word
// some call site passes a descriptor in, once each.
func valDescriptors(group []Entry, sites []Site) []string {
	var problems []string
	for _, v := range group {
		for i, r := range v.Roles {
			if r.Kind != Val || r.FD {
				continue
			}
			for _, s := range sites {
				if i < len(s.Arg) && descriptorName(s.Arg[i], i) {
					problems = append(problems, fmt.Sprintf("%d %s: %s passes the descriptor %s at a%d, declared %s", v.Nr, v.Name, s.Pos, s.Arg[i], i+1, r))
					break
				}
			}
		}
	}
	return problems
}

// descriptorName reports whether the standard library names the integer it
// passes as argument word i (0-based) as a descriptor: fd, dirfd, oldfd, rfd,
// fd1 and every other ...fd (nfd is select's count), and the s the socket
// wrappers take first.
func descriptorName(name string, i int) bool {
	n := strings.ToLower(strings.TrimRight(name, "0123456789"))
	return strings.HasSuffix(n, "fd") && n != "nfd" || n == "s" && i == 0
}

func allABI(group []Entry) bool {
	for _, e := range group {
		if !e.ABI {
			return false
		}
	}
	return true
}

// offers reports whether site s can be a call of variant v: always for an
// entry without variants, and for a variant when the site's selector is not
// a constant or v lists it.
func offers(v Entry, s Site) bool {
	sel := v.Selector()
	if sel < 0 || sel >= len(s.HasConst) || !s.HasConst[sel] {
		return true
	}
	for _, x := range v.Roles[sel].Values {
		if x == s.Const[sel] {
			return true
		}
	}
	return false
}

// matchSite returns what site s passes that entry e does not declare.
func matchSite(e Entry, s Site) []string {
	var problems []string
	bad := func(format string, a ...any) { problems = append(problems, fmt.Sprintf(format, a...)) }
	for i, got := range s.Roles {
		arg := "a" + strconv.Itoa(i+1)
		if i >= len(e.Roles) {
			if got != "val" {
				bad("%s passes %s at %s, which the entry does not declare", s.Pos, got, arg)
			}
			continue
		}
		r := e.Roles[i]
		switch r.Kind {
		case Val, Sel:
			if got != "val" && !(r.FD && got == "uintptr-param") {
				bad("%s passes %s at %s, declared %s", s.Pos, got, arg, r)
			}
		case CStr:
			if got != "cstr" {
				bad("%s passes %s at %s, declared cstr", s.Pos, got, arg)
			}
		case Struct:
			if got != "ptr:"+r.Type {
				bad("%s passes %s at %s, declared %s", s.Pos, got, arg, r)
			} else if i >= len(s.Size) || s.Size[i] < 0 {
				bad("%s: %s at %s holds pointers, which a struct role does not translate", s.Pos, r.Type, arg)
			} else if s.Size[i] != r.Size {
				bad("%s: %s at %s is %d bytes, declared %d", s.Pos, r.Type, arg, s.Size[i], r.Size)
			}
		case Msghdr:
			if got != "ptr:"+msghdrType {
				bad("%s passes %s at %s, declared %s", s.Pos, got, arg, r)
			} else if s.Elem[i] != msghdrSize {
				bad("%s: %s at %s is %d bytes, the executor reads %d", s.Pos, msghdrType, arg, s.Elem[i], msghdrSize)
			}
		case Iov:
			problems = append(problems, matchBuf(r, s, i, "buf:"+iovecType, iovecSize)...)
		case Bytes:
			if r.Scale > 0 {
				if got == "ptr:"+r.Type { // the first element of a caller's slice, counted by a value
					if r.LenArg >= len(s.Roles) || s.Roles[r.LenArg] != "val" {
						bad("%s: the count of the %s array at %s is not a value", s.Pos, r.Type, arg)
					} else if s.Elem[i] != r.Scale {
						bad("%s: %s at %s is %d bytes, declared %d", s.Pos, r.Type, arg, s.Elem[i], r.Scale)
					}
					continue
				}
				problems = append(problems, matchBuf(r, s, i, "buf:"+r.Type, r.Scale)...)
				continue
			}
			if got == "byteptr-param" || got == "rawptr" {
				// A caller's *byte or unsafe.Pointer with a caller's length (readlen,
				// sendto's address): the static tie is not derivable. The length word
				// must be a value — or, for an indirect length, the designated
				// struct role, checked at its own position —, and the executor bounds
				// the buffer by the Go object at run time.
				if !r.LenIndirect && (r.LenArg >= len(s.Roles) || s.Roles[r.LenArg] != "val") {
					bad("%s: the length of the %s buffer at %s is not a value", s.Pos, got, arg)
				}
				continue
			}
			if r.LenIndirect {
				bad("%s passes %s at %s, an indirect length needs a caller's pointer", s.Pos, got, arg)
				continue
			}
			if got != "buf:byte" && got != "buf:uint8" {
				bad("%s passes %s at %s, declared %s", s.Pos, got, arg, r)
				continue
			}
			problems = append(problems, matchBuf(r, s, i, got, 1)...)
		}
	}
	if len(s.Roles) < len(e.Roles) {
		bad("%s passes %d arguments, the entry declares %d", s.Pos, len(s.Roles), len(e.Roles))
	}
	return problems
}

// matchBuf checks a buffer role (bytes, iov, array) against the site's
// argument i: the pointer is &v[0] of a slice of the elements `want` names
// (elemSize bytes each), and the count argument is uintptr(len(v)) of that
// slice.
func matchBuf(r Role, s Site, i int, want string, elemSize int64) []string {
	arg := "a" + strconv.Itoa(i+1)
	got := s.Roles[i]
	if got != want {
		return []string{fmt.Sprintf("%s passes %s at %s, declared %s", s.Pos, got, arg, r)}
	}
	if s.Elem[i] != elemSize {
		return []string{fmt.Sprintf("%s: %s at %s has %d-byte elements, the executor reads %d", s.Pos, want, arg, s.Elem[i], elemSize)}
	}
	if r.LenArg >= len(s.Len) || s.Buf[i] == "" || s.Len[r.LenArg] != s.Buf[i] {
		l := ""
		if r.LenArg < len(s.Len) {
			l = s.Len[r.LenArg]
		}
		return []string{fmt.Sprintf("%s: the length of the buffer %s at %s is not a%d = uintptr(len(%s)) (a%d is len(%s))",
			s.Pos, s.Buf[i], arg, r.LenArg+1, s.Buf[i], r.LenArg+1, l)}
	}
	return nil
}

// The pointer-holding layouts the executor translates by offset
// (graalgo/syscall/Part.java) and their sizes on linux/amd64.
const (
	iovecType  = "syscall.Iovec"
	iovecSize  = 16
	msghdrType = "syscall.Msghdr"
	msghdrSize = 56
)
