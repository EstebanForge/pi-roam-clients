package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

func TestEncodingPassthrough(t *testing.T) {
	var gotAE string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAE = r.Header.Get("Accept-Encoding")
		w.WriteHeader(200)
	}))
	defer up.Close()
	u, _ := url.Parse(up.URL)
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.DisableCompression = true
	rp := newReverseProxy(u, tr, "127.0.0.1:7832")
	req := httptest.NewRequest("GET", "/", nil)
	req.Header.Set("Accept-Encoding", "gzip")
	rec := httptest.NewRecorder()
	rp.ServeHTTP(rec, req)
	if gotAE != "gzip" {
		t.Fatalf("upstream Accept-Encoding = %q, want untouched gzip", gotAE)
	}
}

func TestFlushImmediate(t *testing.T) {
	u, _ := url.Parse("https://upstream.example")
	rp := newReverseProxy(u, http.DefaultTransport, "127.0.0.1:7832")
	if rp.FlushInterval != -1 {
		t.Fatalf("FlushInterval = %v, want -1 (unbuffered for SSE)", rp.FlushInterval)
	}
}

func TestErrorBodyNamesTunnel(t *testing.T) {
	// Upstream that refuses: the 502 body must say it is a tunnel error
	// so the SPA's error card can tell tunnel-down from serve-down.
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

func TestOriginRewrittenAndCspRewritten(t *testing.T) {
	var gotOrigin string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotOrigin = r.Header.Get("Origin")
		w.Header().Set("Content-Security-Policy", "script-src "+"http://"+r.Host+"/_chord/web/ 'nonce-x'; connect-src 'self' wss://"+r.Host)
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
		t.Fatalf("Origin = %q, want upstream origin %q", gotOrigin, up.URL)
	}
	csp := rec.Header().Get("Content-Security-Policy")
	if !strings.Contains(csp, "http://127.0.0.1:7832/_chord/web/") {
		t.Fatalf("CSP = %q, want loopback script-src", csp)
	}
	if !strings.Contains(csp, "ws://127.0.0.1:7832") {
		t.Fatalf("CSP = %q, want loopback ws connect-src", csp)
	}
}

func TestAbsoluteLocationRewritten(t *testing.T) {
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Location", "https://"+r.Host+"/next?a=1")
		w.WriteHeader(302)
	}))
	defer up.Close()
	u, _ := url.Parse(up.URL)
	rp := newReverseProxy(u, http.DefaultTransport, "127.0.0.1:7832")
	rec := httptest.NewRecorder()
	rp.ServeHTTP(rec, httptest.NewRequest("GET", "/", nil))
	if loc := rec.Header().Get("Location"); loc != "http://127.0.0.1:7832/next?a=1" {
		t.Fatalf("Location = %q, want rewritten to loopback", loc)
	}
}

func TestDeviceHostname(t *testing.T) {
	if got := deviceHostname("My Box"); got != "My Box" {
		t.Fatalf("configured hostname changed: %q", got)
	}
	got := deviceHostname("")
	if !strings.HasPrefix(got, "pi-roam-") || strings.ContainsAny(got, " _.") {
		t.Fatalf("derived hostname = %q, want sanitized pi-roam-<host>", got)
	}
	if len(got) > 63 {
		t.Fatalf("derived hostname too long: %d", len(got))
	}
}
