# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased] - 0.3.0

### Added

- Android: the webview exposes a `PiRoamApp` notifications bridge (`notifyCapable`, `notifyPermission`, `requestNotifyPermission`, `notify`, `tidy`, `notifyOff`) to Pi Roam's origin and main frame only, through `WebViewCompat.addWebMessageListener` and a document-start script, so the Notify plugin can show and tidy native notifications while the app's tunnel service keeps it alive. Adds the `POST_NOTIFICATIONS` permission (asked on Android 13+), a notification channel, and tap-to-open navigation to the note's path (restricted to `/`, `/at/` and `/-/`, read once). Back at the root now puts the app away instead of finishing it, and the old webview is destroyed when replaced and in `onDestroy`.
- Android: the tunnel service handles Android 15's `dataSync` timeout (`onTimeout`).

### Changed

- The desktop, Android and iOS clients now live in one repository, `pi-roam-clients`, and share one version. 0.3.0 is the first shared number: it is above desktop 0.1.0 and Android 0.2.3.
- Android and iOS app icons now carry the desktop icon's `#edbb57` golden border around the dark tile.
- Desktop and iOS status screen: the tunnel handshake states (`NoState`, `Stopped`) now show "Connecting to your tailnet…" with a spinner instead of "Not connected", and `NotStarted` reads "Tunnel not started". On desktop the connecting text names the target host, the sign-in link form is collapsed behind a disclosure, and Retry appears on errors or after 15 seconds; the iOS Stop button stays available for the whole handshake. Android's tunnel screen now shows a title and detail ("Connecting to your tailnet…" naming the target host), a Settings button, a reopen button for the Tailscale sign-in page while approval is pending, a hint after 15 seconds, and a plain-words timeout message instead of the raw backend state.

Android releases 0.1.0 to 0.2.3 predate this changelog; their notes are on the [releases page](https://github.com/EstebanForge/pi-roam-clients/releases).

## [0.1.0] - 2026-12-24 (desktop)

### Added

- Tauri desktop shell for Pi Roam: a native webview that opens a Pi Roam server, with a setup screen, tunnel status screen and settings window.
- Embedded Tailscale node: a bundled Go helper runs tsnet plus a loopback reverse proxy, so the desktop reaches the Pi over the tailnet without the Tailscale VPN app.
- Direct mode: option to use the machine's Tailscale VPN and load the server URL without the embedded node.
- Sign-in link support: paste a Pi Roam owner, device or invite link in setup, the status screen or the Settings window (also Pi Roam > Sign in with link).
- Native menu (Settings, Sign in with link, Reload, Quit), single-instance behavior, and external links opened in the system browser (including `mailto:`).
- App icon with a `#edbb57` outline for contrast on dark docks and wallpapers.
- Local build and release recipes with `just`: sidecar and Rust tests, Linux binaries, and macOS arm64 bundle cross-built on Linux, signed with the Developer ID key, notarized and stapled.

### Fixed

- The tunnel helper now exits when the app quits, so the proxy port is released and the next launch does not fail with "address already in use".
- Links in the wrapped page (`target="_blank"` anchors and `window.open`) now open in the system browser instead of being ignored by WebKit.
