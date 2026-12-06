// net_sockets.go — upstream's net over the socket role table and the runtime
// poller: TCP echo over loopback (io.Copy between connections splices),
// UDP, stream and datagram unix sockets, the errors gc reports (refused,
// address in use, closed), cancelled dials, DNS-free name handling, the
// netlink-backed interface list, io.Copy from a file (sendfile), net.Pipe
// and socket options. Each section is one function.
package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
)

func tcpEcho() {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		fmt.Println("listen", err)
		return
	}
	ip := ln.Addr().(*net.TCPAddr).IP
	fmt.Println("listen", ln.Addr().Network(), ip, ln.Addr().(*net.TCPAddr).Port > 0)
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		for i := 0; i < 3; i++ {
			c, err := ln.Accept()
			if err != nil {
				fmt.Println("accept", err)
				return
			}
			go func() {
				defer c.Close()
				n, err := io.Copy(c, c)
				fmt.Println("served", n, err)
			}()
		}
	}()
	for i := 0; i < 3; i++ {
		c, err := net.Dial("tcp", ln.Addr().String())
		if err != nil {
			fmt.Println("dial", err)
			return
		}
		msg := fmt.Sprintf("hello %d", i)
		if _, err := c.Write([]byte(msg)); err != nil {
			fmt.Println("write", err)
		}
		buf := make([]byte, len(msg))
		if _, err := io.ReadFull(c, buf); err != nil {
			fmt.Println("read", err)
		}
		fmt.Println(string(buf), c.RemoteAddr().(*net.TCPAddr).IP, c.LocalAddr().Network())
		c.(*net.TCPConn).CloseWrite()
		rest, err := io.ReadAll(c)
		fmt.Println("rest", len(rest), err)
		c.Close()
	}
	wg.Wait()
	ln.Close()
}

func udp() {
	srv, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		fmt.Println("listen", err)
		return
	}
	defer srv.Close()
	cli, err := net.Dial("udp", srv.LocalAddr().String())
	if err != nil {
		fmt.Println("dial", err)
		return
	}
	defer cli.Close()
	for i := 0; i < 3; i++ {
		msg := fmt.Sprintf("dgram-%d", i)
		if _, err := cli.Write([]byte(msg)); err != nil {
			fmt.Println("write", err)
		}
		buf := make([]byte, 64)
		n, from, err := srv.ReadFrom(buf)
		fmt.Println(string(buf[:n]), err, from.(*net.UDPAddr).IP)
		if _, err := srv.WriteTo([]byte("re:"+string(buf[:n])), from); err != nil {
			fmt.Println("writeto", err)
		}
		n, err = cli.Read(buf)
		fmt.Println(string(buf[:n]), err)
	}
	srv.SetReadDeadline(time.Now().Add(50 * time.Millisecond))
	_, _, err = srv.ReadFrom(make([]byte, 8))
	var ne net.Error
	fmt.Println(errors.Is(err, os.ErrDeadlineExceeded), errors.As(err, &ne) && ne.Timeout())
}

func unixSockets() {
	dir, err := os.MkdirTemp("", "ggunix")
	if err != nil {
		fmt.Println(err)
		return
	}
	defer os.RemoveAll(dir)
	path := filepath.Join(dir, "s.sock")
	ln, err := net.Listen("unix", path)
	if err != nil {
		fmt.Println("listen", err)
		return
	}
	fmt.Println(ln.Addr().Network(), ln.Addr().String() == path)
	done := make(chan struct{})
	go func() {
		defer close(done)
		c, err := ln.Accept()
		if err != nil {
			fmt.Println("accept", err)
			return
		}
		defer c.Close()
		b, err := io.ReadAll(c)
		fmt.Println("server got", string(b), err)
		c.Write([]byte("pong"))
	}()
	c, err := net.Dial("unix", path)
	if err != nil {
		fmt.Println("dial", err)
		return
	}
	c.Write([]byte("ping"))
	c.(*net.UnixConn).CloseWrite()
	b, err := io.ReadAll(c)
	fmt.Println("client got", string(b), err)
	c.Close()
	<-done
	ln.Close()
	_, err = os.Stat(path)
	fmt.Println("socket file removed on close", os.IsNotExist(err))

	dpath := filepath.Join(dir, "d.sock")
	pc, err := net.ListenPacket("unixgram", dpath)
	if err != nil {
		fmt.Println("listenpacket", err)
		return
	}
	defer pc.Close()
	cc, err := net.Dial("unixgram", dpath)
	if err != nil {
		fmt.Println("dial unixgram", err)
		return
	}
	cc.Write([]byte("gram"))
	buf := make([]byte, 16)
	n, _, err := pc.ReadFrom(buf)
	fmt.Println(string(buf[:n]), err)
}

func netErrors() {
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	addr := ln.Addr().String()
	_, err := net.Listen("tcp", addr)
	fmt.Println("in use", errors.Is(err, syscall.EADDRINUSE))
	ln.Close()
	_, err = net.Dial("tcp", addr)
	var oe *net.OpError
	fmt.Println("refused", errors.Is(err, syscall.ECONNREFUSED), errors.As(err, &oe) && oe.Op == "dial")
	_, err = ln.Accept()
	fmt.Println("accept closed", errors.Is(err, net.ErrClosed))

	ln2, _ := net.Listen("tcp", "127.0.0.1:0")
	go func() {
		c, _ := ln2.Accept()
		if c != nil {
			time.Sleep(10 * time.Millisecond)
			c.Close()
		}
	}()
	c, _ := net.Dial("tcp", ln2.Addr().String())
	c.Close()
	_, err = c.Write([]byte("x"))
	fmt.Println("write closed", errors.Is(err, net.ErrClosed))
	_, err = c.Read(make([]byte, 1))
	fmt.Println("read closed", errors.Is(err, net.ErrClosed))
	ln2.Close()

	_, err = net.Dial("tcp", "127.0.0.1:notaport")
	fmt.Println("bad port", err != nil)
	_, err = net.Dial("nope", "127.0.0.1:1")
	fmt.Println("bad network", err)

	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	var d net.Dialer
	_, err = d.DialContext(ctx, "tcp", "127.0.0.1:1")
	fmt.Println("canceled dial", errors.Is(err, context.Canceled))
	ctx2, cancel2 := context.WithTimeout(context.Background(), time.Millisecond)
	defer cancel2()
	<-ctx2.Done()
	_, err = d.DialContext(ctx2, "tcp", "127.0.0.1:1")
	fmt.Println("expired dial", errors.Is(err, context.DeadlineExceeded) || errors.Is(err, syscall.ECONNREFUSED))
}

func lookup() {
	a, err := net.ResolveTCPAddr("tcp", "127.0.0.1:8080")
	fmt.Println(a, err)
	u, err := net.ResolveUDPAddr("udp", "[::1]:53")
	fmt.Println(u, err)
	ips, err := net.LookupHost("127.0.0.1")
	fmt.Println(ips, err)
	h, p, err := net.SplitHostPort("[fe80::1%eth0]:80")
	fmt.Println(h, p, err)
	_, n, err := net.ParseCIDR("10.1.2.3/20")
	fmt.Println(n, err)
	fmt.Println(netip.MustParseAddrPort("1.2.3.4:5").Addr().Is4())
	ps, err := net.LookupPort("tcp", "80")
	fmt.Println(ps, err)
}

func interfaces() {
	ifs, err := net.Interfaces()
	lo := false
	for _, i := range ifs {
		if i.Flags&net.FlagLoopback != 0 {
			lo = true
		}
	}
	fmt.Println("loopback interface", lo, err)
	as, err := net.InterfaceAddrs()
	fmt.Println(len(as) > 0, err)
}

func socketSections() {
	tcpEcho()
	fmt.Println("--", "tcpEcho")
	udp()
	fmt.Println("--", "udp")
	unixSockets()
	fmt.Println("--", "unixSockets")
	netErrors()
	fmt.Println("--", "netErrors")
	lookup()
	fmt.Println("--", "lookup")
	interfaces()
	fmt.Println("--", "interfaces")
}

func sendfile() {
	f, _ := os.CreateTemp("", "ggsf")
	defer os.Remove(f.Name())
	f.WriteString(strings.Repeat("sendfile!", 1000))
	f.Seek(0, 0)
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	defer ln.Close()
	done := make(chan int)
	go func() {
		c, _ := ln.Accept()
		n, _ := io.Copy(io.Discard, c)
		done <- int(n)
	}()
	c, _ := net.Dial("tcp", ln.Addr().String())
	n, err := io.Copy(c, f)
	fmt.Println("copied", n, err)
	c.Close()
	fmt.Println("received", <-done)
}

func pipe() {
	a, b := net.Pipe()
	go func() { a.Write([]byte("piped")); a.Close() }()
	d, _ := io.ReadAll(b)
	fmt.Println(string(d))
}

func options() {
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	defer ln.Close()
	go func() { c, _ := ln.Accept(); io.Copy(io.Discard, c) }()
	c, _ := net.Dial("tcp", ln.Addr().String())
	tc := c.(*net.TCPConn)
	fmt.Println(tc.SetNoDelay(false), tc.SetKeepAlive(true), tc.SetLinger(0), tc.SetReadBuffer(1<<16), tc.SetWriteBuffer(1<<16))
	raw, err := tc.SyscallConn()
	fmt.Println(err)
	raw.Control(func(fd uintptr) { fmt.Println("fd", fd > 2) })
	f, err := tc.File()
	fmt.Println("file", f != nil, err)
	c.Close()
}

func socketExtras() {
	sendfile()
	pipe()
	options()
}

func main() {
	socketSections()
	fmt.Println("--", "socketSections")
	socketExtras()
	fmt.Println("--", "socketExtras")
}
