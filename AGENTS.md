# AGENTS.md

Monorepo for the Pi Roam clients: `desktop/` (Tauri + Go sidecar), `android/` (Kotlin + gomobile tsnet), `ios/` (SwiftUI + Go c-archive). Read the client's own notes first: `desktop/AGENTS.md`, `android/README.md`, `ios/README.md`.

## Commands

```sh
just ci                  # check-version, then tests for all three clients
just ci-desktop          # or ci-android, ci-ios
just set-version X.Y.Z
```

## Rules

- One semver for all clients, in `VERSION`. Change it only with `just set-version`; it also raises the Android `versionCode`. A client that ships nothing in a release still takes the number.
- Tags and release titles are `X.Y.Z`, no `v` prefix.
- The three clients keep the same contract: config keys `server_url`, `use_embedded_tailnet`, `local_port` (default 7832), `device_name`; a stable loopback origin, because Pi Roam keeps its sign-in token in localStorage; the same origin jail and link handling. A change to one usually applies to the others.
- The reverse proxy exists three times (`desktop/sidecar`, `android/tsnet`, `ios/tsnet`). Port proxy and security fixes to all three.
- Bundle and application ids differ per client and must not change: a new id loses the installed app's settings.
