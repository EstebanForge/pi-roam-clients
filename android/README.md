# android

Android app: a Kotlin WebView shell with an embedded tsnet node, built as a gomobile AAR (`tsnet/`).

## Install

Grab the signed APK from [releases](https://github.com/EstebanForge/pi-roam-clients/releases) and sideload it. [Obtainium](https://obtainium.imranr.dev/) works well for updates.

First launch asks for the server address, the same HTTPS URL that `tailscale serve` fronts, for example `https://yourbox.your-tailnet.ts.net:48444`.

## Configure

The app keeps its settings in a plain JSON file:

`Android/data/xyz.actitud.piroamshell/files/config.json`

Edit it with any file manager or text editor, or use the in-app Settings screen (long press the launcher icon, the tunnel notification, or the Sign in bar). The app writes a self-describing template on first launch. See [config.example.json](../config.example.json).

| Key | Default | What it does |
| --- | --- | --- |
| `server_url` | empty | Pi Roam HTTPS URL, for example `https://yourbox.your-tailnet.ts.net:48444` |
| `use_embedded_tailnet` | `true` | `true`: the app joins your tailnet as its own device, no Tailscale VPN app needed. `false`: use the phone's Tailscale VPN and load `server_url` directly |
| `local_port` | `7832` | Loopback port for the embedded tunnel. Change it only if another app holds it |
| `device_name` | empty | Tailscale device name. Empty uses `pi-roam-<phone model>` |

Edits apply when you reopen the app.

## Sign in

Pi Roam keeps its sign-in token in browser storage for the page origin, so a sign-in link opened in Chrome signs in Chrome, not this app.

Sign in one of these ways:

1. Tap the sign-in link on the phone. The app registers for `/_pi-roam/sign-in/` and `/_pi-roam/invite/` links and opens them inside itself. It also sets `server_url` from the link's host.
2. On the "Signed out" page, tap **Sign in** and paste the link. The app reads the link from the clipboard when it looks like one.

The owner link comes from `pi-roam` on the machine that runs the server. A device link comes from **Your settings** then **Sign-ins and security** then **Sign in another device** on an already signed-in device.

## Embedded tailnet

With `use_embedded_tailnet` on, the app runs a tsnet node inside the process and a loopback reverse proxy. The WebView loads `http://127.0.0.1:<local_port>` so the origin stays stable across launches, and the proxy dials `server_url` through the tailnet.

First connect opens a browser once to approve the device on your tailnet. After that the node reconnects silently. A foreground service keeps the tunnel alive while the app is in the background.

The app registers as a new tailnet device named `pi-roam-<model>` (or `device_name`). Revoke it in the Tailscale admin console, or use **Forget tailnet device** in Settings.

## Notifications

Pi Roam's Notify plugin shows notifications through the app's `PiRoamApp` bridge (`notifyCapable`, `notifyPermission`, `requestNotifyPermission`, `notify`, `tidy`, `notifyOff`). The bridge is injected only for the configured origin's main frame, through `WebViewCompat.addWebMessageListener` and a document-start script, so agent-written HTML in sandboxed iframes cannot reach it. A press opens the path the note names (`/`, `/at/` or `/-/`). Android 13+ asks for the `POST_NOTIFICATIONS` permission when the plugin turns notifications on.

Limits: notifications arrive only while the app's process and webview are alive. The embedded tunnel's foreground service keeps them so while backgrounded (Back at the root puts the app away rather than finishing it), but Android 15 caps `dataSync` foreground services at about 6 hours a day (the service is started again when the app comes back to the foreground while the tunnel runs), `use_embedded_tailnet` off has no foreground service, and swiping the app from Recents stops them until it is opened again.

## Build

Requirements: JDK 17, Android SDK 35, and the AAR at `android/app/libs/piroamtsnet.aar`.

```sh
cd android
./gradlew assembleDebug      # or assembleRelease
```

Without a signing keystore the release build falls back to the debug key. For a real release key, create `android/keystore.properties` with `storeFile`, `storePassword`, `keyAlias` and `keyPassword`, or point `PI_ROAM_SIGNING_PROPS` at the file.

Run unit tests:

```sh
cd android && ./gradlew testDebugUnitTest
```

### Rebuilding the tsnet AAR

The AAR is a build artifact and stays out of git. The Go module lives in `tsnet/` and uses a pinned, patched tailscale tree. Follow [android/tsnet/README.md](tsnet/README.md) to reconstruct the vendored tree and run `gomobile bind`.

