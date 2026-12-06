// net_tls.go — a TLS and HTTP/2 round trip through httptest on loopback:
// crypto/tls and x/net's h2 over the poller's sockets. Kept out of
// test/m1d/programs: the handshake is half the CPU of the whole per-push
// m1d gate (the JVM warming up its crypto) and exercises nothing of the
// network layer that net_http.go does not; `make test-m1d-slow` runs it in
// the weekly `make test`.
package main

import (
	"crypto/tls"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
)

func main() {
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
	resp, err := tc.Get(ts.URL)
	if err != nil {
		fmt.Println("tls", err)
		return
	}
	b, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	fmt.Println(string(b), resp.ProtoMajor, resp.TLS != nil && resp.TLS.Version >= tls.VersionTLS12)
}
