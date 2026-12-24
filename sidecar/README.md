# sidecar

The Go half of the embedded tailnet: one binary that runs a tsnet node plus an `httputil.ReverseProxy` on a fixed loopback port, so the Tauri webview keeps a stable origin while all traffic rides the embedded node.

## Protocol

The Tauri shell starts `piroam-tsnet` with flags and reads JSON lines from stdout:

```
piroam-tsnet --state-dir <dir> --upstream https://host:port --port 7832 --hostname <name>
```

Events on stdout:

```json
{"event":"proxy","url":"http://127.0.0.1:7832"}
{"event":"state","state":"NeedsLogin","authUrl":"https://login.tailscale.com/a/..."}
{"event":"state","state":"Running"}
{"event":"error","message":"..."}
```

The shell kills the process to stop it. Tailnet identity and the node key persist in `--state-dir`, so later starts reconnect without a browser step. tsnet logs go to stderr.

The proxy dials only the pinned upstream through tsnet, rewrites `Origin`/`Referer` to the upstream origin, rewrites CSP and `Location` references back to the loopback origin, passes `Accept-Encoding` untouched, and flushes every chunk for SSE. Upstream failure is a visible 502 ("pi-roam tunnel error"), never a silent empty page.

## Build

```sh
go test ./...
go build -tags ts_omit_logtail,ts_omit_netlog -o piroam-tsnet .
```

The omit tags compile out Tailscale's logtail upload path (privacy win, and the path panics where no cache dir exists). `scripts/build-sidecar.sh` builds for the host triple into `src-tauri/binaries/piroam-tsnet-<triple>`.

Cross-compile with `GOOS`/`GOARCH` and `TAURI_TARGET_TRIPLE`, for example:

```sh
GOOS=darwin GOARCH=arm64 TAURI_TARGET_TRIPLE=aarch64-apple-darwin ./scripts/build-sidecar.sh
```
