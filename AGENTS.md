# AGENTS.md

Operating guide for coding agents working on Pi Roam Desktop.

## Project overview

Tauri 2 desktop shell for Pi Roam, the same idea as `pi-roam-android`: a thin webview that loads your Pi Roam server, with an embedded Tailscale node (tsnet) so the machine needs no Tailscale VPN app. The Go sidecar owns the tsnet node and a loopback reverse proxy; the Rust shell starts it, reads JSON events, and navigates the webview between a local status/setup UI and the remote Pi Roam page.

## Layout

- `sidecar/`: Go module. `main.go` (flags, event protocol, tsnet lifecycle), `proxy.go` (reverse proxy), tests.
- `src-tauri/`: Rust shell. `src/config.rs` (config file, URL normalization/origin helpers), `src/lib.rs` (state, tunnel manager, windows, menu, commands, navigation guard).
- `ui/`: static local UI (setup, tunnel status, settings) served by Tauri. No bundler, no npm; uses `window.__TAURI__` via `withGlobalTauri`.
- `scripts/build-sidecar.sh`: builds `src-tauri/binaries/piroam-tsnet-<triple>` (gitignored).

## Commands

```sh
just ci            # go vet + go test, cargo test, debug build
just sidecar       # build sidecar for host triple
just test-sidecar  # go vet + go test in sidecar/
just test-rust     # cargo test
just build         # sidecar + cargo build (debug)
just build-release # sidecar + cargo build --release
just release-linux # Linux host binaries tarball in dist/linux/
just release-macos # signed, notarized macOS arm64 app in dist/macos/
just release       # ci + release-linux + release-macos
```

Release flow: update `CHANGELOG.md` and the version in `src-tauri/tauri.conf.json` and `src-tauri/Cargo.toml`, commit, tag `X.Y.Z` (no `v` prefix), push main and tag, run `just release`, then `gh release create X.Y.Z dist/linux/PiRoam-*.tar.gz dist/macos/PiRoam-*.zip dist/macos/PiRoam-*.tar.gz`.

macOS arm64 cross-build (sign + notarize + staple): `just release-macos` (or `./scripts/macos-cross/release-macos.sh`), output in `dist/macos/`. It needs the macOS SDK at `~/.local/opt/macos-sdk/MacOSX.sdk`, `ld64.lld`, `rcodesign`, and the Developer ID keys in `~/Dev/Sign-Keys-Certs/xyz-actitud` (`developer-id-application.p12`, `p12-password`, `asc-api-key.json`). The build uses `PATH=$HOME/.cargo/bin:$PATH` (Homebrew rust lacks the darwin std), `--features tauri/custom-protocol`, and bundles the darwin sidecar at `Contents/MacOS/piroam-tsnet` (Tauri resolves sidecars next to the main executable). `Info.plist` carries `NSAllowsLocalNetworking` for the loopback proxy origin.

Run: `./src-tauri/target/debug/pi-roam-desktop`. Headless Linux test: run under `xvfb-run` with `WEBKIT_DISABLE_COMPOSITING_MODE=1 WEBKIT_DISABLE_DMABUF_RENDERER=1 LIBGL_ALWAYS_SOFTWARE=1` and `XDG_CONFIG_HOME`/`XDG_DATA_HOME` pointing at a temp dir; drive with `xdotool`, capture with `ffmpeg -f x11grab`.

## Architecture facts (do not regress)

- **Stable origin**: embedded mode loads `http://127.0.0.1:<local_port>` (default 7832). Pi Roam stores its sign-in token in localStorage for the page origin; changing the port logs the app out. Same contract as `pi-roam-android`.
- **Proxy rewrites**: the proxy dials only the pinned upstream through tsnet, rewrites `Origin`/`Referer` to the upstream origin, rewrites CSP and absolute `Location` headers back to the loopback origin, passes `Accept-Encoding` untouched, and uses `FlushInterval: -1` for SSE. A dead tunnel is a visible 502 "pi-roam tunnel error".
- **Identity, not tokens**: embedded mode injects no bearer token; Pi Roam sign-in rides the webview's sign-in link and localStorage, exactly as `pi-roam-android`. `pi-roam` rejects unknown `Host` headers, so the Pi must list its ts.net host name under Settings → Global → Public address.
- **Event protocol**: sidecar stdout is JSON lines (`proxy`, `state`, `error`); the Rust side dedupes by generation counter and kills the child to stop. State dir is `<app_data_dir>/tsnet`; config is `<app_config_dir>/config.json`.
- **Navigation guard**: the main webview may load the local UI, the proxy origin (embedded), or the server origin (direct). Absolute links to the server origin are rewritten to the proxy origin so the stable-origin localStorage keeps working. Everything else opens in the system browser via the opener plugin. Popups (`window.open`) are denied and opened externally. The remote Pi Roam page gets no Tauri IPC (capability has no `remote`).
- **Link clicks**: WebKit does not call Tauri's new-window or navigation hooks for `target=_blank` anchors (Pi Roam markdown links use `rel="noopener noreferrer"`) and drops `mailto:` before the navigation hook. `src-tauri/src/link_guard.js` is injected with `initialization_script`: it turns external and `target=_blank` link clicks and concrete `window.open` calls into a top-level navigation attempt, which `main_guard` handles (server origin rewrites to loopback, other origins open in the browser). `mailto:` goes through the token-guarded loopback open bridge in `lib.rs` (`start_open_bridge`). Test fixture: `http://127.0.0.1:7998` page with links, fake `xdg-open` in PATH.
- **Loopback rule**: a server URL with a loopback host forces direct mode (tsnet cannot dial loopback usefully). A loopback owner link pasted while a server is configured keeps the configured server and only takes the link's path/fragment.
- **Config keys** match `pi-roam-android`'s `config.json`: `server_url`, `use_embedded_tailnet`, `local_port`, `device_name` (plus `_help`).
- **Icons**: `src-tauri/icons/` is generated with `npx @tauri-apps/cli@2 icon assets/icon-source.png` (macOS icns, Windows ico, Linux pngs); `assets/icon-source.png` is the 1024 masked Pi Roam tile with a 48 px `#edbb57` outline (about 6 px at 128 px display, added for contrast on dark backgrounds). `ui/icon.png` is the same artwork resized to 256 for the local UI header.
- **Sidecar build tags**: `ts_omit_logtail,ts_omit_netlog` compile out Tailscale log upload and avoid LogsDir issues. Stock `tailscale.com v1.106.4` works on desktop (no Android netlink patch needed).

## Gotchas

- Tauri sidecar resolution copies `src-tauri/binaries/piroam-tsnet-<triple>` to `target/<profile>/piroam-tsnet` at build time. Rebuild the sidecar (`just sidecar`) before `cargo build` when Go code changes; `just build` does both.
- Tauri 2 requires the `withGlobalTauri` flag for the static UI's `window.__TAURI__`; `ui/` is loaded through `frontendDist`.
- The remote page runs with the same webview profile as the local UI; localStorage is per origin, so loopback origin state survives restarts as long as `local_port` and `app_data_dir` stay the same.
- On Linux, window and menu behavior under Xvfb has no WM: windows sit at 0,0 and dialogs do not tile.
- Sidecar lifetime: the shell passes `--exit-on-stdin-close` and stops the child on `RunEvent::Exit`. macOS has no parent-death signal, and plugin-shell cleanup alone left an orphan `piroam-tsnet` holding port 7832 after a quit, so the next launch failed with "address already in use". Keep both the stdin-EOF watcher and the exit hook.
