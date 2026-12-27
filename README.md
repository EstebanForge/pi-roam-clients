# Pi Roam Clients

Desktop, Android and iOS clients for [Pi Roam](https://github.com/earendil-works/pi). Each one opens your Pi Roam server and embeds a Tailscale node (tsnet), so the device needs no Tailscale VPN app and no relay sits in the middle.

Built for my own use first, configurable for anyone. The apps are thin webviews: all UI and logic stay in Pi Roam on the server.

<img width="1512" height="949" alt="Pi Roam client" src="https://github.com/user-attachments/assets/b638b486-9279-4329-a055-7c31d047766e" />

## Why these apps exist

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

These apps avoid that intermediary. They embed a Tailscale node (tsnet) and dial the Pi Roam server over your tailnet, fronted by `tailscale serve`, so traffic travels in a WireGuard tunnel directly between your device and the machine running Pi Roam. Tailscale's coordination and DERP servers may route encrypted packets, but they cannot read them. No Earendil relay is in the path.

## Clients

| Folder | Client | Status |
| --- | --- | --- |
| [`desktop/`](desktop/README.md) | Linux and macOS: Tauri shell with a Go tsnet sidecar | Released |
| [`android/`](android/README.md) | Kotlin WebView shell, tsnet as a gomobile AAR | Released |
| [`ios/`](ios/README.md) | SwiftUI + WKWebView shell, tsnet as a static XCFramework | Builds; not yet verified on a device |

All three read the same settings keys (`server_url`, `use_embedded_tailnet`, `local_port`, `device_name`); see [config.example.json](config.example.json).

## Install

Download the file for your platform from [releases](https://github.com/EstebanForge/pi-roam-clients/releases). A release only carries the clients that changed, so pick the newest one that has your platform.

Releases made before the repositories merged: desktop 0.1.0 is on this releases page; Android 0.1.0 to 0.2.3 is on [pi-roam-mobile](https://github.com/EstebanForge/pi-roam-mobile/releases).

## Versioning

The three clients share one version, kept in [`VERSION`](VERSION), even when a release ships only some of them. Tags have no `v` prefix.

## Development

```sh
just --list
just ci                  # version check plus tests for all three clients
just set-version X.Y.Z   # write one version into every client
```

Each client folder lists its own build requirements.

## Releasing

See [docs/release.md](docs/release.md): [desktop](docs/release-desktop.md), [Android](docs/release-android.md), [iOS](docs/release-ios.md).

## License

MIT ([LICENSE](LICENSE)).
