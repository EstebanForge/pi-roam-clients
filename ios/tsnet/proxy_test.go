package tsbridge

import (
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

func TestErrorBodyNamesTunnel(t *testing.T) {
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	up.Close()
	u, _ := url.Parse(up.URL)
	rp := newReverseProxy(u, http.DefaultTransport, "127.0.0.1:7832")
	rec := httptest.NewRecorder()
	rp.ServeHTTP(rec, httptest.NewRequest("GET", "/", nil))
	if rec.Code != http.StatusBadGateway {
		t.Fatalf("code = %d, want 502", rec.Code)
	}
	b, _ := io.ReadAll(rec.Body)
	if !strings.Contains(string(b), "tunnel error") {
		t.Fatalf("body %q, want tunnel-error wording", b)
	}
}

func TestOriginAndCspRewritten(t *testing.T) {
	var gotOrigin string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotOrigin = r.Header.Get("Origin")
		w.Header().Set("Content-Security-Policy", "script-src http://"+r.Host+"/_chord/web/; connect-src wss://"+r.Host)
		w.WriteHeader(200)
	}))
	defer up.Close()
	u, _ := url.Parse(up.URL)
	rp := newReverseProxy(u, http.DefaultTransport, "127.0.0.1:7832")
	req := httptest.NewRequest("POST", "http://127.0.0.1:7832/x", nil)
	req.Host = "127.0.0.1:7832"
	req.Header.Set("Origin", "http://127.0.0.1:7832")
	rec := httptest.NewRecorder()
	rp.ServeHTTP(rec, req)
	if gotOrigin != up.URL {
		t.Fatalf("Origin = %q, want upstream origin", gotOrigin)
	}
	csp := rec.Header().Get("Content-Security-Policy")
	if !strings.Contains(csp, "http://127.0.0.1:7832/_chord/web/") || !strings.Contains(csp, "ws://127.0.0.1:7832") {
		t.Fatalf("CSP = %q, want loopback references", csp)
	}
}

func TestFlushImmediate(t *testing.T) {
	u, _ := url.Parse("https://upstream.example")
	rp := newReverseProxy(u, http.DefaultTransport, "127.0.0.1:7832")
	if rp.FlushInterval != -1 {
		t.Fatalf("FlushInterval = %v, want -1", rp.FlushInterval)
	}
}

func TestLocationAndRefererRewritten(t *testing.T) {
	var gotReferer string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotReferer = r.Header.Get("Referer")
		w.Header().Set("Location", "https://"+r.Host+"/next?a=1")
		w.WriteHeader(302)
	}))
	defer up.Close()
	u, _ := url.Parse(up.URL)
	rp := newReverseProxy(u, http.DefaultTransport, "127.0.0.1:7832")
	req := httptest.NewRequest("GET", "http://127.0.0.1:7832/page", nil)
	req.Host = "127.0.0.1:7832"
	req.Header.Set("Referer", "http://127.0.0.1:7832/page")
	rec := httptest.NewRecorder()
	rp.ServeHTTP(rec, req)
	if loc := rec.Header().Get("Location"); loc != "http://127.0.0.1:7832/next?a=1" {
		t.Fatalf("Location = %q, want rewritten to loopback", loc)
	}
	if gotReferer != up.URL+"/page" {
		t.Fatalf("Referer = %q, want upstream origin", gotReferer)
	}
}
