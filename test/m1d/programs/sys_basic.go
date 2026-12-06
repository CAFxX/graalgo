// sys_basic.go — the raw syscall package against gc: ids, uname, rlimits,
// sockets pairs, pipes with flags, dup, fcntl, kill(pid,0), wait4 errors,
// getpriority-free calls whose answers do not depend on the host.
package main

import (
	"fmt"
	"os"
	"syscall"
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
}
