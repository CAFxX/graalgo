package syscalls

import (
	"fmt"
	"os"
	"os/exec"
	"reflect"
	"sort"
	"strings"
	"sync"
	"testing"
)

var (
	scanOnce  sync.Once
	scanSites []Site
	scanErr   error
)

// stdSites scans the standard library of the go command on PATH (the
// tracked release; the module's toolchain line pins it) once per test run.
func stdSites(t *testing.T) []Site {
	t.Helper()
	scanOnce.Do(func() {
		goCmd, err := exec.LookPath("go")
		if err != nil {
			scanErr = err
			return
		}
		scanSites, scanErr = Scan(goCmd)
	})
	if scanErr != nil {
		t.Fatal(scanErr)
	}
	return scanSites
}

// TestTableMatchesSource is the R15 gate: the checked-in table agrees with
// the roles derived from the standard library's call sites.
// verifies: GG-0023 (Linux first: the syscall surface of the standard library
// as linux/amd64 builds it is exactly the table the backend serves; arm64,
// second in the requirement, has no verification yet)
func TestTableMatchesSource(t *testing.T) {
	sites := stdSites(t)
	if len(sites) < 100 {
		t.Fatalf("scan found %d raw system call sites; expected std's hundreds (did the scan break?)", len(sites))
	}
	for _, p := range Check(Default, sites) {
		t.Error(p)
	}
}

// TestCheckCatchesPlantedErrors: every planted wrong entry turns the gate
// red, with a message naming the defect.
func TestCheckCatchesPlantedErrors(t *testing.T) {
	sites := stdSites(t)
	planted := []struct{ name, line, want string }{
		{"pointer declared val", "0 read block val val val", "passes buf:byte at a2, declared val"},
		{"buffer length from the wrong argument", "0 read block val bytes(1,out,result) val", "is not a1 = uintptr(len(p))"},
		{"cstr declared bytes", "257 openat block val bytes(3,in) val val", "passes cstr at a2, declared bytes(3,in)"},
		{"value declared cstr", "8 lseek - cstr val val", "passes val at a1, declared cstr"},
		{"wrong number for the name", "1 read block val bytes(3,out,result) val", "as SYS_write, not read"},
		{"undeclared pointer", "257 openat block val", "passes cstr at a2, which the entry does not declare"},
		{"number std never issues", "335 nosuchcall -", "no call site"},
		{"unimplemented number std never issues", "335 nosuchcall enosys", "no call site"},
		{"unimplemented call under another number", "424 pidfd_open enosys", "as SYS_pidfdsendsignaltrap, not pidfd_open"},
		{"stale afterfork exemption", "afterfork syscall.nosuchfunc", "stale exemption"},
		{"fork entry beside afterfork exemptions", "56 clone - val\nafterfork syscall.forkAndExecInChild1", "the exempted sites become reachable"},
		{"afterfork sites are checked without the exemption", "1 write block val bytes(3,in) val", "passes ptr:syscall.Errno at a2"},
		{"struct of the wrong size", "302 prlimit64 - val val struct(syscall.Rlimit,8,in) struct(syscall.Rlimit,16,out)", "syscall.Rlimit at a3 is 16 bytes, declared 8"},
		{"struct of the wrong type", "302 prlimit64 - val val struct(syscall.Timespec,16,in) struct(syscall.Rlimit,16,out)", "passes ptr:syscall.Rlimit at a3, declared struct(syscall.Timespec,16,in)"},
		{"struct declared val", "302 prlimit64 - val val val struct(syscall.Rlimit,16,out)", "passes ptr:syscall.Rlimit at a3, declared val"},
		{"struct pointer undeclared", "302 prlimit64 - val val struct(syscall.Rlimit,16,in)", "passes ptr:syscall.Rlimit at a4, which the entry does not declare"},
		{"descriptor declared val", "73 flock block val val", "passes the descriptor fd at a1, declared val"},
		{"directory descriptor declared val", "257 openat block val cstr val val", "passes the descriptor dirfd at a1, declared val"},
		{"socket declared val", "50 listen - val val", "passes the descriptor s at a1, declared val"},
		{"second descriptor declared val", "33 dup2 - fd val", "passes the descriptor newfd at a2, declared val"},
		// A variant no call site exercises still names the same words.
		{"descriptor of an unexercised variant", "16 ioctl - fd sel(0x5410) struct(int32,4,in)\n16 ioctl - val sel(0x5401) struct(termios,36,out) abi", "passes the descriptor fd at a1, declared val"},
		{"pointer declared fd", "257 openat block fd fd val val", "passes cstr at a2, declared fd"},
		{"selector passed a pointer", "0 read block val sel(1,2) val", "passes buf:byte at a2, declared sel(1,2)"},
		{"trap constant of another call", "262 unlinkat - val cstr struct(syscall.Stat_t,144,out) val", "as SYS_fstatattrap, not unlinkat"},
		{"socket address declared val", "49 bind - val val val", "passes rawptr at a2, declared val"},
		{"buffer of a slice sized by a pointee", "0 read block val bytes(*3,out,all) struct(syscall._Socklen,4,out)", "an indirect length needs a caller's pointer"},
		{"indirect length of the wrong type", "55 getsockopt - val val val bytes(*5,out,all) struct(syscall.Linger,4,out)", "passes ptr:syscall._Socklen at a5, declared struct(syscall.Linger,4,out)"},
		{"socket option length declared a value", "55 getsockopt - val val val bytes(5,out,all) val", "the length of the rawptr buffer at a4 is not a value"},
		{"struct with pointers", "46 sendmsg - val struct(syscall.Msghdr,56,in) val", "syscall.Msghdr at a2 holds pointers"},
		{"iovec count from the wrong argument", "20 writev block val iov(1,in) val", "is not a1 = uintptr(len(iovecs))"},
		{"iovec array declared bytes", "20 writev wr fd bytes(3,in) val", "passes buf:syscall.Iovec at a2, declared bytes(3,in)"},
		{"msghdr declared bytes", "46 sendmsg wr fd bytes(3,in) val", "passes ptr:syscall.Msghdr at a2, declared bytes(3,in)"},
		{"msghdr declared val", "47 recvmsg rd fd val val", "passes ptr:syscall.Msghdr at a2, declared val"},
		{"array of the wrong element size", "115 getgroups - val array(1,syscall._Gid_t,8,out)", "is 4 bytes, declared 8"},
		{"array of the wrong element type", "115 getgroups - val array(1,syscall.Timespec,4,out)", "declared array(1,syscall.Timespec,4,out)"},
		{"variant derived from no site", "72 fcntl - val sel(0,1,2,3,4,1030,1031,1032) val\n72 fcntl - fd sel(5,36) struct(syscall.Flock_t,32,out)", "variant sel(5,36) has no call site"},
		{"variant contradicting a site", "16 ioctl - fd sel(0x5410) val", "passes ptr:int32 at a3, declared val"},
		{"variant of the wrong layout", "16 ioctl - fd sel(0x5410) struct(int32,8,in)", "int32 at a3 is 4 bytes, declared 8"},
	}
	for _, p := range planted {
		tab, err := Parse(p.line)
		if err != nil {
			t.Fatalf("%s: %v", p.name, err)
		}
		problems := Check(tab, sites)
		found := false
		for _, pr := range problems {
			if strings.Contains(pr, p.want) {
				found = true
			}
		}
		if !found {
			t.Errorf("%s: planted %q, want a problem containing %q, got %q", p.name, p.line, p.want, problems)
		}
	}
}

func TestParseErrors(t *testing.T) {
	for _, line := range []string{
		"x read block val",
		"0 read maybe val",
		"0 read block val bytes(2,out,result)",                                            // the length argument is the buffer itself
		"0 read block val bytes(7,in) val",                                                // out of range
		"0 read block val bytes(3,sideways) val",                                          // bad direction
		"0 read block val val val val val val val",                                        // seven roles
		"0 read block struct(syscall.Stat_t)",                                             // no size, no direction
		"0 read block struct(syscall.Rlimit,0,in)",                                        // bad size
		"0 read block struct(syscall.Rlimit,16,rw)",                                       // bad direction
		"0 read block struct(,16,in)",                                                     // no type
		"0 read block struct(syscall.Rlimit,16,in,eintr)",                                 // the kernel writes no in struct
		"0 read block struct(syscall.Rlimit,16,out,intr)",                                 // unknown fourth word
		"0 read block\n0 read block",                                                      // duplicate
		"0 read rd val bytes(3,out,result) val",                                           // rd without an fd at a1
		"1 write wr val bytes(3,in) val",                                                  // wr without an fd at a1
		"0 read block fd bytes(3,out,result) fd",                                          // a length that is an fd, not a val
		"76 truncate wr cstr bytes(1,in)",                                                 // wr without a descriptor at a1
		"55 getsockopt - val val val bytes(*6,out,all) val",                               // an indirect length beyond the roles
		"55 getsockopt - val val val bytes(*3,out,all) val val",                           // an indirect length that is a val
		"55 getsockopt - val val val bytes(*5,out,all) struct(syscall._Socklen,8,out)",    // ... not of 4 bytes
		"55 getsockopt - val val val bytes(4,out,all) struct(syscall._Socklen,4,out)",     // a direct length that is a struct
		"434 pidfd_open enosys val",                                                       // an unimplemented call has no roles
		"72 fcntl - val sel(1) val\n72 fcntl - val val val",                               // a variant without a selector
		"72 fcntl - val sel(1) val\n72 fcntl - val sel(0,1) val",                          // one selector value in two variants
		"72 fcntl - val sel(1) val\n72 fcntl - sel(2) val val",                            // selectors at different positions
		"72 fcntl - val sel(1) val\n73 fcntl - val sel(2) val",                            // one name, two numbers
		"72 fcntl - val sel(1) val\n73 flock - val sel(1) val\n72 flock - val sel(2) val", // a number under two names
		"20 writev wr fd iov(2,in) val",                                                   // the count is the iovec itself
		"20 writev wr fd iov(3,in) struct(syscall.Rlimit,16,in)",                          // the count is not a value
		"20 writev wr fd iov(7,in) val",                                                   // the count is out of range
		"20 writev wr fd iov(3,sideways) val",                                             // bad direction
		"46 sendmsg wr fd msghdr(sideways) val",                                           // bad direction
		"115 getgroups - val array(1,syscall._Gid_t,1,out)",                               // an element of one byte is bytes
		"115 getgroups - val array(1,,4,out)",                                             // no type
		"115 getgroups - val array(1,syscall._Gid_t,4,rw)",                                // bad direction
		"site fcntl64syscall",                                                             // no number
		"434 pidfd_open enosys abi",                                                       // an unimplemented call has no layout
	} {
		if _, err := Parse(line); err == nil {
			t.Errorf("Parse(%q) accepted", line)
		}
	}
}

// TestABIVariantNeedsNoSite: a variant that says abi is the kernel's layout
// as no call of the standard library exercises it, so it needs no site (and,
// when only abi variants exist, the number needs none); a site that
// contradicts it still fails, and a variant of a call with sites does not
// excuse the call itself.
func TestABIVariantNeedsNoSite(t *testing.T) {
	sites := stdSites(t)
	for _, line := range []string{
		"16 ioctl - fd sel(0x5401) struct(termios,36,out) abi",
		"335 nosuchcall - val abi",
		"16 ioctl - fd sel(0x5401) struct(termios,36,out) abi\n16 ioctl - fd sel(0x5410) struct(int32,4,in)",
	} {
		tab, err := Parse(line)
		if err != nil {
			t.Fatal(err)
		}
		if problems := Check(tab, sites); len(problems) != 0 {
			t.Errorf("%q: %q", line, problems)
		}
	}
}

func TestParseVariants(t *testing.T) {
	tab, err := Parse("72 fcntl - val sel(0,1) val\n72 fcntl block fd sel(7) struct(syscall.Flock_t,32,in)\n73 flock block val val\nsite FcntlX 72")
	if err != nil {
		t.Fatal(err)
	}
	if len(tab.Entries) != 3 || tab.Entries[1].Nr != 72 || !tab.Entries[1].MayBlock || tab.Entries[1].Selector() != 1 || tab.Entries[2].Selector() != -1 {
		t.Errorf("entries: %+v", tab.Entries)
	}
	if tab.Via["fcntlx"] != 72 || !tab.Entries[1].Roles[0].FD {
		t.Errorf("via: %v", tab.Via)
	}
}

func TestRoleRoundTrip(t *testing.T) {
	for _, s := range []string{"struct(syscall.Timespec,16,out,eintr)", "struct(syscall.Timespec,16,out)", "struct(timezone,8,in)"} {
		r, err := parseRole(s)
		if err != nil || r.String() != s {
			t.Errorf("parseRole(%q) = %v, %v", s, r, err)
		}
	}
}

// TestFdRole: fd reads and prints as "fd", behaves as val for the checker, and
// reaches the Java table as Role.FD.
func TestFdRole(t *testing.T) {
	tab, err := Parse("3 close - fd\n8 lseek - fd val val")
	if err != nil {
		t.Fatal(err)
	}
	if r := tab.Entries[0].Roles[0]; r.Kind != Val || !r.FD {
		t.Fatalf("close a1 parsed as %+v, want a descriptor", r)
	}
	// The scan sees a descriptor as a val: the checker accepts it at an fd.
	for _, p := range Check(tab, stdSites(t)) {
		t.Error(p)
	}
	java := tab.Java()
	for _, want := range []string{"Entry(8, \"lseek\", false, 0, new Role[] {Role.FD, Role.VAL, Role.VAL})", "Entry(3, \"close\", false, 0, new Role[] {Role.FD})"} {
		if !strings.Contains(java, want) {
			t.Errorf("Java table lacks %q:\n%s", want, java)
		}
	}
}

// TestRolesRoundTrip: every role of the checked-in table prints as the text
// it was parsed from.
func TestRolesRoundTrip(t *testing.T) {
	kinds, fds := map[Kind]bool{}, 0
	for _, e := range Default.Entries {
		for _, r := range e.Roles {
			kinds[r.Kind] = true
			if r.FD {
				fds++
			}
			back, err := parseRole(r.String())
			if err != nil || !reflect.DeepEqual(back, r) {
				t.Errorf("%s: role %q parses back as %+v (err %v), want %+v", e.Name, r, back, err, r)
			}
		}
	}
	for _, k := range []Kind{Val, CStr, Bytes, Struct, Sel, Iov, Msghdr} {
		if !kinds[k] {
			t.Errorf("the table uses no role of kind %d: the round trip does not cover it", k)
		}
	}
	if fds == 0 {
		t.Error("the table uses no fd role: the round trip does not cover it")
	}
}

func TestJavaUpToDate(t *testing.T) {
	got, err := readJava("..")
	if err != nil {
		t.Fatal(err)
	}
	if got != Default.Java() {
		t.Fatalf("%s is stale: run `go generate ./syscalls` in internal/toolexec", JavaPath)
	}
}

// TestDumpSites writes every scanned site, sorted by number, to the file
// SYSCALLS_DUMP names (skipped without it): the source-derived roles a new
// table entry is written from.
func TestDumpSites(t *testing.T) {
	out := os.Getenv("SYSCALLS_DUMP")
	if out == "" {
		t.Skip("SYSCALLS_DUMP not set")
	}
	sites := append([]Site(nil), stdSites(t)...)
	sort.SliceStable(sites, func(i, j int) bool { return sites[i].Nr < sites[j].Nr })
	var b strings.Builder
	for _, s := range sites {
		fmt.Fprintf(&b, "%d %s %s %s roles=%v buf=%q len=%q size=%v\n", s.Nr, s.Name, s.Func, s.Pos, s.Roles, s.Buf, s.Len, s.Size)
	}
	if err := os.WriteFile(out, []byte(b.String()), 0o644); err != nil {
		t.Fatal(err)
	}
}
