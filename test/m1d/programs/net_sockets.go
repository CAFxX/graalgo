// net_sockets.go — upstream's net over the socket role table and the runtime
// poller: TCP echo over loopback (io.Copy between connections splices),
// UDP, stream and datagram unix sockets, the errors gc reports (refused,
// address in use, closed), cancelled dials, DNS-free name handling, the
// netlink-backed interface list, io.Copy from a file (sendfile), net.Pipe,
// socket options, vectored writes (net.Buffers: writev) and message
// sockets (ReadMsgUDP/WriteMsgUDP, unix descriptor passing: sendmsg and
// recvmsg with a name, an iovec array and control data). Each section is
// one function.
package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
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

// socketDir makes a scratch directory and enters it: a unix socket's name is at most 107 bytes, and
// a long $TMPDIR (a scratch copy of the repository) would make bind fail, so the sockets are
// bound by their bare names. cleanup returns to the previous directory and removes the scratch one.
func socketDir(prefix string) (dir string, cleanup func(), err error) {
	dir, err = os.MkdirTemp("", prefix)
	if err != nil {
		return "", nil, err
	}
	prev, err := os.Getwd()
	if err == nil {
		err = os.Chdir(dir)
	}
	if err != nil {
		os.RemoveAll(dir)
		return "", nil, err
	}
	return dir, func() {
		os.Chdir(prev)
		os.RemoveAll(dir)
	}, nil
}

func unixSockets() {
	_, cleanup, err := socketDir("ggunix")
	if err != nil {
		fmt.Println(err)
		return
	}
	defer cleanup()
	path := "s.sock"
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

	dpath := "d.sock"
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

// buffers: net.Buffers.WriteTo reaches writev with up to 1024 iovecs per
// call: empty and nil members, more members than one call takes, and totals
// larger than a socket buffer (partial writes and EAGAIN) and than the most
// graalgo copies for one write (4 MiB), in one buffer and across two.
func buffers() {
	for _, network := range []string{"tcp", "unix"} {
		addr := "127.0.0.1:0"
		if network == "unix" {
			_, cleanup, err := socketDir("ggbufs")
			if err != nil {
				fmt.Println(err)
				return
			}
			defer cleanup()
			addr = "s.sock"
		}
		ln, err := net.Listen(network, addr)
		if err != nil {
			fmt.Println("listen", err)
			return
		}
		got := make(chan []byte)
		go func() {
			c, err := ln.Accept()
			if err != nil {
				got <- nil
				return
			}
			b, _ := io.ReadAll(c)
			c.Close()
			got <- b
		}()
		c, err := net.Dial(network, ln.Addr().String())
		if err != nil {
			fmt.Println("dial", err)
			return
		}
		var want []byte
		bufs := net.Buffers{[]byte("alpha,"), nil, []byte("beta,"), {}, []byte(strings.Repeat("g", 5000))}
		for i := 0; i < 2500; i++ {
			bufs = append(bufs, []byte{byte('a' + i%26), byte(i), byte(i >> 8)})
		}
		big := []byte(strings.Repeat("big!", 5<<18))
		bufs = append(bufs, big[:3<<20], big)
		for _, b := range bufs {
			want = append(want, b...)
		}
		n, err := bufs.WriteTo(c)
		fmt.Println(network, "writev", n, err, len(bufs), n == int64(len(want)))
		m, err := c.Write(big)
		fmt.Println(network, "write", m, err)
		want = append(want, big...)
		c.Close()
		r := <-got
		fmt.Println(network, "received", len(r), string(r) == string(want))
		ln.Close()
	}
}

func hexOOB(b []byte) string {
	msgs, err := syscall.ParseSocketControlMessage(b)
	if err != nil {
		return "bad control: " + err.Error()
	}
	var sb strings.Builder
	for _, m := range msgs {
		fmt.Fprintf(&sb, "[level=%d type=%d len=%d]", m.Header.Level, m.Header.Type, len(m.Data))
	}
	return sb.String()
}

// datagrams: recvmsg and sendmsg with names, data in several iovecs, control
// data in both directions, and the flags the kernel sets.
func datagrams() {
	srv, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		fmt.Println("listen", err)
		return
	}
	defer srv.Close()
	cli, err := net.DialUDP("udp", nil, srv.LocalAddr().(*net.UDPAddr))
	if err != nil {
		fmt.Println("dial", err)
		return
	}
	defer cli.Close()
	raw, _ := srv.SyscallConn()
	raw.Control(func(fd uintptr) {
		fmt.Println("pktinfo", syscall.SetsockoptInt(int(fd), syscall.IPPROTO_IP, syscall.IP_PKTINFO, 1))
	})
	n, oobn, err := cli.WriteMsgUDP([]byte("message"), nil, nil)
	fmt.Println("write", n, oobn, err)
	buf, oob := make([]byte, 64), make([]byte, 128)
	n, oobn, flags, from, err := srv.ReadMsgUDP(buf, oob)
	fmt.Println("read", string(buf[:n]), oobn > 0, flags, from.IP, from.Port == cli.LocalAddr().(*net.UDPAddr).Port, err)
	fmt.Println("control", hexOOB(oob[:oobn]))
	// An unconnected sender names its destination in the message.
	un, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		fmt.Println(err)
		return
	}
	defer un.Close()
	n, oobn, err = un.WriteMsgUDP([]byte("addressed"), nil, srv.LocalAddr().(*net.UDPAddr))
	fmt.Println("write to", n, oobn, err)
	n, _, flags, from, err = srv.ReadMsgUDP(buf, nil)
	fmt.Println("read", string(buf[:n]), flags, from.Port == un.LocalAddr().(*net.UDPAddr).Port, err)
	// A datagram larger than the buffer is truncated and says so; a control
	// buffer that is too small says so too.
	cli.Write([]byte("0123456789"))
	n, oobn, flags, _, err = srv.ReadMsgUDP(buf[:4], oob[:1])
	fmt.Println("truncated", string(buf[:n]), oobn, flags&syscall.MSG_TRUNC != 0, flags&syscall.MSG_CTRUNC != 0, err)
	// An empty datagram, and the netip form.
	cli.Write(nil)
	n, oobn, flags, from, err = srv.ReadMsgUDP(buf, nil)
	fmt.Println("empty", n, oobn, flags, from.IP, err)
	ap := srv.LocalAddr().(*net.UDPAddr).AddrPort()
	n, _, err = un.WriteMsgUDPAddrPort([]byte("addrport"), nil, ap)
	fmt.Println("write addrport", n, err)
	n, oobn, flags, fap, err := srv.ReadMsgUDPAddrPort(buf, nil)
	fmt.Println("read addrport", string(buf[:n]), oobn, flags, fap.Addr(), err)
	// A deadline reaches a blocked ReadMsgUDP.
	srv.SetReadDeadline(time.Now().Add(20 * time.Millisecond))
	_, _, _, _, err = srv.ReadMsgUDP(buf, oob)
	fmt.Println("deadline", errors.Is(err, os.ErrDeadlineExceeded))
}

// descriptors: SCM_RIGHTS over a stream and a datagram unix socket, and the
// sender's name on a datagram.
func descriptors() {
	dir, cleanup, err := socketDir("ggfds")
	if err != nil {
		fmt.Println(err)
		return
	}
	defer cleanup()
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: "s.sock", Net: "unix"})
	if err != nil {
		fmt.Println("listen", err)
		return
	}
	defer ln.Close()
	type result struct {
		text string
		n    int
		read string // what the server's ReadMsgUnix returned: printed by the client, in order
	}
	res := make(chan result)
	go func() {
		c, err := ln.AcceptUnix()
		if err != nil {
			res <- result{err.Error(), -1, ""}
			return
		}
		defer c.Close()
		b, oob := make([]byte, 16), make([]byte, syscall.CmsgSpace(8))
		n, oobn, flags, _, err := c.ReadMsgUnix(b, oob)
		read := fmt.Sprint("server read ", string(b[:n]), " ", oobn, " ", flags, " ", err, " ", hexOOB(oob[:oobn]))
		msgs, _ := syscall.ParseSocketControlMessage(oob[:oobn])
		fds := []int(nil)
		for _, m := range msgs {
			f, err := syscall.ParseUnixRights(&m)
			if err != nil {
				fmt.Println("rights", err)
			}
			fds = append(fds, f...)
		}
		out := make([]string, len(fds))
		for i, fd := range fds {
			f := os.NewFile(uintptr(fd), "passed")
			data, err := io.ReadAll(f)
			out[i] = fmt.Sprint(string(data), err)
			f.Close()
		}
		res <- result{strings.Join(out, ";"), len(fds), read}
	}()
	c, err := net.DialUnix("unix", nil, &net.UnixAddr{Name: "s.sock", Net: "unix"})
	if err != nil {
		fmt.Println("dial", err)
		return
	}
	var files []*os.File
	for _, text := range []string{"first file", "second file"} {
		f, err := os.CreateTemp(dir, "pass")
		if err != nil {
			fmt.Println(err)
			return
		}
		f.WriteString(text)
		f.Seek(0, 0)
		files = append(files, f)
	}
	n, oobn, err := c.WriteMsgUnix([]byte("fds"), syscall.UnixRights(int(files[0].Fd()), int(files[1].Fd())), nil)
	fmt.Println("client wrote", n, oobn, err)
	r := <-res
	fmt.Println(r.read)
	fmt.Println("passed", r.n, r.text)
	c.Close()
	for _, f := range files {
		f.Close()
	}
	// A datagram socket: the sender's address comes back with the message.
	srvPath, cliPath := "d.sock", "c.sock"
	srv, err := net.ListenUnixgram("unixgram", &net.UnixAddr{Name: srvPath, Net: "unixgram"})
	if err != nil {
		fmt.Println("listen", err)
		return
	}
	defer srv.Close()
	cli, err := net.ListenUnixgram("unixgram", &net.UnixAddr{Name: cliPath, Net: "unixgram"})
	if err != nil {
		fmt.Println("listen", err)
		return
	}
	defer cli.Close()
	n, oobn, err = cli.WriteMsgUnix([]byte("dgram"), nil, &net.UnixAddr{Name: srvPath, Net: "unixgram"})
	fmt.Println("dgram wrote", n, oobn, err)
	b := make([]byte, 16)
	n, oobn, flags, from, err := srv.ReadMsgUnix(b, nil)
	fmt.Println("dgram read", string(b[:n]), oobn, flags, from.Name == cliPath, from.Net, err)
}

func socketExtras() {
	sendfile()
	pipe()
	options()
	buffers()
	datagrams()
	descriptors()
}

func main() {
	socketSections()
	fmt.Println("--", "socketSections")
	socketExtras()
	fmt.Println("--", "socketExtras")
}
