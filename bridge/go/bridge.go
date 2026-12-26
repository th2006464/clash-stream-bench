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
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/adapter"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	"gopkg.in/yaml.v3"
)

const (
	maxNodes          = 256
	maxErrLen         = 200
	manifestLimit     = 512 * 1024
	segFirstByteWait  = 15 * time.Second
	userAgent         = "csbench/0.1 (+https://github.com/th2006464/clash-stream-bench)"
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

func (p *Progress) Bytes() int64    { return atomic.LoadInt64(&p.bytes) }
func (p *Progress) ElapsedMs() int64 { return atomic.LoadInt64(&p.ms) }
func (p *Progress) Bps() int64      { return atomic.LoadInt64(&p.bps) }
func (p *Progress) Phase() string {
	v, _ := p.phase.Load().(string)
	return v
}

func (p *Progress) addBytes(n int64)          { atomic.AddInt64(&p.bytes, n) }
func (p *Progress) setElapsed(ms int64)       { atomic.StoreInt64(&p.ms, ms) }
func (p *Progress) setBps(b int64)            { atomic.StoreInt64(&p.bps, b) }
func (p *Progress) setPhase(s string)         { p.phase.Store(s) }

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

var initOnce sync.Once

// NewSession 创建会话。多次调用互不共享节点。
func NewSession() *Session {
	initOnce.Do(func() {})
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

// Cancel 取消当前所有在途测量；后续新测量使用新的上下文。
func (s *Session) Cancel() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cancel != nil {
		s.cancel()
	}
	s.ctx, s.cancel = context.WithCancel(context.Background())
}

// CloseSession 释放会话。
func (s *Session) CloseSession() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed {
		s.cancel()
		s.closed = true
	}
	s.nodes = nil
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
			if reason := validateServer(m); reason != "" {
				n.reason = reason
				break
			}
			p, err := adapter.ParseProxy(m)
			if err != nil {
				n.reason = trimErr(err)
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
		return 0, errors.New("会话已关闭")
	}
	s.nodes = nodes
	s.mu.Unlock()
	return supported, nil
}

// validateServer 校验 server/port 必填，并拒绝回环、内网与链路本地目标。
// 域名解析失败不拦截（拨号阶段自然失败并给出原因）。
func validateServer(m map[string]any) string {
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
	ips, err := net.LookupIP(server)
	if err != nil || len(ips) == 0 {
		return "" // 解析失败不拦截
	}
	for _, ip := range ips {
		if isPublicIP(ip) {
			return ""
		}
	}
	return "服务器地址不是公网地址"
}

func isPublicIP(ip net.IP) bool {
	return !(ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() ||
		ip.IsLinkLocalMulticast() || ip.IsUnspecified() || ip.IsMulticast())
}

func looksLikeBase64Links(s string) bool {
	t := strings.TrimSpace(s)
	if len(t) == 0 || len(t) > 8 {
		// 链接列表通常更长；这里只做轻量嗅探：包含 :// 协议前缀
	}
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

func trimErr(err error) string {
	msg := err.Error()
	if len(msg) > maxErrLen {
		msg = msg[:maxErrLen]
	}
	return msg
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
			return p.DialContext(ctx, md) // 禁止回退直连：失败直接报错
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
	if !strings.EqualFold(u.Scheme, "https") {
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
				_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
				resp.Body.Close()
				smp.OK = resp.StatusCode >= 200 && resp.StatusCode < 300
				smp.Status = resp.StatusCode
				if !firstByte.IsZero() {
					smp.TtfbMs = firstByte.Sub(t0).Milliseconds()
				}
				if !tlsStart.IsZero() && !tlsDone.IsZero() {
					smp.TlsMs = tlsDone.Sub(tlsStart).Milliseconds()
				}
			} else {
				smp.Err = trimErr(derr)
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

	ctx, cancel := context.WithCancel(base)
	defer cancel()
	tr := s.transport(n.proxy)
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, CheckRedirect: rejectRedirect}

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return "", err
	}
	req.Header.Set("Accept-Encoding", "identity")
	req.Header.Set("User-Agent", userAgent)
	req.Header.Set("Cache-Control", "no-cache")

	type result struct {
		Status       int     `json:"status"`
		Bytes        int64   `json:"bytes"`
		WarmupBytes  int64   `json:"warmup_bytes"`
		FirstByteMs  int64   `json:"first_byte_ms"`
		ElapsedMs    int64   `json:"elapsed_ms"`
		PerSecond    []int64 `json:"per_second"`
		Cancelled    bool    `json:"cancelled"`
		Invalid      string  `json:"invalid,omitempty"`
		Err          string  `json:"err,omitempty"`
	}
	res := result{PerSecond: []int64{}}

	doStart := time.Now()
	resp, derr := client.Do(req)
	if derr != nil {
		res.Err = trimErr(derr)
		if ctx.Err() != nil && base.Err() != nil {
			res.Cancelled = true
			res.Err = ""
		}
		out, _ := json.Marshal(res)
		return string(out), nil
	}
	if resp.StatusCode != 200 && resp.StatusCode != 206 {
		res.Status = resp.StatusCode
		res.Err = fmt.Sprintf("状态码 %d", resp.StatusCode)
		resp.Body.Close()
		out, _ := json.Marshal(res)
		return string(out), nil
	}
	res.Status = resp.StatusCode
	if enc := resp.Header.Get("Content-Encoding"); enc != "" && !strings.EqualFold(enc, "identity") {
		res.Invalid = "响应被压缩（" + enc + "）"
		resp.Body.Close()
		out, _ := json.Marshal(res)
		return string(out), nil
	}
	if ct := resp.Header.Get("Content-Type"); strings.Contains(strings.ToLower(ct), "text/html") {
		res.Invalid = "返回的是网页而不是测速文件"
		resp.Body.Close()
		out, _ := json.Marshal(res)
		return string(out), nil
	}
	if cl := resp.ContentLength; cl > 0 && cl < 64*1024 {
		res.Invalid = "文件过短，疑似错误页"
		resp.Body.Close()
		out, _ := json.Marshal(res)
		return string(out), nil
	}

	warmup := time.Duration(warmupMs) * time.Millisecond
	window := time.Duration(maxMs) * time.Millisecond
	buf := make([]byte, 64*1024)
	var firstByte time.Time
	var windowStart time.Time
	var total, warmupBytes int64
	readErr := ""

	for {
		if ctx.Err() != nil {
			break
		}
		nr, rerr := resp.Body.Read(buf)
		if nr > 0 {
			now := time.Now()
			if firstByte.IsZero() {
				firstByte = now
				res.FirstByteMs = now.Sub(doStart).Milliseconds()
				windowStart = now.Add(warmup)
				prog.setPhase("下载中")
			}
			total += int64(nr)
			prog.addBytes(int64(nr))
			if now.Before(windowStart) {
				warmupBytes += int64(nr)
			} else {
				idx := int(now.Sub(windowStart) / time.Second)
				for len(res.PerSecond) <= idx {
					res.PerSecond = append(res.PerSecond, 0)
				}
				res.PerSecond[idx] += int64(nr)
			}
			if firstByte != (time.Time{}) {
				elapsed := now.Sub(firstByte)
				prog.setElapsed(elapsed.Milliseconds())
				if elapsed > 250*time.Millisecond {
					prog.setBps(int64(float64(total-warmupBytes) / elapsed.Seconds()))
				}
			}
			if maxBytes > 0 && total-warmupBytes >= maxBytes {
				break
			}
			if !windowStart.IsZero() && window > 0 && now.Sub(windowStart) >= window {
				break
			}
		}
		if rerr != nil {
			if rerr != io.EOF && ctx.Err() == nil {
				readErr = trimErr(rerr)
			}
			break
		}
		// 预热期结束后仍要遵守整体墙钟：预热 + 窗口 + 1s 余量
		if firstByte != (time.Time{}) && window > 0 && time.Since(firstByte) > warmup+window+time.Second {
			break
		}
	}
	resp.Body.Close()

	res.Bytes = total - warmupBytes
	res.WarmupBytes = warmupBytes
	if !firstByte.IsZero() {
		res.ElapsedMs = time.Since(firstByte).Milliseconds()
	}
	if ctx.Err() != nil && base.Err() != nil {
		res.Cancelled = true
	}
	res.Err = readErr
	prog.setPhase("完成")
	out, _ := json.Marshal(res)
	return string(out), nil
}

// ---- HLS 测量 ---------------------------------------------------------

type segRec struct {
	URI         string  `json:"uri"`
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

	fetchText := func(u *url.URL, limit int64, timeout time.Duration) (string, int, error) {
		cctx, ccancel := context.WithTimeout(ctx, timeout)
		defer ccancel()
		req, err := http.NewRequestWithContext(cctx, http.MethodGet, u.String(), nil)
		if err != nil {
			return "", 0, err
		}
		req.Header.Set("Accept-Encoding", "identity")
		req.Header.Set("User-Agent", userAgent)
		resp, err := client.Do(req)
		if err != nil {
			return "", 0, err
		}
		defer resp.Body.Close()
		if resp.StatusCode != 200 && resp.StatusCode != 206 {
			return "", resp.StatusCode, fmt.Errorf("状态码 %d", resp.StatusCode)
		}
		b, err := io.ReadAll(io.LimitReader(resp.Body, limit))
		if err != nil {
			return "", resp.StatusCode, err
		}
		return string(b), resp.StatusCode, nil
	}

	manifestStart := time.Now()
	prog.setPhase("读取清单")
	root, err := checkTestURL(manifestURL)
	if err != nil {
		return "", err
	}
	text, _, err := fetchText(root, manifestLimit, 20*time.Second)
	if err != nil {
		out, _ := json.Marshal(map[string]any{"err": trimErr(err)})
		return string(out), nil
	}
	manifestMs := time.Since(manifestStart).Milliseconds()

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
			out, _ := json.Marshal(map[string]any{"err": "主清单中没有可用变体"})
			return string(out), nil
		}
		variantBw = best.bw
		ref, err := root.Parse(best.uri)
		if err != nil {
			out, _ := json.Marshal(map[string]any{"err": "变体地址无效"})
			return string(out), nil
		}
		if !sameHost(ref, root) {
			out, _ := json.Marshal(map[string]any{"err": "变体地址不在允许的主机内"})
			return string(out), nil
		}
		mediaURL = ref
		text, _, err = fetchText(mediaURL, manifestLimit, 20*time.Second)
		if err != nil {
			out, _ := json.Marshal(map[string]any{"err": trimErr(err)})
			return string(out), nil
		}
	}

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
				if err == nil {
					pending, hasPend = f, true
				}
				continue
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
					out, _ := json.Marshal(map[string]any{"err": "清单包含加密分片，首版不支持"})
					return string(out), nil
				}
				continue
			}
			if strings.HasPrefix(line, "#") {
				continue
			}
			ref, err := mediaURL.Parse(line)
			if err != nil {
				continue
			}
			if !strings.EqualFold(ref.Scheme, "https") || !sameHost(ref, root) {
				out, _ := json.Marshal(map[string]any{"err": "分片地址不在允许的主机内"})
				return string(out), nil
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
		out, _ := json.Marshal(map[string]any{"err": "清单中没有分片"})
		return string(out), nil
	}

	// 逐片下载（同一次复测内复用连接池）
	var records []segRec
	var bytesTotal, mediaSec int64
	aborted := ""
	for si, sg := range segs {
		if ctx.Err() != nil {
			aborted = "已停止"
			break
		}
		if maxBytes > 0 && bytesTotal >= maxBytes {
			aborted = "达到流量上限"
			break
		}
		if mediaSec >= maxMediaSec {
			break
		}
		prog.setPhase(fmt.Sprintf("分片 %d/%d", si+1, len(segs)))
		rec := segRec{URI: sg.uri.RequestURI(), ExtinfSec: sg.extinf}
		t0 := time.Now()
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, sg.uri.String(), nil)
		if err != nil {
			rec.Err = trimErr(err)
			records = append(records, rec)
			aborted = "请求构造失败"
			break
		}
		req.Header.Set("Accept-Encoding", "identity")
		req.Header.Set("User-Agent", userAgent)
		resp, err := client.Do(req)
		if err != nil {
			rec.Err = trimErr(err)
			if ctx.Err() != nil {
				rec.Err = ""
				aborted = "已停止"
			}
				records = append(records, rec)
				break
			}
			rec.Status = resp.StatusCode
		rec.OK = resp.StatusCode == 200 || resp.StatusCode == 206
		var segBytes int64
		if rec.OK {
			buf := make([]byte, 64*1024)
			for {
				if ctx.Err() != nil {
					break
				}
				nr, rerr := resp.Body.Read(buf)
				if nr > 0 {
					now := time.Now()
					if rec.FirstByteMs == 0 {
						rec.FirstByteMs = now.Sub(t0).Milliseconds()
					}
					segBytes += int64(nr)
					bytesTotal += int64(nr)
					prog.addBytes(int64(nr))
					if maxBytes > 0 && bytesTotal >= maxBytes {
						break
					}
				}
				if rerr != nil {
					if rerr != io.EOF {
						rec.Err = trimErr(rerr)
					}
					break
				}
			}
		}
		resp.Body.Close()
		rec.Bytes = segBytes
		rec.DoneMs = time.Since(t0).Milliseconds()
		records = append(records, rec)
		mediaSec += int64(sg.extinf + 0.5)
		prog.setElapsed(time.Since(manifestStart).Milliseconds())
		if !rec.OK || rec.Err != "" {
			aborted = "分片失败"
			break
		}
		if sg.extinf > 0 && int64(sg.extinf+0.5) >= maxMediaSec {
			break
		}
	}
	prog.setPhase("完成")
	payload := map[string]any{
		"manifest_ms": manifestMs,
		"variant_bw":  variantBw,
		"segments":    records,
		"bytes_total": bytesTotal,
		"media_sec":   mediaSec,
	}
	if aborted != "" {
		payload["aborted"] = aborted
	}
	out, _ := json.Marshal(payload)
	return string(out), nil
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
	ah, bh := a.Hostname(), b.Hostname()
	return strings.EqualFold(ah, bh)
}

func abs64(v int64) int64 {
	if v < 0 {
		return -v
	}
	return v
}

// 防止未使用导入（部分平台编译差异）。
var _ = os.Getenv
