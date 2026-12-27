// Package tsbridge runs the embedded tsnet node and the loopback reverse
// proxy the iOS WKWebView talks to. Swift only starts and stops it.
package tsbridge

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"sync"
	"time"

	"tailscale.com/tsnet"
)

var (
	mu     sync.Mutex
	srv    *tsnet.Server
	px     *http.Server
	pxAddr string
)

// Start boots the node and the proxy. stateDir holds tailscaled state
// (app-private); port is the configured loopback port; hostname is the
// tailnet device name; upstream is the pinned https://…ts.net:PORT base URL.
func Start(stateDir, hostname, upstream string, port int) (string, error) {
	mu.Lock()
	defer mu.Unlock()
	if srv != nil {
		return pxAddr, nil
	}
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		return "", fmt.Errorf("state dir: %w", err)
	}
	u, err := url.Parse(upstream)
	if err != nil || u.Scheme != "https" || u.Host == "" {
		return "", fmt.Errorf("upstream must be an absolute https URL, got %q", upstream)
	}
	if port < 1024 || port > 65535 {
		return "", fmt.Errorf("proxy port %d out of range", port)
	}
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return "", fmt.Errorf("proxy port %d: %w (pick another in settings)", port, err)
	}
	if hostname == "" {
		hostname = "pi-roam-ios"
	}
	s := &tsnet.Server{
		Dir:      stateDir,
		Hostname: hostname,
	}
	if err := s.Start(); err != nil {
		ln.Close()
		return "", fmt.Errorf("tsnet: %w", err)
	}

	var tr http.RoundTripper = http.DefaultTransport.(*http.Transport).Clone()
	if hc := s.HTTPClient(); hc != nil && hc.Transport != nil {
		tr = hc.Transport
	}
	if tt, ok := tr.(*http.Transport); ok {
		c := tt.Clone()
		c.DisableCompression = true
		tr = c
	}

	proxyHost := ln.Addr().String()
	srvHTTP := &http.Server{
		Handler:           newReverseProxy(u, tr, proxyHost),
		ReadHeaderTimeout: 10 * time.Second,
	}
	px = srvHTTP
	go func() {
		_ = srvHTTP.Serve(ln)
	}()
	srv = s
	pxAddr = "http://" + proxyHost
	return pxAddr, nil
}

// State returns the tsnet backend state string.
func State() string {
	mu.Lock()
	defer mu.Unlock()
	if srv == nil {
		return "NotStarted"
	}
	lc, err := srv.LocalClient()
	if err != nil {
		return "StatusError:" + err.Error()
	}
	st, err := lc.Status(context.Background())
	if err != nil {
		return "StatusError:" + err.Error()
	}
	return st.BackendState
}

// LoginURL returns the pending auth URL, or "" when not needed.
func LoginURL() string {
	mu.Lock()
	defer mu.Unlock()
	if srv == nil {
		return ""
	}
	lc, err := srv.LocalClient()
	if err != nil {
		return ""
	}
	st, err := lc.Status(context.Background())
	if err != nil {
		return ""
	}
	if st.BackendState == "NeedsLogin" {
		return st.AuthURL
	}
	return ""
}

// ProxyURL returns the loopback base URL the webview should load.
func ProxyURL() string {
	mu.Lock()
	defer mu.Unlock()
	return pxAddr
}

// Stop tears the proxy and the node down, keeping the state dir so the
// next Start reconnects without a browser step.
func Stop() {
	mu.Lock()
	defer mu.Unlock()
	if px != nil {
		px.Close()
		px = nil
	}
	if srv != nil {
		srv.Close()
		srv = nil
	}
	pxAddr = ""
}

// SignOut stops everything and wipes the node identity from disk.
func SignOut(stateDir string) {
	Stop()
	mu.Lock()
	defer mu.Unlock()
	_ = os.RemoveAll(stateDir)
}
