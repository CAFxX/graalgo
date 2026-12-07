// sys_basic.go — the raw syscall package against gc: ids, uname, rlimits,
// sockets pairs, pipes with flags, dup, fcntl, kill(pid,0), wait4 errors,
// getpriority-free calls whose answers do not depend on the host, and the
// pointer-free calls of the second tier (gettimeofday, terminal ioctls, flock
// and fcntl locks, statfs, getrusage, sysinfo, times, nanosleep, getgroups,
// getpgid, prctl).
package main

import (
	"fmt"
	"os"
	"syscall"
	"unsafe"
)

func main() {
	fmt.Println(syscall.Getpid() == os.Getpid(), syscall.Getppid() == os.Getppid())
	fmt.Println(syscall.Getuid() == os.Getuid(), syscall.Getgid() == os.Getgid(), syscall.Geteuid() == os.Geteuid())
	var u syscall.Utsname
	fmt.Println(syscall.Uname(&u), u.Sysname[0] == 'L')
	var rl syscall.Rlimit
	fmt.Println(syscall.Getrlimit(syscall.RLIMIT_NOFILE, &rl), rl.Cur > 0)
	fmt.Println("kill self 0", syscall.Kill(syscall.Getpid(), 0))
	fmt.Println("kill bad", syscall.Kill(1<<30, 0))

	fds, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM, 0)
	fmt.Println("socketpair", err)
	if err == nil {
		syscall.Write(fds[0], []byte("through"))
		buf := make([]byte, 16)
		n, err := syscall.Read(fds[1], buf)
		fmt.Println(string(buf[:n]), err)
		fmt.Println(syscall.Shutdown(fds[0], syscall.SHUT_WR))
		n, err = syscall.Read(fds[1], buf)
		fmt.Println("eof", n, err)
		syscall.Close(fds[0])
		syscall.Close(fds[1])
	}

	s, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_STREAM|syscall.SOCK_CLOEXEC, 0)
	fmt.Println("socket", err)
	if err == nil {
		fmt.Println(syscall.SetsockoptInt(s, syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1))
		v, err := syscall.GetsockoptInt(s, syscall.SOL_SOCKET, syscall.SO_REUSEADDR)
		fmt.Println(v, err)
		fmt.Println(syscall.Bind(s, &syscall.SockaddrInet4{Addr: [4]byte{127, 0, 0, 1}}))
		fmt.Println(syscall.Listen(s, 4))
		sa, err := syscall.Getsockname(s)
		in4, _ := sa.(*syscall.SockaddrInet4)
		fmt.Println(in4.Addr, in4.Port > 0, err)
		c, _ := syscall.Socket(syscall.AF_INET, syscall.SOCK_STREAM, 0)
		fmt.Println("connect", syscall.Connect(c, in4))
		nfd, peer, err := syscall.Accept(s)
		fmt.Println("accept", nfd > 0, peer != nil, err)
		peer2, err := syscall.Getpeername(c)
		fmt.Println(peer2.(*syscall.SockaddrInet4).Port == in4.Port, err)
		syscall.Close(nfd)
		syscall.Close(c)
		syscall.Close(s)
	}

	var p [2]int
	fmt.Println(syscall.Pipe2(p[:], syscall.O_NONBLOCK|syscall.O_CLOEXEC))
	fl, _, e := syscall.Syscall(syscall.SYS_FCNTL, uintptr(p[0]), syscall.F_GETFL, 0)
	fmt.Println(fl&syscall.O_NONBLOCK != 0, e)
	_, err = syscall.Read(p[0], make([]byte, 1))
	fmt.Println("nonblock read", err)
	fmt.Println(syscall.Close(p[0]), syscall.Close(p[1]), syscall.Close(p[1]))
	_, _, e = syscall.Syscall(syscall.SYS_GETPID, 0, 0, 0)
	fmt.Println(e)
	var st syscall.Stat_t
	fmt.Println(syscall.Stat("/", &st), st.Mode&syscall.S_IFMT == syscall.S_IFDIR)
	fmt.Println(syscall.Stat("/nonexistent", &st))
	var ws syscall.WaitStatus
	_, err = syscall.Wait4(-1, &ws, 0, nil)
	fmt.Println("wait4 no child", err)
	more()
}

func raw(nr uintptr, a, b, c uintptr) (uintptr, syscall.Errno) {
	r, _, e := syscall.Syscall(nr, a, b, c)
	return r, e
}

// more: the second tier of calls, one section each.
func more() {
	var tv syscall.Timeval
	fmt.Println("gettimeofday", syscall.Gettimeofday(&tv), tv.Sec > 1_600_000_000, tv.Usec >= 0 && tv.Usec < 1_000_000)
	ioctls()
	locks()
	infos()
	vectorLimits()
	fmt.Println("done")
}

const (
	tcgets, tcsets, tiocgwinsz, tiocswinsz = 0x5401, 0x5402, 0x5413, 0x5414
	tiocgpgrp, fionread                    = 0x540f, 0x541b
)

func ioctls() {
	p := make([]int, 2)
	fmt.Println(syscall.Pipe(p))
	syscall.Write(p[1], []byte("12345"))
	var n int32
	_, e := raw(syscall.SYS_IOCTL, uintptr(p[0]), fionread, uintptr(unsafe.Pointer(&n)))
	fmt.Println("fionread", n, e)
	var term [64]byte
	_, e = raw(syscall.SYS_IOCTL, uintptr(p[0]), tcgets, uintptr(unsafe.Pointer(&term)))
	fmt.Println("tcgets on a pipe", e)
	var pg int32
	_, e = raw(syscall.SYS_IOCTL, uintptr(p[0]), tiocgpgrp, uintptr(unsafe.Pointer(&pg)))
	fmt.Println("tiocgpgrp on a pipe", e)
	syscall.Close(p[0])
	syscall.Close(p[1])
	// A pseudo-terminal master takes the terminal requests.
	fd, err := syscall.Open("/dev/ptmx", syscall.O_RDWR|syscall.O_NOCTTY, 0)
	fmt.Println("ptmx", err == nil)
	if err != nil {
		return
	}
	defer syscall.Close(fd)
	_, e = raw(syscall.SYS_IOCTL, uintptr(fd), tcgets, uintptr(unsafe.Pointer(&term)))
	fmt.Println("tcgets", e, term[:36])
	term[0] |= 1
	_, e = raw(syscall.SYS_IOCTL, uintptr(fd), tcsets, uintptr(unsafe.Pointer(&term)))
	var back [64]byte
	_, e2 := raw(syscall.SYS_IOCTL, uintptr(fd), tcgets, uintptr(unsafe.Pointer(&back)))
	fmt.Println("tcsets", e, e2, back[0]&1, [28]byte(back[36:]) == [28]byte{})
	ws := struct{ Row, Col, X, Y uint16 }{24, 80, 3, 4}
	_, e = raw(syscall.SYS_IOCTL, uintptr(fd), tiocswinsz, uintptr(unsafe.Pointer(&ws)))
	var got struct{ Row, Col, X, Y uint16 }
	_, e2 = raw(syscall.SYS_IOCTL, uintptr(fd), tiocgwinsz, uintptr(unsafe.Pointer(&got)))
	fmt.Println("winsize", e, e2, got)
}

func locks() {
	f1, _ := os.CreateTemp("", "gglock")
	defer os.Remove(f1.Name())
	f2, _ := os.OpenFile(f1.Name(), os.O_RDWR, 0)
	defer f1.Close()
	defer f2.Close()
	fd1, fd2 := int(f1.Fd()), int(f2.Fd())
	fmt.Println("flock", syscall.Flock(fd1, syscall.LOCK_EX|syscall.LOCK_NB), syscall.Flock(fd2, syscall.LOCK_EX|syscall.LOCK_NB), syscall.Flock(fd2, syscall.LOCK_SH|syscall.LOCK_NB))
	// A blocked flock waits off the carrier pool and takes the lock when it is released.
	got := make(chan error)
	started := make(chan struct{})
	go func() {
		close(started)
		got <- syscall.Flock(fd2, syscall.LOCK_EX)
	}()
	<-started
	fmt.Println("unlock", syscall.Flock(fd1, syscall.LOCK_UN))
	fmt.Println("flock waited", <-got)
	fmt.Println("bad", syscall.Flock(-1, syscall.LOCK_EX), syscall.Flock(fd1, 1<<20))
	// Open file description locks conflict between descriptors of one process.
	const getlk, setlk, setlkw = 36, 37, 38
	lk := syscall.Flock_t{Type: syscall.F_WRLCK, Whence: 0, Start: 0, Len: 0}
	fmt.Println("ofd set", syscall.FcntlFlock(uintptr(fd1), setlk, &lk))
	probe := syscall.Flock_t{Type: syscall.F_WRLCK}
	fmt.Println("ofd get", syscall.FcntlFlock(uintptr(fd2), getlk, &probe), probe.Type, probe.Pid, probe.Start, probe.Len)
	conflict := syscall.Flock_t{Type: syscall.F_WRLCK}
	fmt.Println("ofd conflict", syscall.FcntlFlock(uintptr(fd2), setlk, &conflict))
	lk.Type = syscall.F_UNLCK
	fmt.Println("ofd unlock", syscall.FcntlFlock(uintptr(fd1), setlk, &lk))
	probe = syscall.Flock_t{Type: syscall.F_WRLCK}
	fmt.Println("ofd get free", syscall.FcntlFlock(uintptr(fd2), getlk, &probe), probe.Type == syscall.F_UNLCK)
	// Classic record locks are per process: no conflict with ourselves, F_SETLKW does not wait.
	rl := syscall.Flock_t{Type: syscall.F_WRLCK, Start: 0, Len: 10}
	fmt.Println("posix", syscall.FcntlFlock(uintptr(fd1), syscall.F_SETLKW, &rl), syscall.FcntlFlock(uintptr(fd2), syscall.F_GETLK, &rl), rl.Type == syscall.F_UNLCK)
}

func infos() {
	var st, fst syscall.Statfs_t
	fmt.Println("statfs", syscall.Statfs("/", &st), st.Bsize > 0, st.Blocks > 0, st.Namelen > 0)
	fmt.Println("statfs missing", syscall.Statfs("/nonexistent", &st))
	d, _ := os.Open("/")
	fmt.Println("fstatfs", syscall.Fstatfs(int(d.Fd()), &fst), fst.Type == st.Type, fst.Bsize == st.Bsize)
	d.Close()
	fmt.Println("fstatfs bad", syscall.Fstatfs(-1, &fst))
	var ru syscall.Rusage
	fmt.Println("getrusage", syscall.Getrusage(syscall.RUSAGE_SELF, &ru), ru.Maxrss > 0, syscall.Getrusage(syscall.RUSAGE_CHILDREN, &ru), syscall.Getrusage(99, &ru))
	var si syscall.Sysinfo_t
	fmt.Println("sysinfo", syscall.Sysinfo(&si), si.Uptime > 0, si.Totalram > 0, si.Procs > 0, si.Unit > 0)
	var tms syscall.Tms
	ticks, err := syscall.Times(&tms)
	fmt.Println("times", ticks != 0, err, tms.Utime >= 0)
	rem := syscall.Timespec{}
	fmt.Println("nanosleep", syscall.Nanosleep(&syscall.Timespec{Nsec: 1_000_000}, &rem), rem, syscall.Nanosleep(&syscall.Timespec{Nsec: -1}, &rem))
	gs, err := syscall.Getgroups()
	og, _ := os.Getgroups()
	fmt.Println("getgroups", err, fmt.Sprint(gs) == fmt.Sprint(og), len(gs))
	pg, err := syscall.Getpgid(0)
	fmt.Println("getpgid", pg == syscall.Getpgrp(), err)
	_, err = syscall.Getpgid(1 << 30)
	fmt.Println("getpgid none", err, syscall.Setpgid(1<<30, 0))
	r, e := raw(syscall.SYS_PRCTL, 3, 0, 0) // PR_GET_DUMPABLE
	fmt.Println("prctl dumpable", r <= 2, e)
	var sig int32
	_, e = raw(syscall.SYS_PRCTL, 2, uintptr(unsafe.Pointer(&sig)), 0) // PR_GET_PDEATHSIG
	// The value is per thread and inherited across execve from whoever started the process: the
	// call's success and the output buffer's shape are what is compared, not the signal.
	fmt.Println("prctl pdeathsig", sig >= 0 && sig < 65, e)
	name := append([]byte("ggtest"), 0)
	_, e = raw(syscall.SYS_PRCTL, 15, uintptr(unsafe.Pointer(&name[0])), 0) // PR_SET_NAME
	var comm [16]byte
	_, e2 := raw(syscall.SYS_PRCTL, 16, uintptr(unsafe.Pointer(&comm)), 0) // PR_GET_NAME
	fmt.Println("prctl name", e, e2)
	// The obsolete timezone argument is a pointer the kernel writes.
	var tv syscall.Timeval
	tz := [2]int32{111, 222}
	_, e = raw(syscall.SYS_GETTIMEOFDAY, uintptr(unsafe.Pointer(&tv)), uintptr(unsafe.Pointer(&tz)), 0)
	fmt.Println("gettimeofday tz", e, tv.Sec > 0, tz != [2]int32{111, 222})
}

// vectorLimits: the kernel refuses more than IOV_MAX buffers with an errno, and
// a short vectored read leaves the rest of its buffers alone.
func vectorLimits() {
	fds, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM, 0)
	fmt.Println("socketpair", err)
	b := []byte("x")
	iovs := make([]syscall.Iovec, 1025)
	for i := range iovs {
		iovs[i].Base = &b[0]
		iovs[i].SetLen(1)
	}
	for _, n := range []uintptr{1025, ^uintptr(0)} {
		_, e := raw(syscall.SYS_WRITEV, uintptr(fds[0]), uintptr(unsafe.Pointer(&iovs[0])), n)
		fmt.Println("writev", int(n), e)
	}
	msg := syscall.Msghdr{Iov: &iovs[0]}
	msg.Iovlen = 1025
	for _, nr := range []uintptr{syscall.SYS_SENDMSG, syscall.SYS_RECVMSG} {
		_, e := raw(nr, uintptr(fds[0]), uintptr(unsafe.Pointer(&msg)), 0) // at once, with nothing to receive
		fmt.Println("msghdr", e)
	}
	syscall.Write(fds[0], []byte("abcd"))
	first, second := []byte("111"), []byte("222")
	in := []syscall.Iovec{{Base: &first[0]}, {Base: &second[0]}}
	in[0].SetLen(len(first))
	in[1].SetLen(len(second))
	msg = syscall.Msghdr{Iov: &in[0]}
	msg.Iovlen = 2
	n, e := raw(syscall.SYS_RECVMSG, uintptr(fds[1]), uintptr(unsafe.Pointer(&msg)), 0)
	fmt.Println("recvmsg", n, e, string(first), string(second))
	syscall.Close(fds[0])
	syscall.Close(fds[1])
}
