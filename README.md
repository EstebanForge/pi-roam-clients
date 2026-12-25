# Pi Roam Desktop

Desktop shell for [Pi Roam](https://github.com/earendil-works/pi) in Tauri. It wraps your Pi Roam server URL and embeds a Tailscale node (tsnet), so the app connects to your Pi over your tailnet without the Tailscale VPN app running on the machine. All traffic stays end to end between you and your Pi; no relay server sits in the middle.

The app is a thin native webview: all UI and logic stay in Pi Roam on the server.

<img width="1512" height="949" alt="image" src="https://github.com/user-attachments/assets/b638b486-9279-4329-a055-7c31d047766e" />

## Why this app exists

The official Pi Roam desktop apps use Radius (Earendil's service) for remote access. Radius is encrypted in transit only, not end to end: TLS terminates at Radius's servers on both sides, and the relay reads, frames and forwards your Pi Roam pages, requests and session content in plaintext inside those TLS connections. Radius also sees model prompts and responses when its inference gateway is used.

That is visible in the source and in Earendil's own policy:

- Radius Privacy Policy, section 2.2 (Radius Roaming): "Roaming Content ... passes through our servers to reach your devices and Guests ... It is encrypted in transit to and from our servers using HTTPS/TLS." [radius.earendil.com/privacy](https://radius.earendil.com/privacy)
- Radius docs (Radius Roaming): [radius.earendil.com/docs](https://radius.earendil.com/docs)
- Pi Roam Radius plugin: [apps/roam/plugins/radius](https://github.com/earendil-works/pi/tree/main/apps/roam/plugins/radius)
  - [remote-link.ts](https://github.com/earendil-works/pi/blob/main/apps/roam/plugins/radius/remote-link.ts): the Pi keeps one outbound WebSocket to Radius's relay and receives all browser traffic through it.
  - [remote-protocol.ts](https://github.com/earendil-works/pi/blob/main/apps/roam/plugins/radius/remote-protocol.ts): relay frames carry request method, path, headers and bodies as plaintext JSON and binary data frames. No application-layer encryption exists in the plugin.
  - [remote-http.ts](https://github.com/earendil-works/pi/blob/main/apps/roam/plugins/radius/remote-http.ts): request and response bodies are forwarded as data frames between the relay and the Pi's loopback server.
  - [remote-mark.ts](https://github.com/earendil-works/pi/blob/main/apps/roam/plugins/radius/remote-mark.ts): the Pi trusts identity headers injected by the relay, which confirms Radius sits in the middle and terminates the connection.
- Sharing through Radius: [apps/roam/docs/radius-sharing.md](https://github.com/earendil-works/pi/blob/main/apps/roam/docs/radius-sharing.md)

This app avoids that intermediary. It embeds a Tailscale node (tsnet) and dials the Pi Roam server over your tailnet, fronted by `tailscale serve`, so traffic travels in a WireGuard tunnel directly between this computer and the machine running Pi Roam. Tailscale's coordination and DERP servers may route encrypted packets, but they cannot read them. No Earendil relay is in the path.

The companion [Pi Roam for Android](https://github.com/EstebanForge/pi-roam-android) app exists for the same privacy reason: a thin webview with an embedded Tailscale node, so the phone also reaches Pi Roam directly over the tailnet with no VPN app and no relay.

## Install

Download the installer or bundle for your platform from [releases](https://github.com/EstebanForge/pi-roam-desktop/releases/latest).

## First run

The setup screen asks for:

| Field | Default | What it does |
| --- | --- | --- |
| Tailscale address | empty | MagicDNS name of the machine running Pi Roam, e.g. `yourbox.your-tailnet.ts.net`, or its full HTTPS URL |
| Port | `48444` | The HTTPS port `tailscale serve` uses for Pi Roam |
| Device name | `pi-roam-<computer name>` | Name this computer gets as a tailnet device |
| Use embedded Tailscale node | on | On: the app joins your tailnet itself. Off: use the machine's Tailscale VPN app and open the address directly |
| Local tunnel port | `7832` | Loopback port the app's webview loads. Change only if another app holds it |

You can also paste a Pi Roam sign-in link instead: it fills in the server address and signs the app in.

## Sign in

Pi Roam keeps its sign-in token in browser storage for the page origin, so a sign-in link opened in a normal browser signs in that browser, not this app.

- Paste a sign-in link in setup, in the signed-out status screen, or under **Pi Roam → Sign in with link…** (`Ctrl/Cmd+Shift+L`). A device link comes from **Your settings → Sign-ins and security → Sign in another device** on an already signed-in device. The owner link is printed by `pi-roam` on the server machine; paste it as is, the app keeps the server address you configured.
- If you enter only the address and port, the app opens Pi Roam's signed-out page; use **Sign in with link…** to finish.

## Embedded tailnet

With **Use embedded Tailscale node** on, the app runs a tsnet node in a bundled helper process plus a loopback reverse proxy. The webview loads `http://127.0.0.1:<local_port>` so the origin stays stable across launches, and the proxy dials the configured server URL through the tailnet.

The first connect shows a Tailscale sign-in link. Approve the new device in your browser; the app connects automatically. After that the node reconnects silently from its stored state. The app registers as a tailnet device named `pi-roam-<computer name>` (or your device name). Revoke it in the Tailscale admin console, or use **Forget tailnet device** in Settings.

## Configure by file

Settings live in a plain JSON file you can edit by hand:

- Linux: `~/.config/xyz.actitud.piroamdesktop/config.json`
- macOS: `~/Library/Application Support/xyz.actitud.piroamdesktop/config.json`
- Windows: `%APPDATA%\xyz.actitud.piroamdesktop\config.json`

See [config.example.json](config.example.json). Changes apply after **Reconnect** or a restart.

## Build

Requirements: Rust (stable), Go 1.27+, and the Tauri Linux prerequisites (`webkit2gtk-4.1`, `gtk3`, `libsoup-3.0`).

```sh
just ci                # sidecar tests, Rust tests, debug build
just build             # builds the sidecar for the host triple, then the app
just build-release     # release binary
just release-linux     # Linux binaries tarball in dist/linux/
just release-macos     # signed, notarized macOS arm64 app in dist/macos/
just release           # ci + release-linux + release-macos
```

Run the app in development:

```sh
just build && ./src-tauri/target/debug/pi-roam-desktop
```

The sidecar binary is a build artifact and stays out of git. `scripts/build-sidecar.sh` builds it with `-tags ts_omit_logtail,ts_omit_netlog` into `src-tauri/binaries/piroam-tsnet-<target-triple>`; Tauri bundles it as an external binary.

macOS arm64 from Linux: `just release-macos` cross-compiles the app and the sidecar, assembles `Pi Roam.app`, signs with the Developer ID key, notarizes, staples, and writes `dist/macos/PiRoam-<version>-macos-arm64.zip`. The app icon comes from `src-tauri/icons/` (generated from `assets/icon-source.png`, the Pi Roam tile with a `#edbb57` outline); the in-app header uses `ui/icon.png`.

## Changelog

See [CHANGELOG.md](CHANGELOG.md).

## License

MIT ([LICENSE](LICENSE)).
