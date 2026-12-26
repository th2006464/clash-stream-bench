// Package bridge 把 mihomo 内核封装为 gomobile 可绑定的测速桥接层。
//
// 设计依据仓库 README「架构与数据流」与「如何保证测到的是指定节点」：
//   - 只解析 Clash YAML 的 proxies 节点，按协议白名单提取；
//   - 每节点独立适配器 + 独立 http.Transport，HTTP/1.1、禁环境代理、禁自动跳转；
//   - 正文在 Go 内存读完即丢弃，不写磁盘；
//   - 失败直接报错，禁止回退直连；取消时终止上下文并关闭连接。
package bridge

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/adapter"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	"gopkg.in/yaml.v3"
)

const (
	maxNodes = 256

	manifestLimit     = 512 * 1024
	segFirstByteWait  = 15 * time.Second
	userAgent         = "csbench/0.2 (+https://github.com/th2006464/clash-stream-bench)"
	protoWhitelistFmt = "vless, vmess, trojan, ss, http, socks5"
)

// supportedProtocols 为首版协议白名单；其余协议按「未验收」跳过并给出原因。
var supportedProtocols = map[string]bool{
	"vless": true, "vmess": true, "trojan": true,
	"ss": true, "http": true, "socks5": true,
}

func init() {
	// 内核日志不进 logcat，避免把节点地址或异常细节写进系统日志。
	log.SetLevel(log.SILENT)
}

// Progress 供 Kotlin 轮询的只读进度。全部字段原子更新。
type Progress struct {
	bytes int64
	ms    int64
	bps   int64
	phase atomic.Value // string
}

func (p *Progress) Bytes() int64     { return atomic.LoadInt64(&p.bytes) }
func (p *Progress) ElapsedMs() int64 { return atomic.LoadInt64(&p.ms) }
func (p *Progress) Bps() int64       { return atomic.LoadInt64(&p.bps) }
func (p *Progress) Phase() string {
	v, _ := p.phase.Load().(string)
	return v
}

func (p *Progress) addBytes(n int64)    { atomic.AddInt64(&p.bytes, n) }
func (p *Progress) setElapsed(ms int64) { atomic.StoreInt64(&p.ms, ms) }
func (p *Progress) setBps(b int64)      { atomic.StoreInt64(&p.bps, b) }
func (p *Progress) setPhase(s string)   { p.phase.Store(s) }

type node struct {
	name      string
	proto     string
	supported bool
	reason    string
	proxy     C.Proxy
}

// Session 是一次导入后的节点表与运行上下文。
type Session struct {
	mu     sync.Mutex
	nodes  []node
	ctx    context.Context
	cancel context.CancelFunc
	closed bool
}

// NewSession 创建会话。多次调用互不共享节点。
func NewSession() *Session {
	ctx, cancel := context.WithCancel(context.Background())
	return &Session{ctx: ctx, cancel: cancel}
}

func (s *Session) baseCtx() (context.Context, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return nil, errors.New("会话已关闭")
	}
	return s.ctx, nil
}

// Cancel 取消在途测量和排队中的调用，直到调度器恢复。
func (s *Session) Cancel() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cancel != nil {
		s.cancel()
	}
}

// Resume 由调度器在新一轮或恢复时调用，不允许排队中的测量自动重启。
func (s *Session) Resume() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed && s.ctx.Err() != nil {
		s.ctx, s.cancel = context.WithCancel(context.Background())
	}
}

// CloseSession 释放会话。
func (s *Session) CloseSession() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed {
		s.cancel()
		s.closed = true
	}
	closeNodes(s.nodes)
	s.nodes = nil
}

func closeNodes(nodes []node) {
	for _, n := range nodes {
		if n.proxy != nil {
			_ = n.proxy.Close()
		}
	}
}

// NodeCount 返回导入的节点总数（含不支持项）。
func (s *Session) NodeCount() int64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return int64(len(s.nodes))
}

// NodeInfoJSON 返回第 i 个节点的展示信息。
func (s *Session) NodeInfoJSON(i int64) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	if i < 0 || i >= int64(len(s.nodes)) {
		return "{}"
	}
	n := s.nodes[i]
	b, _ := json.Marshal(map[string]any{
		"index":     i,
		"name":      n.name,
		"proto":     n.proto,
		"supported": n.supported,
		"reason":    n.reason,
	})
	return string(b)
}

func (s *Session) nodeAt(i int64) (node, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return node{}, errors.New("会话已关闭")
	}
	if i < 0 || i >= int64(len(s.nodes)) {
		return node{}, fmt.Errorf("节点索引越界")
	}
	n := s.nodes[i]
	if !n.supported {
		return node{}, fmt.Errorf("节点不支持：%s", n.reason)
	}
	return n, nil
}

// ---- 导入 -------------------------------------------------------------

// Import 解析 Clash YAML 内容，返回可用节点数。
// 错误信息面向用户，不含任何凭据。
func (s *Session) Import(content string) (int64, error) {
	if len(content) > 2<<20 {
		return 0, errors.New("订阅超过 2 MiB")
	}
	if looksLikeBase64Links(content) && !strings.Contains(content, "proxies:") {
		return 0, errors.New("仅支持 Clash YAML，请在订阅服务中选择 Clash 格式")
	}
	var root map[string]any
	if err := yaml.Unmarshal([]byte(content), &root); err != nil {
		return 0, errors.New("YAML 解析失败：请确认粘贴的是 Clash 订阅内容")
	}
	raw, ok := root["proxies"]
	if !ok {
		if looksLikeBase64Links(content) {
			return 0, errors.New("检测到 Base64 链接列表：首版仅支持 Clash YAML 订阅，请先在订阅服务中转换为 YAML")
		}
		return 0, errors.New("未找到 proxies 字段：请确认这是 Clash YAML 配置")
	}
	list, ok := raw.([]any)
	if !ok {
		return 0, errors.New("proxies 字段不是列表")
	}
	if len(list) > maxNodes {
		return 0, fmt.Errorf("节点数量 %d 超过上限 %d", len(list), maxNodes)
	}

	nodes := make([]node, 0, len(list))
	supported := int64(0)
	for _, item := range list {
		m, ok := item.(map[string]any)
		if !ok {
			nodes = append(nodes, node{name: fmt.Sprintf("#%d", len(nodes)+1), reason: "条目不是对象"})
			continue
		}
		name, _ := m["name"].(string)
		if name == "" {
			name = fmt.Sprintf("#%d", len(nodes)+1)
		}
		proto, _ := m["type"].(string)
		proto = strings.ToLower(strings.TrimSpace(proto))
		n := node{name: name, proto: proto}
		switch {
		case proto == "":
			n.reason = "缺少 type 字段"
		case !supportedProtocols[proto]:
			n.reason = "协议未验收（白名单：" + protoWhitelistFmt + "）"
		default:
			// kcptun 插件必须经 UDP 入口建流，而本应用拨号器仅支持 TCP，
			// 运行期必然失败；导入期直接说明，避免误判为节点不可用。
			if plugin, _ := m["plugin"].(string); strings.EqualFold(strings.TrimSpace(plugin), "kcptun") {
				n.reason = "kcptun 插件依赖 UDP，本应用仅支持 TCP 测量"
				break
			}
			if reason := validateServer(m); reason != "" {
				n.reason = reason
				break
			}
			m["type"] = proto
			p, err := adapter.ParseProxy(m, adapter.WithDialerForAPI(proxyDialer{}))
			if err != nil {
				n.reason = "节点参数无效或协议组合不支持"
				break
			}
			n.proxy = p
			n.supported = true
			supported++
		}
		nodes = append(nodes, n)
	}

	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		closeNodes(nodes)
		return 0, errors.New("会话已关闭")
	}
	closeNodes(s.nodes)
	s.nodes = nodes
	s.mu.Unlock()
	return supported, nil
}

// validateServer 校验 server/port 必填，并拒绝回环、内网与链路本地目标。
// 域名解析失败不拦截（拨号阶段自然失败并给出原因）。
func validateServer(m map[string]any) string {
	for key, v := range m {
		switch strings.ToLower(key) {
		case "skip-cert-verify":
			if v != false {
				return "不支持跳过证书校验"
			}
		case "dialer-proxy", "interface-name", "routing-mark", "certificate", "private-key", "ca", "ca-str":
			return "不支持外部证书、指定接口或代理链"
		}
	}
	server, _ := m["server"].(string)
	if strings.TrimSpace(server) == "" {
		return "缺少 server 字段"
	}
	port := 0
	switch v := m["port"].(type) {
	case int:
		port = v
	case string:
		port, _ = strconv.Atoi(v)
	}
	if port <= 0 || port > 65535 {
		return "端口无效"
	}
	if ip := net.ParseIP(server); ip != nil {
		if !isPublicIP(ip) {
			return "服务器地址不是公网地址"
		}
		return ""
	}
	// 只在实际测试勾选的节点时查询 DNS，不在导入时逐个解析。
	if strings.EqualFold(strings.TrimSuffix(server, "."), "localhost") {
		return "服务器地址不是公网地址"
	}
	return ""
}

// 只负责从手机连接代理入口。保留 Mihomo 对出站协议和测速站域名的处理。
// net.Dialer 通过 Android 系统解析入口地址，连接前校验每个实际候选 IP。
type proxyDialer struct{}

var errNonPublic = errors.New("节点地址不是公网地址")

func (proxyDialer) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	d := net.Dialer{Control: func(_, addr string, _ syscall.RawConn) error {
		host, _, err := net.SplitHostPort(addr)
		if err != nil || !isPublicIP(net.ParseIP(host)) {
			return errNonPublic
		}
		return nil
	}}
	return d.DialContext(ctx, network, address)
}

func (proxyDialer) ListenPacket(context.Context, string, string, netip.AddrPort) (net.PacketConn, error) {
	return nil, errors.New("仅支持 TCP 测量")
}

func isPublicIP(ip net.IP) bool {
	if !ip.IsGlobalUnicast() || ip.IsPrivate() {
		return false
	}
	v4 := ip.To4()
	return v4 == nil || (v4[0] != 0 && v4[0] < 224 && !(v4[0] == 100 && v4[1]&192 == 64))
}

func looksLikeBase64Links(s string) bool {
	t := strings.TrimSpace(s)

	for _, p := range []string{"vless://", "vmess://", "ss://", "trojan://", "ssr://", "hysteria2://", "hy2://"} {
		if strings.Contains(t, p) {
			return true
		}
	}
	// 纯 base64 块（无空格、无冒号）且长度可观
	if len(t) > 64 && !strings.ContainsAny(t, " :\n") {
		return true
	}
	return false
}

// 网络错误可能包含完整 URL、查询参数或节点凭据。只返回可公开的类别。
func trimErr(err error) string {
	var netErr net.Error
	var dnsErr *net.DNSError
	var verifyErr *tls.CertificateVerificationError
	var rootsErr x509.UnknownAuthorityError
	switch {
	case errors.Is(err, errNonPublic):
		return errNonPublic.Error()
	case errors.As(err, &dnsErr):
		return "节点域名解析失败"
	case errors.As(err, &verifyErr), errors.As(err, &rootsErr):
		return "TLS 证书校验失败"
	case errors.Is(err, syscall.ECONNREFUSED):
		return "节点拒绝连接"
	case errors.Is(err, syscall.ENETUNREACH), errors.Is(err, syscall.EHOSTUNREACH):
		return "网络或节点不可达"
	case errors.Is(err, syscall.ECONNRESET), errors.Is(err, io.EOF):
		return "连接被关闭，请核对节点协议和认证"
	case errors.Is(err, context.Canceled):
		return "已停止"
	case errors.Is(err, context.DeadlineExceeded) || (errors.As(err, &netErr) && netErr.Timeout()):
		return "请求超时"
	case errors.Is(err, io.ErrUnexpectedEOF):
		return "数据传输中断"
	default:
		return "请求失败，请检查节点或测试源"
	}
}

// refineTimeoutPhase 把「请求超时」按 httptrace 事件细化到阶段，帮助区分
// 节点建连失败、隧道协商失败与目标站无响应。时间戳为空表示该阶段未开始/未完成。
func refineTimeoutPhase(err string, tlsStart, tlsDone, firstByte time.Time) string {
	if err != "请求超时" {
		return err
	}
	switch {
	case tlsStart.IsZero():
		return "连接节点超时：节点无响应或不可达"
	case tlsDone.IsZero():
		return "TLS 握手超时：节点可达但隧道协商无响应（常见于协议参数或时间不同步）"
	case firstByte.IsZero():
		return "响应头超时：隧道已建立但目标站无响应"
	default:
		return err
	}
}

// ---- HTTP 客户端 ------------------------------------------------------

// transport 为一次测量构造独立连接池的 HTTP/1.1 Transport。
// 目标域名保留在地址中，TLS 证书按目标站校验；域名解析交给代理协议远端。
func (s *Session) transport(p C.Proxy) *http.Transport {
	return &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			host, portStr, err := net.SplitHostPort(addr)
			if err != nil {
				return nil, err
			}
			port, err := strconv.Atoi(portStr)
			if err != nil {
				return nil, err
			}
			md := &C.Metadata{
				NetWork: C.TCP,
				Type:    C.INNER,
				Host:    host,
				DstPort: uint16(port),
			}
			dialCtx, cancel := context.WithTimeout(ctx, segFirstByteWait)
			defer cancel()
			return p.DialContext(dialCtx, md) // 禁止回退直连：失败直接报错
		},
		Proxy:                 nil, // 禁用环境代理
		DisableCompression:    true,
		ForceAttemptHTTP2:     false,
		MaxIdleConns:          2,
		MaxIdleConnsPerHost:   2,
		IdleConnTimeout:       90 * time.Second,
		TLSHandshakeTimeout:   15 * time.Second,
		ResponseHeaderTimeout: segFirstByteWait, // 只约束响应头（首字节），正文由窗口/字节上限控制
		ExpectContinueTimeout: time.Second,
		TLSClientConfig:       &tls.Config{NextProtos: []string{"http/1.1"}},
	}
}

func rejectRedirect(req *http.Request, via []*http.Request) error {
	return http.ErrUseLastResponse
}

// checkTestURL 校验测试目标必须是公网 HTTPS 地址。
func checkTestURL(raw string) (*url.URL, error) {
	u, err := url.Parse(raw)
	if err != nil {
		return nil, errors.New("测试地址无效")
	}
	if !strings.EqualFold(u.Scheme, "https") || u.User != nil {
		return nil, errors.New("测试地址必须是 HTTPS")
	}
	host := u.Hostname()
	if host == "" {
		return nil, errors.New("测试地址缺少主机名")
	}
	if ip := net.ParseIP(host); ip != nil {
		if !isPublicIP(ip) {
			return nil, errors.New("测试地址不是公网地址")
		}
		return u, nil
	}
	ips, err := net.LookupIP(host)
	if err == nil {
		for _, ip := range ips {
			if isPublicIP(ip) {
				return u, nil
			}
		}
		return nil, errors.New("测试地址不是公网地址")
	}
	return u, nil
}

// ---- 延迟测量 ---------------------------------------------------------

// 204 探测站必须返回 204；自定义轻量 HTTPS 探测源也可返回非网页的 2xx。
func validLatencyResponse(resp *http.Response) bool {
	if resp.StatusCode == http.StatusNoContent {
		return true
	}
	if strings.HasSuffix(strings.TrimRight(resp.Request.URL.Path, "/"), "generate_204") {
		return false
	}
	return resp.StatusCode >= 200 && resp.StatusCode < 300 && !strings.Contains(strings.ToLower(resp.Header.Get("Content-Type")), "html")
}

// RunLatency 对节点 i 执行 attempts 次独立新连接的 HTTPS 小请求。
// 每次新建 Transport，采 TLS 握手与首字节时间；成功与否分列。
func (s *Session) RunLatency(i int64, testURL string, timeoutMs, attempts int64) (string, error) {
	n, err := s.nodeAt(i)
	if err != nil {
		return "", err
	}
	u, err := checkTestURL(testURL)
	if err != nil {
		return "", err
	}
	base, err := s.baseCtx()
	if err != nil {
		return "", err
	}
	if attempts < 1 {
		attempts = 1
	}
	if attempts > 10 {
		attempts = 10
	}
	timeout := time.Duration(timeoutMs) * time.Millisecond
	if timeout < 500*time.Millisecond {
		timeout = 500 * time.Millisecond
	}

	type sample struct {
		OK     bool   `json:"ok"`
		TlsMs  int64  `json:"tls_ms"`
		TtfbMs int64  `json:"ttfb_ms"`
		Status int    `json:"status"`
		Err    string `json:"err"`
	}
	samples := make([]sample, 0, attempts)
	okCount := 0
	for a := int64(0); a < attempts; a++ {
		if base.Err() != nil {
			break
		}
		smp := sample{}
		ctx, cancel := context.WithTimeout(base, timeout)
		tr := s.transport(n.proxy)
		client := &http.Client{Transport: tr, CheckRedirect: rejectRedirect}
		var tlsStart, tlsDone, firstByte time.Time
		trace := &httptrace.ClientTrace{
			TLSHandshakeStart: func() { tlsStart = time.Now() },
			TLSHandshakeDone: func(cs tls.ConnectionState, e error) {
				tlsDone = time.Now()
			},
			GotFirstResponseByte: func() { firstByte = time.Now() },
		}
		req, err := http.NewRequestWithContext(httptrace.WithClientTrace(ctx, trace), http.MethodGet, u.String(), nil)
		if err == nil {
			req.Header.Set("Accept-Encoding", "identity")
			req.Header.Set("User-Agent", userAgent)
			req.Header.Set("Cache-Control", "no-cache")
			t0 := time.Now()
			resp, derr := client.Do(req)
			if derr == nil {
				// 延迟探测只读响应头，避免把意外的大文件算入本轮流量。
				resp.Body.Close()
				smp.OK = validLatencyResponse(resp)
				if !smp.OK {
					smp.Err = "探测源响应异常"
				}
				smp.Status = resp.StatusCode
				if !firstByte.IsZero() {
					smp.TtfbMs = firstByte.Sub(t0).Milliseconds()
				}
				if !tlsStart.IsZero() && !tlsDone.IsZero() {
					smp.TlsMs = tlsDone.Sub(tlsStart).Milliseconds()
				}
			} else {
				smp.Err = refineTimeoutPhase(trimErr(derr), tlsStart, tlsDone, firstByte)
			}
		} else {
			smp.Err = trimErr(err)
		}
		cancel()
		tr.CloseIdleConnections()
		if smp.OK {
			okCount++
		}
		samples = append(samples, smp)
	}
	b, _ := json.Marshal(map[string]any{
		"attempts": len(samples),
		"ok_count": okCount,
		"samples":  samples,
	})
	return string(b), nil
}

// ---- 下载测量 ---------------------------------------------------------

// RunDownload 对节点 i 做单连接下载。
// warmupMs>0 时预热期字节计入总量但不进每秒窗口；窗口从首个正文字节起算。
// maxMs/maxBytes 为窗口上限，谁先到谁停。
func (s *Session) RunDownload(i int64, testURL string, warmupMs, maxMs, maxBytes int64, prog *Progress) (string, error) {
	n, err := s.nodeAt(i)
	if err != nil {
		return "", err
	}
	u, err := checkTestURL(testURL)
	if err != nil {
		return "", err
	}
	base, err := s.baseCtx()
	if err != nil {
		return "", err
	}
	if prog == nil {
		prog = &Progress{}
	}
	prog.setPhase("连接中")

	tr := s.transport(n.proxy)
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, CheckRedirect: rejectRedirect}
	return measureDownload(base, client, u, warmupMs, maxMs, maxBytes, prog)
}

func measureDownload(base context.Context, client *http.Client, u *url.URL, warmupMs, maxMs, maxBytes int64, prog *Progress) (string, error) {
	ctx, cancel := context.WithCancel(base)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return "", err
	}
	req.Header.Set("Accept-Encoding", "identity")
	req.Header.Set("User-Agent", userAgent)
	req.Header.Set("Cache-Control", "no-cache")

	type result struct {
		Status      int     `json:"status"`
		Bytes       int64   `json:"bytes"`
		WarmupBytes int64   `json:"warmup_bytes"`
		FirstByteMs int64   `json:"first_byte_ms"`
		ElapsedMs   int64   `json:"elapsed_ms"`
		PerSecond   []int64 `json:"per_second"`
		Cancelled   bool    `json:"cancelled"`
		Invalid     string  `json:"invalid,omitempty"`
		Err         string  `json:"err,omitempty"`
	}
	res := result{PerSecond: []int64{}}

	if maxBytes <= 0 || maxMs <= 0 || warmupMs < 0 {
		return "", errors.New("下载预算或测量时长无效")
	}
	// 即使服务器只返回响应头，或在数据流中途停止发送，也必须按时退出。
	timer := time.AfterFunc(segFirstByteWait, cancel)
	defer timer.Stop()
	doStart := time.Now()
	resp, derr := client.Do(req)
	if derr != nil {
		res.Err = trimErr(derr)
		if base.Err() != nil {
			res.Cancelled, res.Err = true, ""
		} else if ctx.Err() != nil {
			res.Err = "等待首字节超时"
		}
		out, _ := json.Marshal(res)
		return string(out), nil
	}
	defer resp.Body.Close()
	res.Status = resp.StatusCode
	if reason := invalidBody(resp); reason != "" {
		res.Invalid = reason
		out, _ := json.Marshal(res)
		return string(out), nil
	}

	warmup := time.Duration(warmupMs) * time.Millisecond
	window := time.Duration(maxMs) * time.Millisecond
	buf := make([]byte, 64*1024)
	var firstByte, windowStart, end time.Time
	var total int64
	for total < maxBytes && ctx.Err() == nil {
		// 把预热、最后不足一个缓冲区的尾包都算进硬上限。
		nr, rerr := resp.Body.Read(buf[:min(int64(len(buf)), maxBytes-total)])
		now := time.Now()
		if nr > 0 {
			total += int64(nr)
			prog.addBytes(int64(nr))
			if firstByte.IsZero() {
				if !timer.Stop() {
					break
				}
				firstByte = now
				res.FirstByteMs = now.Sub(doStart).Milliseconds()
				windowStart = now.Add(warmup)
				end = windowStart.Add(window)
				timer.Reset(time.Until(end))
				prog.setPhase("下载中")
			}
			if !now.Before(end) {
				break
			}
			if now.Before(windowStart) {
				res.WarmupBytes += int64(nr)
			} else {
				res.Bytes += int64(nr)
				idx := int(now.Sub(windowStart) / time.Second)
				for len(res.PerSecond) <= idx {
					res.PerSecond = append(res.PerSecond, 0)
				}
				res.PerSecond[idx] += int64(nr)
				if elapsed := now.Sub(windowStart); elapsed >= 250*time.Millisecond {
					prog.setBps(int64(float64(res.Bytes) / elapsed.Seconds()))
				}
			}
			prog.setElapsed(now.Sub(firstByte).Milliseconds())
		}
		if rerr != nil {
			if ctx.Err() == nil && (end.IsZero() || now.Before(end)) {
				if rerr != io.EOF {
					res.Err = trimErr(rerr)
				} else if total < maxBytes {
					res.Invalid = "文件提前结束，请使用更大的测速文件"
				}
			}
			break
		}
	}
	if base.Err() != nil {
		res.Cancelled = true
	} else if firstByte.IsZero() && res.Invalid == "" && res.Err == "" {
		res.Err = "等待首字节超时"
	}
	if !firstByte.IsZero() {
		elapsed := min(time.Since(firstByte), warmup+window)
		res.ElapsedMs = elapsed.Milliseconds()
		// 只有完整的一秒可参与峰值与时长判定，补足阻塞产生的整秒零值。
		seconds := int(max(elapsed-warmup, 0) / time.Second)
		for len(res.PerSecond) < seconds {
			res.PerSecond = append(res.PerSecond, 0)
		}
		res.PerSecond = res.PerSecond[:seconds]
	}
	prog.setPhase("完成")
	out, _ := json.Marshal(res)
	return string(out), nil
}

// 本应用没有发送 Range。拒绝不完整的响应、错误页及透明压缩。
func invalidBody(resp *http.Response) string {
	if resp.StatusCode != http.StatusOK {
		return fmt.Sprintf("HTTP %d", resp.StatusCode)
	}
	if enc := resp.Header.Get("Content-Encoding"); enc != "" && !strings.EqualFold(enc, "identity") {
		return "响应被压缩"
	}
	ct := strings.ToLower(resp.Header.Get("Content-Type"))
	if strings.Contains(ct, "html") || strings.Contains(ct, "json") || strings.Contains(ct, "xml") {
		return "返回了网页或错误信息"
	}
	return ""
}

// ---- HLS 测量 ---------------------------------------------------------

type segRec struct {
	ExtinfSec   float64 `json:"extinf"`
	Bytes       int64   `json:"bytes"`
	StartMs     int64   `json:"start_ms"`
	FirstByteMs int64   `json:"first_byte_ms"`
	DoneMs      int64   `json:"done_ms"`
	Status      int     `json:"status"`
	OK          bool    `json:"ok"`
	Err         string  `json:"err"`
}

// RunHls 通过节点 i 拉取 HLS：主清单选档（最接近 targetBitrateKbps）→ 逐片下载。
// 仅允许 https 且与清单同主机；加密分片报错；预算谁先到谁停。
// 连接复用仅限本次复测内部。
func (s *Session) RunHls(i int64, manifestURL string, targetBitrateKbps, maxBytes, maxMediaSec int64, prog *Progress) (string, error) {
	n, err := s.nodeAt(i)
	if err != nil {
		return "", err
	}
	base, err := s.baseCtx()
	if err != nil {
		return "", err
	}
	if prog == nil {
		prog = &Progress{}
	}
	if targetBitrateKbps <= 0 {
		targetBitrateKbps = 10000
	}
	if maxMediaSec <= 0 {
		maxMediaSec = 30
	}

	ctx, cancel := context.WithCancel(base)
	defer cancel()
	tr := s.transport(n.proxy)
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, CheckRedirect: rejectRedirect}

	root, err := checkTestURL(manifestURL)
	if err != nil {
		return "", err
	}
	return measureHLS(ctx, client, root, targetBitrateKbps, maxBytes, maxMediaSec, prog)
}

func measureHLS(ctx context.Context, client *http.Client, root *url.URL, targetBitrateKbps, maxBytes, maxMediaSec int64, prog *Progress) (string, error) {
	fail := func(reason string) (string, error) {
		out, _ := json.Marshal(map[string]any{"aborted": reason, "bytes_total": prog.Bytes()})
		return string(out), nil
	}
	fetchText := func(u *url.URL) (string, string) {
		remaining := maxBytes - prog.Bytes()
		if remaining <= 0 {
			return "", "达到流量上限"
		}
		cctx, ccancel := context.WithTimeout(ctx, 20*time.Second)
		defer ccancel()
		req, err := http.NewRequestWithContext(cctx, http.MethodGet, u.String(), nil)
		if err != nil {
			return "", "清单地址无效"
		}
		req.Header.Set("Accept-Encoding", "identity")
		req.Header.Set("User-Agent", userAgent)
		resp, err := client.Do(req)
		if err != nil {
			return "", trimErr(err)
		}
		defer resp.Body.Close()
		if reason := invalidBody(resp); reason != "" {
			return "", reason
		}
		b, err := io.ReadAll(io.LimitReader(resp.Body, min(remaining, manifestLimit+1)))
		prog.addBytes(int64(len(b)))
		if err != nil {
			return "", trimErr(err)
		}
		if int64(len(b)) >= remaining {
			return "", "达到流量上限"
		}
		if len(b) > manifestLimit {
			return "", "清单过大"
		}
		text := strings.TrimSpace(string(b))
		if !strings.HasPrefix(text, "#EXTM3U") {
			return "", "无效的 HLS 清单"
		}
		return text, ""
	}
	manifestStart := time.Now()
	prog.setPhase("读取清单")
	text, reason := fetchText(root)
	if reason != "" {
		return fail(reason)
	}

	// 解析清单：可能是主清单（含变体）或媒体清单
	variantBw := int64(0)
	mediaURL := root
	if strings.Contains(text, "#EXT-X-STREAM-INF") {
		var best struct {
			bw  int64
			uri string
		}
		best.bw = -1
		lines := strings.Split(text, "\n")
		for li := 0; li < len(lines); li++ {
			line := strings.TrimSpace(lines[li])
			if !strings.HasPrefix(line, "#EXT-X-STREAM-INF") {
				continue
			}
			bw := int64(0)
			for _, kv := range splitAttrs(line) {
				if kv[0] == "BANDWIDTH" {
					bw, _ = strconv.ParseInt(kv[1], 10, 64)
				}
			}
			// 下一非空非注释行是 URI
			uri := ""
			for lj := li + 1; lj < len(lines); lj++ {
				cand := strings.TrimSpace(lines[lj])
				if cand == "" || strings.HasPrefix(cand, "#") {
					continue
				}
				uri = cand
				li = lj
				break
			}
			if uri == "" || bw <= 0 {
				continue
			}
			if best.bw < 0 || abs64(bw-targetBitrateKbps*1000) < abs64(best.bw-targetBitrateKbps*1000) {
				best.bw, best.uri = bw, uri
			}
		}
		if best.bw < 0 || best.uri == "" {
			return fail("主清单中没有可用变体")
		}
		variantBw = best.bw
		ref, err := root.Parse(best.uri)
		if err != nil {
			return fail("变体地址无效")
		}
		if !sameHost(ref, root) {
			return fail("变体地址不在允许的主机内")
		}
		mediaURL = ref
		text, reason = fetchText(mediaURL)
		if reason != "" {
			return fail(reason)
		}
	}
	manifestMs := time.Since(manifestStart).Milliseconds()
	// 媒体清单 → 分片列表
	type segPlan struct {
		uri    *url.URL
		extinf float64
	}
	var segs []segPlan
	{
		lines := strings.Split(text, "\n")
		pending := 0.0
		hasPend := false
		for _, raw := range lines {
			line := strings.TrimSpace(raw)
			if line == "" {
				continue
			}
			if strings.HasPrefix(line, "#EXTINF:") {
				v := strings.TrimPrefix(line, "#EXTINF:")
				if i := strings.IndexByte(v, ','); i >= 0 {
					v = v[:i]
				}
				f, err := strconv.ParseFloat(strings.TrimSpace(v), 64)
				if err != nil || f <= 0 || math.IsNaN(f) || math.IsInf(f, 0) || hasPend {
					return fail("无效的分片时长")
				}
				pending, hasPend = f, true
				continue
			}
			if strings.HasPrefix(line, "#EXT-X-BYTERANGE") || strings.HasPrefix(line, "#EXT-X-MAP") {
				return fail("暂不支持字节范围或独立初始化分片")
			}
			if strings.HasPrefix(line, "#EXT-X-KEY") {
				attrs := splitAttrs(line)
				method := "NONE"
				for _, kv := range attrs {
					if kv[0] == "METHOD" {
						method = kv[1]
					}
				}
				if method != "NONE" {
					return fail("清单包含加密分片，首版不支持")
				}
				continue
			}
			if strings.HasPrefix(line, "#") {
				continue
			}
			ref, err := mediaURL.Parse(line)
			if err != nil || !hasPend {
				return fail("分片地址或时长无效")
			}
			if !strings.EqualFold(ref.Scheme, "https") || !sameHost(ref, root) {
				return fail("分片地址不在允许的主机内")
			}
			d := 0.0
			if hasPend {
				d = pending
				hasPend = false
			}
			segs = append(segs, segPlan{uri: ref, extinf: d})
			if len(segs) >= 120 {
				break
			}
		}
	}
	if len(segs) == 0 {
		return fail("清单中没有分片")
	}

	// 逐片下载（同一次复测内复用连接池）
	var records []segRec
	var mediaSec float64
	aborted := ""
	buf := make([]byte, 64*1024)
	for si, sg := range segs {
		if mediaSec+1e-6 >= float64(maxMediaSec) {
			break
		}
		if ctx.Err() != nil {
			aborted = "已停止"
			break
		}
		remaining := maxBytes - prog.Bytes()
		if remaining <= 0 {
			aborted = "达到流量上限"
			break
		}
		prog.setPhase(fmt.Sprintf("分片 %d", si+1))
		rec := segRec{ExtinfSec: sg.extinf, StartMs: time.Since(manifestStart).Milliseconds()}
		readSegment(ctx, client, sg.uri, remaining, buf, prog, &rec)
		records = append(records, rec)
		prog.setElapsed(time.Since(manifestStart).Milliseconds())
		if !rec.OK {
			aborted = rec.Err
			break
		}
		mediaSec += sg.extinf
	}
	if aborted == "" && mediaSec+1e-6 < float64(maxMediaSec) {
		aborted = "样片时长不足"
	}
	prog.setPhase("完成")
	payload := map[string]any{
		"manifest_ms": manifestMs,
		"variant_bw":  variantBw,
		"segments":    records,
		"bytes_total": prog.Bytes(),
		"media_sec":   mediaSec,
	}
	if aborted != "" {
		payload["aborted"] = aborted
	}
	out, err := json.Marshal(payload)
	return string(out), err
}

// 只有完整读完的媒体分片才能增加可播放时长，预算截断和异常 EOF 只记流量。
func readSegment(base context.Context, client *http.Client, u *url.URL, remaining int64, buf []byte, prog *Progress, rec *segRec) {
	ctx, cancel := context.WithTimeout(base, 45*time.Second)
	defer cancel()
	t0 := time.Now()
	defer func() { rec.DoneMs = max(1, time.Since(t0).Milliseconds()) }()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		rec.Err = "分片地址无效"
		return
	}
	req.Header.Set("Accept-Encoding", "identity")
	req.Header.Set("User-Agent", userAgent)
	resp, err := client.Do(req)
	if err != nil {
		rec.Err = trimErr(err)
		return
	}
	defer resp.Body.Close()
	rec.Status = resp.StatusCode
	if reason := invalidBody(resp); reason != "" {
		rec.Err = reason
		return
	}
	for rec.Bytes < remaining {
		n, err := resp.Body.Read(buf[:min(int64(len(buf)), remaining-rec.Bytes)])
		if n > 0 {
			if rec.Bytes == 0 {
				rec.FirstByteMs = time.Since(t0).Milliseconds()
			}
			rec.Bytes += int64(n)
			prog.addBytes(int64(n))
		}
		if ctx.Err() != nil {
			rec.Err = trimErr(ctx.Err())
			return
		}
		if err != nil {
			if err != io.EOF {
				rec.Err = trimErr(err)
				return
			}
			if rec.Bytes == 0 {
				rec.Err = "空分片"
				return
			}
			rec.OK = true
			return
		}
	}
	if rec.Bytes == resp.ContentLength {
		rec.OK = true
	} else {
		rec.Err = "达到流量上限，分片未收完"
	}
}

func splitAttrs(line string) [][2]string {
	// 取 TAG: 之后的属性列表
	idx := strings.Index(line, ":")
	if idx < 0 {
		return nil
	}
	s := line[idx+1:]
	var out [][2]string
	for _, part := range splitCommas(s) {
		eq := strings.IndexByte(part, '=')
		if eq <= 0 {
			continue
		}
		k := strings.TrimSpace(part[:eq])
		v := strings.TrimSpace(part[eq+1:])
		v = strings.Trim(v, "\"")
		out = append(out, [2]string{k, v})
	}
	return out
}

// splitCommas 按逗号切分，跳过引号内的逗号。
func splitCommas(s string) []string {
	var parts []string
	var b strings.Builder
	inQuote := false
	for _, r := range s {
		switch {
		case r == '"':
			inQuote = !inQuote
			b.WriteRune(r)
		case r == ',' && !inQuote:
			parts = append(parts, b.String())
			b.Reset()
		default:
			b.WriteRune(r)
		}
	}
	if b.Len() > 0 {
		parts = append(parts, b.String())
	}
	return parts
}

func sameHost(a, b *url.URL) bool {
	return a.Scheme == "https" && a.User == nil && strings.EqualFold(a.Host, b.Host)
}

func abs64(v int64) int64 {
	if v < 0 {
		return -v
	}
	return v
}
