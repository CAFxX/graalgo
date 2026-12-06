// net_deadline.go — poller deadlines (BUG-0080), on sockets and on pipes: a
// read deadline expires after, never before, its duration; a deadline in the
// past fails at once; one moved under a waiting Read takes effect; clearing
// it lets the read wait for data; a write deadline on a full buffer expires;
// Close and an Accept deadline end a waiting call.
package main

import (
	"errors"
	"fmt"
	"net"
	"os"
	"time"
)

func timeout(err error) string {
	var ne net.Error
	return fmt.Sprint(errors.Is(err, os.ErrDeadlineExceeded), errors.As(err, &ne) && ne.Timeout())
}

func socketDeadlines() {
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	defer ln.Close()
	srv := make(chan net.Conn, 1)
	go func() {
		c, _ := ln.Accept()
		srv <- c
	}()
	c, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		fmt.Println("dial", err)
		return
	}
	s := <-srv
	defer s.Close()
	defer c.Close()

	buf := make([]byte, 8)
	start := time.Now()
	c.SetReadDeadline(start.Add(150 * time.Millisecond))
	_, err = c.Read(buf)
	el := time.Since(start)
	fmt.Println("read timeout", timeout(err), el >= 150*time.Millisecond)

	c.SetReadDeadline(time.Now().Add(-time.Second))
	_, err = c.Read(buf)
	fmt.Println("past deadline", timeout(err))

	// Clearing the deadline makes the read block until data arrives.
	c.SetReadDeadline(time.Time{})
	go func() { time.Sleep(50 * time.Millisecond); s.Write([]byte("late")) }()
	n, err := c.Read(buf)
	fmt.Println("after clear", string(buf[:n]), err)

	// Moving a deadline while a Read waits: from far away to near. The far
	// deadline cannot fire first, so the order does not depend on the host.
	c.SetReadDeadline(time.Now().Add(time.Hour))
	moved := make(chan time.Time, 1)
	go func() {
		time.Sleep(20 * time.Millisecond)
		moved <- time.Now()
		c.SetReadDeadline(time.Now().Add(150 * time.Millisecond))
	}()
	_, err = c.Read(buf)
	el = time.Since(<-moved)
	fmt.Println("moved", timeout(err), el >= 150*time.Millisecond)

	// A write that cannot complete (nobody reads) hits the write deadline.
	c.SetDeadline(time.Now().Add(150 * time.Millisecond))
	big := make([]byte, 1<<20)
	var total int
	for {
		n, err := c.Write(big)
		total += n
		if err != nil {
			fmt.Println("write timeout", timeout(err), total > 0)
			break
		}
	}

	// Close from another goroutine unblocks a Read.
	c2, _ := net.Dial("tcp", ln.Addr().String())
	go func() { time.Sleep(30 * time.Millisecond); c2.Close() }()
	_, err = c2.Read(buf)
	fmt.Println("closed read", errors.Is(err, net.ErrClosed))

	// Accept with a deadline.
	ln.(*net.TCPListener).SetDeadline(time.Now().Add(50 * time.Millisecond))
	_, err = ln.Accept()
	fmt.Println("accept deadline", timeout(err))
}

func pipeDeadlines() {
	r, w, err := os.Pipe()
	if err != nil {
		fmt.Println(err)
		return
	}
	buf := make([]byte, 8)

	start := time.Now()
	fmt.Println(r.SetReadDeadline(start.Add(200 * time.Millisecond)))
	_, err = r.Read(buf)
	el := time.Since(start)
	fmt.Println("timeout", errors.Is(err, os.ErrDeadlineExceeded), el >= 200*time.Millisecond)

	r.SetReadDeadline(time.Now().Add(-time.Second))
	_, err = r.Read(buf)
	fmt.Println("past", errors.Is(err, os.ErrDeadlineExceeded))

	r.SetReadDeadline(time.Time{})
	go func() { time.Sleep(30 * time.Millisecond); w.Write([]byte("data")) }()
	n, err := r.Read(buf)
	fmt.Println("cleared", string(buf[:n]), err)

	// Moving a deadline while a Read waits: from far away to near.
	r.SetReadDeadline(time.Now().Add(time.Hour))
	moved := make(chan time.Time, 1)
	go func() {
		time.Sleep(20 * time.Millisecond)
		moved <- time.Now()
		r.SetReadDeadline(time.Now().Add(150 * time.Millisecond))
	}()
	_, err = r.Read(buf)
	el = time.Since(<-moved)
	fmt.Println("moved", errors.Is(err, os.ErrDeadlineExceeded), el >= 150*time.Millisecond)

	r.SetReadDeadline(time.Time{})
	go func() { time.Sleep(30 * time.Millisecond); r.Close() }()
	_, err = r.Read(buf)
	fmt.Println("close unblocks", errors.Is(err, os.ErrClosed))

	// A write deadline on a full pipe.
	r2, w2, _ := os.Pipe()
	w2.SetWriteDeadline(time.Now().Add(150 * time.Millisecond))
	big := make([]byte, 1<<20)
	total := 0
	for {
		n, err := w2.Write(big)
		total += n
		if err != nil {
			fmt.Println("write timeout", errors.Is(err, os.ErrDeadlineExceeded), total > 0)
			break
		}
	}
	r2.Close()
	w2.Close()
	w.Close()
}

func main() {
	socketDeadlines()
	fmt.Println("--", "socketDeadlines")
	pipeDeadlines()
	fmt.Println("--", "pipeDeadlines")
}
