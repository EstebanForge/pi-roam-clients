// Command piroam-tsnet runs the embedded tailnet node and the loopback
// reverse proxy the desktop app's webview talks to. The Tauri shell starts
// it, reads JSON events from stdout, and kills it to stop.
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"

	"tailscale.com/tsnet"
)

type event struct {
	Event   string `json:"event"`
	URL     string `json:"url,omitempty"`
	State   string `json:"state,omitempty"`
	AuthURL string `json:"authUrl,omitempty"`
	Message string `json:"message,omitempty"`
}

var (
	emitMu sync.Mutex
	emitW  = os.Stdout
)

func emit(e event) {
	emitMu.Lock()
	defer emitMu.Unlock()
	b, err := json.Marshal(e)
	if err != nil {
		return
	}
	b = append(b, '\n')
	_, _ = emitW.Write(b)
}

func fail(format string, args ...any) {
	emit(event{Event: "error", Message: fmt.Sprintf(format, args...)})
	os.Exit(1)
}

// deviceHostname builds a tailnet-safe hostname when none is configured.
func deviceHostname(configured string) string {
	h := strings.TrimSpace(configured)
	if h == "" {
		raw, _ := os.Hostname()
		var b strings.Builder
		for _, r := range strings.ToLower(raw) {
			switch {
			case r >= 'a' && r <= 'z', r >= '0' && r <= '9', r == '-':
				b.WriteRune(r)
			}
		}
		h = strings.Trim(b.String(), "-")
		if h == "" {
			h = "desktop"
		}
		h = "pi-roam-" + h
	}
	if len(h) > 63 {
		h = strings.Trim(h[:63], "-")
	}
	return h
}

func main() {
	stateDir := flag.String("state-dir", "", "directory for tailscaled state (required)")
	upstreamRaw := flag.String("upstream", "", "pinned upstream https URL (required)")
	port := flag.Int("port", 7832, "loopback proxy port")
	hostname := flag.String("hostname", "", "tailnet device name (default pi-roam-<hostname>)")
	watchStdin := flag.Bool("exit-on-stdin-close", false, "exit when stdin reaches EOF (parent process died)")
	flag.Parse()

	if *stateDir == "" {
		fail("missing --state-dir")
	}
	u, err := url.Parse(*upstreamRaw)
	if err != nil || u.Scheme != "https" || u.Host == "" {
		fail("upstream must be an absolute https URL, got %q", *upstreamRaw)
	}
	if *port < 1024 || *port > 65535 {
		fail("proxy port %d out of range 1024-65535", *port)
	}
	if err := os.MkdirAll(*stateDir, 0o700); err != nil {
		fail("state dir: %v", err)
	}
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", *port))
	if err != nil {
		fail("proxy port %d: %v (pick another in settings)", *port, err)
	}
	proxyHost := ln.Addr().String()

	s := &tsnet.Server{
		Dir:      *stateDir,
		Hostname: deviceHostname(*hostname),
	}
	if err := s.Start(); err != nil {
		ln.Close()
		fail("tsnet: %v", err)
	}

	var tr http.RoundTripper = http.DefaultTransport.(*http.Transport).Clone()
	if hc := s.HTTPClient(); hc != nil && hc.Transport != nil {
		tr = hc.Transport
	}
	if tt, ok := tr.(*http.Transport); ok {
		c := tt.Clone()
		c.DisableCompression = true // pass Accept-Encoding/Content-Encoding untouched
		tr = c
	}

	px := &http.Server{
		Handler:           newReverseProxy(u, tr, proxyHost),
		ReadHeaderTimeout: 10 * time.Second,
	}
	go func() {
		_ = px.Serve(ln)
	}()
	emit(event{Event: "proxy", URL: "http://" + proxyHost})

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if *watchStdin {
		// macOS has no parent-death signal; the shell's stdin pipe closes
		// when the app dies, so EOF here means no one owns the tunnel.
		go func() {
			_, _ = io.Copy(io.Discard, os.Stdin)
			stop()
		}()
	}
	go func() {
		<-ctx.Done()
		_ = px.Close()
		_ = s.Close()
	}()

	// Poll the backend state and report changes; auth URLs appear a few
	// seconds after Start, so the poll keeps running for the whole session.
	var lastState, lastAuth string
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for {
		reportState(s, &lastState, &lastAuth)
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}

func reportState(s *tsnet.Server, lastState, lastAuth *string) {
	lc, err := s.LocalClient()
	if err != nil {
		return
	}
	st, err := lc.Status(context.Background())
	if err != nil {
		return
	}
	state := st.BackendState
	authURL := ""
	if state == "NeedsLogin" {
		authURL = st.AuthURL
	}
	if state == *lastState && authURL == *lastAuth {
		return
	}
	*lastState = state
	*lastAuth = authURL
	emit(event{Event: "state", State: state, AuthURL: authURL})
}
