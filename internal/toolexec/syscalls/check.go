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
	for _, e := range t.Entries {
		ss := byNr[int64(e.Nr)]
		if len(ss) == 0 {
			bad(e, "no call site in the standard library issues system call %d: the entry is not derived from source", e.Nr)
			continue
		}
		for _, s := range ss {
			// internal/syscall/unix names its numbers fooTrap; the kernel's name
			// may carry a prefix the Go constant drops (fstatatTrap is newfstatat).
			trap, isTrap := strings.CutSuffix(s.Name, "trap")
			if s.Name != e.Name && !(isTrap && trap != "" && strings.HasSuffix(strings.ReplaceAll(e.Name, "_", ""), strings.ReplaceAll(trap, "_", ""))) {
				bad(e, "%s issues %d as SYS_%s, not %s", s.Pos, e.Nr, s.Name, e.Name)
			}
			if e.ENOSYS {
				continue
			}
			for i, got := range s.Roles {
				arg := "a" + strconv.Itoa(i+1)
				if i >= len(e.Roles) {
					if got != "val" {
						bad(e, "%s passes %s at %s, which the entry does not declare", s.Pos, got, arg)
					}
					continue
				}
				r := e.Roles[i]
				switch r.Kind {
				case Val, Sel:
					if got != "val" {
						bad(e, "%s passes %s at %s, declared %s", s.Pos, got, arg, r)
					}
				case CStr:
					if got != "cstr" {
						bad(e, "%s passes %s at %s, declared cstr", s.Pos, got, arg)
					}
				case Struct:
					if got != "ptr:"+r.Type {
						bad(e, "%s passes %s at %s, declared %s", s.Pos, got, arg, r)
					} else if i >= len(s.Size) || s.Size[i] < 0 {
						bad(e, "%s: %s at %s holds pointers, which a struct role does not translate", s.Pos, r.Type, arg)
					} else if s.Size[i] != r.Size {
						bad(e, "%s: %s at %s is %d bytes, declared %d", s.Pos, r.Type, arg, s.Size[i], r.Size)
					}
				case Bytes:
					if got == "byteptr-param" || got == "rawptr" {
						// A caller's *byte or unsafe.Pointer with a caller's length (readlen,
						// sendto's address): the static tie is not derivable. The length word
						// must be a value — or, for an indirect length, the designated
						// struct role, checked at its own position —, and the executor bounds
						// the buffer by the Go object at run time.
						if !r.LenIndirect && (r.LenArg >= len(s.Roles) || s.Roles[r.LenArg] != "val") {
							bad(e, "%s: the length of the %s buffer at %s is not a value", s.Pos, got, arg)
						}
						continue
					}
					if r.LenIndirect {
						bad(e, "%s passes %s at %s, an indirect length needs a caller's pointer", s.Pos, got, arg)
						continue
					}
					if got != "buf:byte" && got != "buf:uint8" {
						bad(e, "%s passes %s at %s, declared %s", s.Pos, got, arg, r)
						continue
					}
					if r.LenArg >= len(s.Len) || s.Buf[i] == "" || s.Len[r.LenArg] != s.Buf[i] {
						l := ""
						if r.LenArg < len(s.Len) {
							l = s.Len[r.LenArg]
						}
						bad(e, "%s: the length of the buffer %s at %s is not a%d = uintptr(len(%s)) (a%d is len(%s))",
							s.Pos, s.Buf[i], arg, r.LenArg+1, s.Buf[i], r.LenArg+1, l)
					}
				}
			}
			if len(s.Roles) < len(e.Roles) {
				bad(e, "%s passes %d arguments, the entry declares %d", s.Pos, len(s.Roles), len(e.Roles))
			}
		}
	}
	return problems
}
