package bridge

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"strconv"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/transport/shadowsocks/core"
	"github.com/metacubex/mihomo/transport/socks5"
)

// loopbackDialer 与 proxyDialer 同签名，但允许回环地址，供进程内回环测试使用。
type loopbackDialer struct{}

func (loopbackDialer) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	var d net.Dialer
	return d.DialContext(ctx, network, address)
}

func (loopbackDialer) ListenPacket(context.Context, string, string, netip.AddrPort) (net.PacketConn, error) {
	return nil, errors.New("仅支持 TCP 测量")
}

// startSSServer 启动一个最小 shadowsocks 服务端：解密首包目标地址后直连目标并双向转发。
func startSSServer(t *testing.T, cipherName, password string) string {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ciph, err := core.PickCipher(cipherName, nil, password)
	if err != nil {
		ln.Close()
		t.Fatalf("PickCipher(%s): %v", cipherName, err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go serveSSConn(c, ciph)
		}
	}()
	return ln.Addr().String()
}

func serveSSConn(c net.Conn, ciph core.Cipher) {
	defer c.Close()
	sc := ciph.StreamConn(c)
	buf := make([]byte, socks5.MaxAddrLen)
	addr, err := socks5.ReadAddr(sc, buf)
	if err != nil {
		return
	}
	rc, err := net.Dial("tcp", addr.String())
	if err != nil {
		return
	}
	defer rc.Close()
	done := make(chan struct{})
	go func() {
		io.Copy(sc, rc)
		close(done)
	}()
	io.Copy(rc, sc)
	rc.SetDeadline(time.Now())
	<-done
}

// ssThroughTransport 按应用同款路径构造 ss 出站并经 http.Transport 发起请求。
func ssThroughTransport(t *testing.T, node map[string]any, target *url.URL, pool *x509.CertPool) (*http.Response, error) {
	t.Helper()
	p, err := adapter.ParseProxy(node, adapter.WithDialerForAPI(loopbackDialer{}))
	if err != nil {
		t.Fatalf("ParseProxy(%s): %v", node["cipher"], err)
	}
	t.Cleanup(func() { _ = p.Close() })
	tr := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			host, portStr, err := net.SplitHostPort(addr)
			if err != nil {
				return nil, err
			}
			port, err := strconv.Atoi(portStr)
			if err != nil {
				return nil, err
			}
			md := &C.Metadata{NetWork: C.TCP, Type: C.INNER, Host: host, DstPort: uint16(port)}
			dialCtx, cancel := context.WithTimeout(ctx, segFirstByteWait)
			defer cancel()
			return p.DialContext(dialCtx, md)
		},
		DisableCompression: true,
		ForceAttemptHTTP2:  false,
		TLSClientConfig:    &tls.Config{NextProtos: []string{"http/1.1"}, RootCAs: pool},
	}
	client := &http.Client{Transport: tr, CheckRedirect: rejectRedirect, Timeout: 10 * time.Second}
	return client.Get(target.String())
}

func runSSCase(t *testing.T, cipherName, password, asDomain string) {
	t.Helper()
	srv := localhostTLSServer(t)
	t.Cleanup(srv.Close)
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())

	ssAddr := startSSServer(t, cipherName, password)
	_, ssPort, _ := net.SplitHostPort(ssAddr)
	node := map[string]any{
		"name":     "ss-test",
		"type":     "ss",
		"server":   "127.0.0.1",
		"port":     mustAtoi(ssPort),
		"cipher":   cipherName,
		"password": password,
	}
	u, _ := url.Parse(srv.URL)
	if asDomain != "" {
		_, targetPort, _ := net.SplitHostPort(u.Host)
		u.Host = net.JoinHostPort(asDomain, targetPort)
	}
	resp, err := ssThroughTransport(t, node, u, pool)
	if err != nil {
		t.Fatalf("cipher=%s domain=%q: %v", cipherName, asDomain, err)
	}
	defer resp.Body.Close()
	io.Copy(io.Discard, resp.Body)
	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("cipher=%s domain=%q: status=%d", cipherName, asDomain, resp.StatusCode)
	}
}

func mustAtoi(s string) int {
	n, _ := strconv.Atoi(s)
	return n
}

// localhostTLSServer 返回证书含 localhost/127.0.0.1 SAN 的 204 端点，
// 供域名目标（metadata.Host 为域名）的隧道用例复用。
func localhostTLSServer(t *testing.T) *httptest.Server {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "localhost"},
		DNSNames:     []string{"localhost"},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, &tmpl, &tmpl, &priv.PublicKey, priv)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	srv.TLS = &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: priv}}}
	srv.StartTLS()
	return srv
}

func TestSSAeadRoundTrip(t *testing.T) {
	runSSCase(t, "aes-256-gcm", "test-passwd-0123", "")
}

func TestSSAeadDomainTarget(t *testing.T) {
	runSSCase(t, "chacha20-ietf-poly1305", "test-passwd-0123", "localhost")
}

// TestSSParseVariants 覆盖订阅常见 ss 参数组合：ss2022 密钥、老式流加密、
// udp 标记与 obfs 插件都应能通过 ParseProxy（能否测通取决于服务端）。
func TestSSParseVariants(t *testing.T) {
	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		t.Fatal(err)
	}
	cases := []map[string]any{
		{"cipher": "2022-blake3-aes-256-gcm", "password": base64.StdEncoding.EncodeToString(key)},
		{"cipher": "2022-blake3-aes-128-gcm", "password": base64.StdEncoding.EncodeToString(key[:16])},
		{"cipher": "aes-256-cfb", "password": "p"},
		{"cipher": "rc4-md5", "password": "p"},
		{"cipher": "aes-256-gcm", "password": "p", "udp": true},
		{"cipher": "aes-256-gcm", "password": "p", "plugin": "obfs", "plugin-opts": map[string]any{"mode": "http"}},
	}
	for i, extra := range cases {
		node := map[string]any{
			"name": fmt.Sprintf("ss-%d", i), "type": "ss",
			"server": "203.0.113.1", "port": 8388,
		}
		for k, v := range extra {
			node[k] = v
		}
		p, err := adapter.ParseProxy(node, adapter.WithDialerForAPI(proxyDialer{}))
		if err != nil {
			t.Fatalf("%v: %v", extra, err)
		}
		_ = p.Close()
	}
}
