package bridge

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

func fixture(t *testing.T, handle http.HandlerFunc) (*http.Client, *url.URL) {
	t.Helper()
	server := httptest.NewTLSServer(handle)
	t.Cleanup(server.Close)
	u, _ := url.Parse(server.URL)
	c := server.Client()
	c.Timeout = 2 * time.Second
	c.CheckRedirect = rejectRedirect
	return c, u
}

func TestBudgetIncludesWarmupAndPartialReads(t *testing.T) {
	c, u := fixture(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Write(make([]byte, 200000))
	})
	p := &Progress{}
	_, err := measureDownload(context.Background(), c, u, 1000, 8000, 70123, p)
	if err != nil || p.Bytes() != 70123 {
		t.Fatalf("read %d, want exactly 70123 including warmup: %v", p.Bytes(), err)
	}
}

func TestBodyStallEndsAtDeadline(t *testing.T) {
	c, u := fixture(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Write(make([]byte, 80000))
		w.(http.Flusher).Flush()
		<-r.Context().Done()
	})
	start := time.Now()
	data, _ := measureDownload(context.Background(), c, u, 0, 100, 1000000, &Progress{})
	if time.Since(start) > time.Second || strings.Contains(data, "err") {
		t.Fatalf("read blocked past window: %s", data)
	}
}

func TestShortResponseIsInvalid(t *testing.T) {
	c, u := fixture(t, func(w http.ResponseWriter, r *http.Request) { w.Write(make([]byte, 80000)) })
	data, _ := measureDownload(context.Background(), c, u, 0, 1000, 2000000, &Progress{})
	if !strings.Contains(data, "invalid") {
		t.Fatal(data)
	}
}

func TestVideoBudgetAndFractionalDurations(t *testing.T) {
	const manifest = "#EXTM3U\n#EXTINF:1.6,\na.ts\n#EXTINF:1.6,\nb.ts\n#EXTINF:1.6,\nc.ts\n#EXT-X-ENDLIST\n"
	c, u := fixture(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/" {
			fmt.Fprint(w, manifest)
			return
		}
		w.Header().Set("Content-Type", "video/mp2t")
		w.Write(make([]byte, 2000))
	})
	for _, test := range []struct {
		cap      int64
		complete bool
	}{
		{30, false}, {int64(len(manifest)) + 2200, false}, {int64(len(manifest)) + 6000, true},
	} {
		p := &Progress{}
		data, _ := measureHLS(context.Background(), c, u, 10000, test.cap, 4, p)
		var result struct {
			Segments []segRec
			Aborted  string
			Err      string
		}
		if err := json.Unmarshal([]byte(data), &result); err != nil {
			t.Fatal(err)
		}
		if p.Bytes() != test.cap || (result.Aborted == "" && result.Err == "") != test.complete {
			t.Errorf("cap %d read %d: %s", test.cap, p.Bytes(), data)
		}
		if !test.complete && len(result.Segments) > 1 && result.Segments[1].OK {
			t.Error("partial segment reported success")
		}
		if test.complete && len(result.Segments) != 3 {
			t.Error("rounded EXTINF prematurely")
		}
	}
}

func TestHLSErrorPageAndIncompleteClip(t *testing.T) {
	for _, ct := range []string{"text/html", "video/mp2t"} {
		c, u := fixture(t, func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/" {
				fmt.Fprint(w, "#EXTM3U\n#EXTINF:6,\na.ts\n#EXT-X-ENDLIST\n")
				return
			}
			w.Header().Set("Content-Type", ct)
			w.Write([]byte("sample"))
		})
		data, _ := measureHLS(context.Background(), c, u, 10000, 400000, 30, &Progress{})
		if !strings.Contains(data, "aborted") || (ct == "text/html" && strings.Contains(data, `"ok":true`)) {
			t.Fatal(data)
		}
	}
}

func TestCompleteDownloadAndCancelledSession(t *testing.T) {
	c, u := fixture(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Write(make([]byte, 100000))
		w.(http.Flusher).Flush()
		time.Sleep(30 * time.Millisecond)
		w.Write(make([]byte, 100000))
	})
	p := &Progress{}
	data, _ := measureDownload(context.Background(), c, u, 0, 2000, 200000, p)
	var sample struct {
		Bytes        int
		Invalid, Err string
		Elapsed      int64 `json:"elapsed_ms"`
	}
	if err := json.Unmarshal([]byte(data), &sample); err != nil || sample.Bytes != 200000 || sample.Invalid != "" || sample.Err != "" || sample.Elapsed <= 0 {
		t.Fatalf("complete: %s", data)
	}
	s := NewSession()
	defer s.CloseSession()
	s.Cancel()
	ctx, _ := s.baseCtx()
	if ctx.Err() == nil {
		t.Fatal("queued requests should remain cancelled")
	}
	s.Resume()
	ctx, _ = s.baseCtx()
	if ctx.Err() != nil {
		t.Fatal("session did not resume")
	}
}

func TestMasterAndMediaPlaylistShareBudget(t *testing.T) {
	const master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=9000000\nchosen.m3u8\n"
	const media = "#EXTM3U\n#EXTINF:10,\na.ts\n#EXTINF:10,\nb.ts\n#EXTINF:10,\nc.ts\n#EXT-X-ENDLIST\n"
	c, u := fixture(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/":
			fmt.Fprint(w, master)
		case "/chosen.m3u8":
			fmt.Fprint(w, media)
		case "/a.ts", "/b.ts", "/c.ts":
			w.Write(make([]byte, 10000))
		default:
			t.Errorf("wrong variant: %s", r.URL.Path)
		}
	})
	p := &Progress{}
	data, _ := measureHLS(context.Background(), c, u, 10000, 80000000, 30, p)
	if p.Bytes() != int64(30000+len(media)+len(master)) || !strings.Contains(data, `"variant_bw":9000000`) || strings.Contains(data, "aborted") {
		t.Fatal(data)
	}
}

func TestSafeErrorsAndSameOrigin(t *testing.T) {
	base, _ := url.Parse("https://example.org/master")
	for _, link := range []string{"http://example.org/media", "https://example.org:8443/media", "https://other.example.org/media"} {
		u, _ := url.Parse(link)
		if sameHost(u, base) {
			t.Errorf("should reject different origin %s", link)
		}
	}
	if strings.Contains(trimErr(fmt.Errorf("https://example.org/?token=private")), "private") {
		t.Error("error leaked query")
	}
}
