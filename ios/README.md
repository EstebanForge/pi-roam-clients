# ios

iOS shell for Pi Roam, mirroring `android/`: a SwiftUI app with a WKWebView, plus an embedded tsnet node and loopback reverse proxy built as a static XCFramework (`PiRoamTsnet`) from a Go c-archive. The webview loads `http://127.0.0.1:<local_port>` (default 7832) so the page origin stays stable and Pi Roam's sign-in token in localStorage survives launches.

## What lives here

| Path | What it holds |
| --- | --- |
| `tsnet/` | Go module: tsnet node + `httputil.ReverseProxy`, exported as a C archive (`cmd/lib`: `PiRoamStart/Stop/State/LoginURL/ProxyURL/SignOut`) |
| `Sources/PiRoam/` | Swift app: `Config.swift` (JSON config and URL helpers), `Tunnel.swift` (Go bridge lifecycle and state polling), `WebView.swift` (WKWebView, origin jail, link handling), `LinkGuard.swift` (injected click/window.open guard), `ContentView.swift` (setup, status, settings) |
| `Package.swift`, `xtool.yml`, `Info.plist` | xtool Swift package layout, bundle id `xyz.actitud.piroammobile` |
| `Sources/PiRoam/Assets.xcassets` | App icon set (classic iPhone/iPad/marketing sizes, no alpha), the in-app `BrandMark` image, and the `AccentColor` tint; compiled by the toolkit actool |
| `actool` | Asset-catalog dispatcher for SwiftBuild (answers the tag query, runs the Linux iOS toolkit actool) |
| `scripts/build-tsnet.sh` | Builds `Frameworks/PiRoamTsnet.xcframework` on Linux (Go c-archive for ios/arm64 plus hand-assembled static XCFramework) |
| `scripts/build-app.sh` | Builds the app with xtool, then compiles the app icon into `Assets.car` and `Info.plist` |

## Build (Linux)

No Mac needed. Uses the Linux iOS toolchain already on this machine: Swift 6.4 in `~/Apps/swift`, xtool 2.0.0-beta with the Darwin SDK in `~/.config/xtool/darwin.xtoolsdk`, and Go 1.27.

```sh
ios/scripts/build-tsnet.sh
ios/scripts/build-app.sh            # xtool build + app icon compile
```

Output: `ios/xtool/PiRoam.app` (arm64 device build). `ios/Frameworks/PiRoamTsnet.xcframework` is a build artifact and stays out of git.

How the XCFramework is built: `GOOS=ios GOARCH=arm64 go build -buildmode=c-archive -tags ios` with a clang wrapper pointing at the xtool Darwin SDK (`-target arm64-apple-ios17.0 -isysroot ...`), then a static `ios-arm64` XCFramework with a modulemap is assembled by hand, the same shape as Baluard's Linux iOS leg. `-tags ios` selects Tailscale's iOS netmon path.

## Behaviour

- **Config**: same keys as Android and desktop (`server_url`, `use_embedded_tailnet`, `local_port`, `device_name`), stored in Application Support under `PiRoam/config.json`.
- **Sign-in**: paste a Pi Roam sign-in link in setup, the status screen or settings. A loopback owner link keeps the configured server; other links adopt the link's origin.
- **Links**: `LinkGuard.swift` turns `target=_blank` anchors and concrete `window.open` calls into navigations the Swift guard handles: server-origin links rewrite to loopback, other http(s) origins open in Safari, `mailto:` goes through the `openExternal` message handler.
- **Background**: iOS suspends apps. The tunnel and live streams stop while the app is in the background and reconnect on return. There is no foreground service equivalent; this is a platform limit, not a bug.
- **Signing**: install to a device with a development profile (`xtool` or Xcode). Free Apple IDs expire after 7 days; TestFlight and App Store need a paid Developer Program membership.
