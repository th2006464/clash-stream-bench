package bridge

import (
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
)

func TestProxyTargets(t *testing.T) {
	for _, addr := range []string{"127.0.0.1:443", "[::1]:443", "100.64.1.1:443", "192.168.1.2:443"} {
		_, err := (proxyDialer{}).DialContext(context.Background(), "tcp", addr)
		if !errors.Is(err, errNonPublic) {
			t.Errorf("expected refusal for %s, got %v", addr, err)
		}
	}
	for _, tc := range []struct {
		path    string
		status  int
		content string
		ok      bool
	}{
		{"/generate_204", 204, "", true}, {"/generate_204", 200, "text/plain", false},
		{"/ping", 200, "text/plain", true}, {"/ping", 200, "text/html", false},
		{"/ping", 302, "", false}, {"/ping", 429, "", false},
	} {
		req := httptest.NewRequest("GET", tc.path, nil)
		res := &http.Response{Request: req, StatusCode: tc.status, Header: http.Header{"Content-Type": {tc.content}}}
		if validLatencyResponse(res) != tc.ok {
			t.Errorf("unexpected verdict for %+v", tc)
		}
	}
}

type fixtureDialer struct {
	proxyDialer
	address string
}

func (d fixtureDialer) DialContext(ctx context.Context, network, addr string) (net.Conn, error) {
	if addr != "fixture.invalid:8080" {
		return nil, errors.New("wrong adapter endpoint")
	}
	return (&net.Dialer{}).DialContext(ctx, network, d.address)
}

// Controlled, loopback-only end-to-end HTTP adapter + TLS test, with no public requests.
func TestSelectedAdapterConnect(t *testing.T) {
	target := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer target.Close()
	var connects atomic.Int32
	gateway := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "CONNECT" || r.Host != target.Listener.Addr().String() {
			http.Error(w, "invalid target", 400)
			return
		}
		peer, err := net.DialTimeout("tcp", target.Listener.Addr().String(), time.Second)
		if err != nil {
			t.Error(err)
			return
		}
		defer peer.Close()
		conn, _, err := w.(http.Hijacker).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		defer conn.Close()
		connects.Add(1)
		io.WriteString(conn, "HTTP/1.1 200 Connection established\r\n\r\n")
		go func() { io.Copy(peer, conn); peer.Close() }()
		io.Copy(conn, peer)
	}))
	defer gateway.Close()
	p, err := adapter.ParseProxy(map[string]any{"name": "test", "type": "http", "server": "fixture.invalid", "port": 8080},
		adapter.WithDialerForAPI(fixtureDialer{address: gateway.Listener.Addr().String()}))
	if err != nil {
		t.Fatal(err)
	}
	defer p.Close()
	tr := NewSession().transport(p)
	defer tr.CloseIdleConnections()
	tr.TLSClientConfig.RootCAs = target.Client().Transport.(*http.Transport).TLSClientConfig.RootCAs
	client := &http.Client{Transport: tr, Timeout: 3 * time.Second}
	res, err := client.Get(target.URL + "/generate_204")
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	if connects.Load() != 1 || !validLatencyResponse(res) {
		t.Fatal("expected one successful TLS probe via selected node")
	}
}
