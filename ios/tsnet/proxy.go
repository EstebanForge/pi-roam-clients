package tsbridge

import (
	"fmt"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strings"
)

func newReverseProxy(upstream *url.URL, tr http.RoundTripper, proxyHost string) *httputil.ReverseProxy {
	upstreamOrigin := upstream.Scheme + "://" + upstream.Host
	proxyOrigin := "http://" + proxyHost
	rp := &httputil.ReverseProxy{
		Transport:     tr,
		FlushInterval: -1,
	}
	rp.Rewrite = func(pr *httputil.ProxyRequest) {
		pr.SetURL(upstream)
		rewriteOriginHeaders(pr.Out.Header, pr.In.Host, upstreamOrigin)
	}
	rp.ModifyResponse = func(resp *http.Response) error {
		if csp := resp.Header.Get("Content-Security-Policy"); csp != "" {
			csp = strings.ReplaceAll(csp, upstreamOrigin, proxyOrigin)
			csp = strings.ReplaceAll(csp, "wss://"+upstream.Host, "ws://"+proxyHost)
			csp = strings.ReplaceAll(csp, "ws://"+upstream.Host, "ws://"+proxyHost)
			resp.Header.Set("Content-Security-Policy", csp)
		}
		if loc := resp.Header.Get("Location"); loc != "" {
			if u, err := url.Parse(loc); err == nil && u.IsAbs() && strings.EqualFold(u.Host, upstream.Host) {
				u.Scheme = "http"
				u.Host = proxyHost
				resp.Header.Set("Location", u.String())
			}
		}
		return nil
	}
	rp.ErrorHandler = func(w http.ResponseWriter, r *http.Request, err error) {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		w.WriteHeader(http.StatusBadGateway)
		fmt.Fprintf(w, "pi-roam tunnel error: %v\n", err)
	}
	return rp
}

func rewriteOriginHeaders(h http.Header, proxyHost, upstreamOrigin string) {
	if origin := h.Get("Origin"); origin != "" {
		if u, err := url.Parse(origin); err == nil && strings.EqualFold(u.Host, proxyHost) {
			h.Set("Origin", upstreamOrigin)
		}
	}
	if ref := h.Get("Referer"); ref != "" {
		if u, err := url.Parse(ref); err == nil && strings.EqualFold(u.Host, proxyHost) {
			if up, err := url.Parse(upstreamOrigin); err == nil {
				u.Scheme = up.Scheme
				u.Host = up.Host
				h.Set("Referer", u.String())
			}
		}
	}
}
