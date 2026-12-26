package bridge

import (
	"strings"
	"testing"
	"time"
)

const sampleYaml = `
port: 7890
proxies:
  - name: "日本 01"
    type: vless
    server: example.jp
    port: 443
    uuid: 11111111-2222-3333-4444-555555555555
    network: tcp
    tls: true
    reality-opts:
      public-key: bbcrxuiTY3BdfHGCUIBudjlOTKwBFRss36mInbBixT4
      short-id: "01"
    client-fingerprint: chrome
  - name: "韩国 01"
    type: trojan
    server: example.kr
    port: 443
    password: "pw"
    sni: example.kr
  - name: "官网 example.com"
    type: ss
    server: 127.0.0.1
    port: 8388
    cipher: aes-128-gcm
    password: "pw"
  - name: "hy2 节点"
    type: hysteria2
    server: example.hk
    port: 443
    password: "pw"
`

func TestImportParsesAndFlags(t *testing.T) {
	s := NewSession()
	n, err := s.Import(sampleYaml)
	if err != nil {
		t.Fatalf("import: %v", err)
	}
	if n != 2 {
		t.Fatalf("supported = %d, want 2", n)
	}
	if s.NodeCount() != 4 {
		t.Fatalf("node count = %d, want 4", s.NodeCount())
	}
	// 第 3 个：ss 指向回环 → 拒绝
	info3 := s.NodeInfoJSON(2)
	if !strings.Contains(info3, "不是公网") {
		t.Errorf("node 3 should be rejected as private, got %s", info3)
	}
	// 第 4 个：hysteria2 未验收
	info4 := s.NodeInfoJSON(3)
	if !strings.Contains(info4, "未验收") {
		t.Errorf("node 4 should be unsupported, got %s", info4)
	}
}

func TestImportRejectsMissingProxies(t *testing.T) {
	s := NewSession()
	if _, err := s.Import("vmess://eyJhZGQiOiJleGFtcGxlLmNvbSJ9"); err == nil {
		t.Fatal("want error for share-link list")
	}
	if _, err := s.Import("a: 1"); err == nil {
		t.Fatal("want error for yaml without proxies")
	}
}

func TestImportRejectsKcptunPlugin(t *testing.T) {
	s := NewSession()
	_, err := s.Import(`
proxies:
  - name: "ss kcptun"
    type: ss
    server: example.jp
    port: 8388
    cipher: aes-256-gcm
    password: "pw"
    plugin: kcptun
    plugin-opts:
      mode: fast2
`)
	if err != nil {
		t.Fatalf("import: %v", err)
	}
	info := s.NodeInfoJSON(0)
	if !strings.Contains(info, "kcptun") {
		t.Fatalf("kcptun node should be rejected with explicit reason, got %s", info)
	}
}

func TestRefineTimeoutPhase(t *testing.T) {
	t1, t2, t3 := time.Unix(1, 0), time.Unix(2, 0), time.Unix(3, 0)
	cases := []struct {
		name                  string
		err                   string
		tlsStart, tlsDone, fb time.Time
		want                  string
	}{
		{"dial", "请求超时", time.Time{}, time.Time{}, time.Time{}, "连接节点超时"},
		{"tls", "请求超时", t1, time.Time{}, time.Time{}, "TLS 握手超时"},
		{"header", "请求超时", t1, t2, time.Time{}, "响应头超时"},
		{"passthrough", "连接被关闭，请核对节点协议和认证", t1, t2, t3, "连接被关闭"},
		{"no-refine", "请求超时", t1, t2, t3, "请求超时"},
	}
	for _, c := range cases {
		if got := refineTimeoutPhase(c.err, c.tlsStart, c.tlsDone, c.fb); !strings.Contains(got, c.want) {
			t.Errorf("%s: got %q, want prefix %q", c.name, got, c.want)
		}
	}
}
