# android/tsnet

The Go half of the Android embedded tailnet: one gomobile AAR that runs a tsnet node plus an `httputil.ReverseProxy` on a fixed loopback port, so the WebView keeps a stable origin while all traffic rides the embedded node.

Bind surface (Java class `tsbridge.Tsbridge`): `Start(stateDir, hostname, upstream, port)`, `Stop`, `State`, `LoginURL`, `SetToken`, `ProxyURL`, `SignOut(stateDir)`. `SetToken` is optional; Pi Roam authenticates through its own sign-in token stored in the WebView origin.

## Rebuilding the AAR

The AAR is a build artifact, never committed. `tailscale-patched/` is the pinned vendored tree, also never committed (32 MB). To reconstruct:

1. Extract tailscale `v1.106.4` (`go mod download -x tailscale.com@v1.106.4` shows the zip, or fetch the GitHub tarball) into `tailscale-patched/`.
2. Apply tailscale PR #19455 verbatim: it adds three files under `net/netmon/androidbind/` (kept here at `tailscale-patch/`), a purely additive libc `getifaddrs` wrapper that self-registers via `netmon.RegisterInterfaceGetter` in its `init`. Without it, tsnet on Android cannot enumerate interfaces (untrusted_app netlink permission denied) and DERP/control report no network.
3. `go.mod` already carries `replace tailscale.com => ./tailscale-patched` and the blank import lives in `tsbridge.go`.
4. Build with the omits that keep `logpolicy.LogsDir` from panicking on android (no GOOS case matches, no cache dir, no TMPDIR), and 16 KB page alignment so `libgojni.so` passes the Android 15+ 16 KB compatibility check:
   ```
   export PATH=$PATH:~/.local/share/go/bin
   export ANDROID_HOME=$HOME/Android/Sdk
   export ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/27.2.12479018
   cd android/tsnet
   gomobile bind -tags ts_omit_logtail,ts_omit_netlog \
     -target=android/arm64 -androidapi 32 \
     -ldflags='-extldflags=-Wl,-z,max-page-size=16384' -o ../app/libs/piroamtsnet.aar .
   ```
5. Build the APK from `android/`.

NDK requirement: cgo android build, API 32 (matches the app's minSdk). The stderr trap in `Start` (fd-2 `dup3` into the app's files dir) exists because Android discards Go runtime panics. Read crashes from `adb logcat -b crash` and the trapped `stderr.log`, never the main logcat buffer.
