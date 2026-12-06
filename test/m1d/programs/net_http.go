// net_http.go — net/http on loopback: a server with routing, bodies, status
// codes, keep-alive and Shutdown; httptest servers (plain, and TLS with
// HTTP/2), redirects, cookies, streamed and chunked bodies, ServeContent
// (sendfile) and client timeouts.
package main

import (
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"time"
)

func httpBasics() {
	mux := http.NewServeMux()
	var hits atomic.Int32
	mux.HandleFunc("GET /hello/{name}", func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		w.Header().Set("X-Probe", "1")
		fmt.Fprintf(w, "hello %s", r.PathValue("name"))
	})
	mux.HandleFunc("POST /echo", func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		w.WriteHeader(http.StatusCreated)
		w.Write([]byte(strings.ToUpper(string(b))))
	})
	mux.HandleFunc("/big", func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte(strings.Repeat("x", 300000)))
	})
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		fmt.Println("listen", err)
		return
	}
	srv := &http.Server{Handler: mux}
	done := make(chan error, 1)
	go func() { done <- srv.Serve(ln) }()
	base := "http://" + ln.Addr().String()

	resp, err := http.Get(base + "/hello/gopher")
	if err != nil {
		fmt.Println("get", err)
		return
	}
	b, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	fmt.Println(resp.Status, resp.Header.Get("X-Probe"), string(b), resp.ContentLength, resp.Proto)

	resp, err = http.Post(base+"/echo", "text/plain", strings.NewReader("shout"))
	if err != nil {
		fmt.Println("post", err)
		return
	}
	b, _ = io.ReadAll(resp.Body)
	resp.Body.Close()
	fmt.Println(resp.StatusCode, string(b))

	resp, _ = http.Get(base + "/missing")
	b, _ = io.ReadAll(resp.Body)
	resp.Body.Close()
	fmt.Println(resp.StatusCode, strings.TrimSpace(string(b)))

	resp, _ = http.Get(base + "/big")
	n, _ := io.Copy(io.Discard, resp.Body)
	resp.Body.Close()
	fmt.Println("big", n)

	resp, _ = http.Post(base+"/hello/x", "text/plain", nil)
	resp.Body.Close()
	fmt.Println(resp.StatusCode, resp.Header.Get("Allow"))

	fmt.Println("hits", hits.Load())
	fmt.Println("shutdown", srv.Shutdown(context.Background()))
	fmt.Println("serve", <-done)
}

func httpMore() {
	mux := http.NewServeMux()
	mux.HandleFunc("/redir", func(w http.ResponseWriter, r *http.Request) { http.Redirect(w, r, "/final", http.StatusFound) })
	mux.HandleFunc("/final", func(w http.ResponseWriter, r *http.Request) {
		http.SetCookie(w, &http.Cookie{Name: "k", Value: "v"})
		fmt.Fprint(w, "final ", r.Proto)
	})
	mux.HandleFunc("/stream", func(w http.ResponseWriter, r *http.Request) {
		for i := 0; i < 3; i++ {
			fmt.Fprintf(w, "chunk%d\n", i)
			w.(http.Flusher).Flush()
		}
	})
	mux.HandleFunc("/file", func(w http.ResponseWriter, r *http.Request) {
		f, _ := os.CreateTemp("", "ggsrv")
		defer os.Remove(f.Name())
		f.WriteString(strings.Repeat("0123456789", 5000))
		http.ServeContent(w, r, "x.txt", time.Unix(0, 0), f)
	})
	mux.HandleFunc("/slow", func(w http.ResponseWriter, r *http.Request) { <-r.Context().Done() })

	srv := httptest.NewServer(mux)
	jar, _ := cookiejar.New(nil)
	cl := &http.Client{Jar: jar, Timeout: 5 * time.Second}
	resp, err := cl.Get(srv.URL + "/redir")
	if err != nil {
		fmt.Println(err)
		return
	}
	b, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	fmt.Println(resp.StatusCode, string(b), len(jar.Cookies(resp.Request.URL)))
	resp, _ = cl.Get(srv.URL + "/stream")
	b, _ = io.ReadAll(resp.Body)
	resp.Body.Close()
	fmt.Printf("%q %v\n", b, resp.TransferEncoding)
	resp, _ = cl.Get(srv.URL + "/file")
	n, _ := io.Copy(io.Discard, resp.Body)
	resp.Body.Close()
	fmt.Println("file", n)
	short := &http.Client{Timeout: 100 * time.Millisecond}
	_, err = short.Get(srv.URL + "/slow")
	fmt.Println("client timeout", err != nil && strings.Contains(err.Error(), "Client.Timeout"))
	srv.Close()

	ts := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, "secure ", r.Proto, " ", r.TLS != nil)
	}))
	ts.EnableHTTP2 = true
	ts.StartTLS()
	defer ts.Close()
	tc := ts.Client()
	tr := tc.Transport.(*http.Transport)
	tr.ForceAttemptHTTP2 = true
	tr.TLSClientConfig.InsecureSkipVerify = true
	resp, err = tc.Get(ts.URL)
	if err != nil {
		fmt.Println("tls", err)
		return
	}
	b, _ = io.ReadAll(resp.Body)
	resp.Body.Close()
	fmt.Println(string(b), resp.ProtoMajor, resp.TLS != nil && resp.TLS.Version >= tls.VersionTLS12)
}

func main() {
	httpBasics()
	fmt.Println("--", "httpBasics")
	httpMore()
	fmt.Println("--", "httpMore")
}
