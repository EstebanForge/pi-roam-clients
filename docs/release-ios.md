# Release: iOS

Builds `PiRoam.app` (arm64, bundle `xyz.actitud.piroammobile`) on Linux with xtool. No Mac is needed for the build. Signing and device install are separate steps.

## Requirements (machine state on this Linux box)

| Tool | Location | Notes |
| --- | --- | --- |
| Swift toolchain | `~/Apps/swift/bin` and `~/Apps/swift/usr/bin` | swift.org 6.4; also provides `clang`, `llvm-ar` |
| xtool | `~/.local/bin/xtool` (AppImage wrapper at `~/Apps/xtool`) | 2.0.0-beta.2 or newer; the wrapper exports `LD_LIBRARY_PATH` |
| Darwin SDK | `~/.config/xtool/darwin.xtoolsdk` | ~3.4 GB. Built on a Mac with `xtool sdk build /Applications/Xcode.app <out> --arch x86_64`, then `xtool sdk install` here. Contains `Xcode.app/.../iPhoneOS.sdk` |
| Go | 1.27+ | builds the tsnet c-archive |
| sweetpad actool | `~/Apps/sweetpad-src/bin-sweetpad` | only needed if an asset catalog is added: symlink it as `actool`/`ibtool` inside `ios/` |

If the Darwin SDK is missing, `xtool dev build` fails before compiling anything. There is no fallback to gomobile: `gomobile bind -target=ios` refuses non-Mac hosts, which is why the iOS bridge is a plain Go c-archive.

## Steps

1. Bump the version if the project pins one (today the app version comes from `xtool.yml`/xtool defaults; keep it matching `X.Y.Z`). Commit as `chore(release): X.Y.Z`.
2. Build the tsnet XCFramework:

   ```sh
   ios/scripts/build-tsnet.sh
   ```

   It runs `GOOS=ios GOARCH=arm64 CGO_ENABLED=1 go build -buildmode=c-archive -tags ios ./cmd/lib` with a clang wrapper `-target arm64-apple-ios17.0 -isysroot <iPhoneOS.sdk>`, then hand-assembles `ios/Frameworks/PiRoamTsnet.xcframework` (static `libpiroamtsnet.a`, headers, `module.modulemap`, `Info.plist` with `CFBundlePackageType=XFWK`). This is the same shape as Baluard's Linux iOS leg.
3. Build the app:

   ```sh
   ios/scripts/build-app.sh
   ```

   This runs `xtool dev build --configuration release` and then the toolkit's `tools/compile-app-icon.sh` with `ACTOOL=ios/actool` to compile `Sources/PiRoam/Assets.xcassets` into `Assets.car` and add `CFBundleIcons` to `Info.plist`. Running bare `xtool dev build` leaves the app without an icon; xtool has no asset catalog support.

   Output: `ios/xtool/PiRoam.app` (arm64, about 20 MB). `ios/.bsp/`, `ios/.build/`, `ios/xtool/` and `ios/Frameworks/` are gitignored.
4. Check the bundle before shipping:

   ```sh
   python3 - <<'PY'
   import plistlib
   d = plistlib.load(open('ios/xtool/PiRoam.app/Info.plist','rb'))
   print(d['CFBundleIdentifier'], d.get('CFBundleShortVersionString'), d.get('NSAppTransportSecurity'))
   PY
   ```

   Expect `xyz.actitud.piroammobile`, the version, and `{'NSAllowsLocalNetworking': True}`.
5. Tag and push: `git tag X.Y.Z && git push && git push origin X.Y.Z`.
6. Package and publish. Ship a zip of the app (the build is unsigned or dev-signed; see below):

   ```sh
   cd ios/xtool && zip -q -rX /tmp/PiRoam-X.Y.Z-ios-arm64.zip PiRoam.app
   gh release create X.Y.Z --title 'X.Y.Z' --notes-file /tmp/piroam-notes.md /tmp/PiRoam-X.Y.Z-ios-arm64.zip
   ```

7. Verify: `gh release view X.Y.Z --json tagName,isDraft,assets`.

## Signing and device install

- **Unsigned build**: `xtool dev build` produces a signed-with-adhoc bundle for local inspection; it does not install on a device as is.
- **Device build**: `xtool dev build --configuration release --ipa --sign` mints an `IOS_APP_DEVELOPMENT` profile through `xtool auth` (Apple ID or ASC API key). xtool rewrites the bundle ID to `XTL-<issuer>.xyz.actitud.piroammobile` and sets `get-task-allow=true`. Free Apple IDs expire after 7 days.
- **Distribution**: TestFlight and the App Store need a paid Apple Developer Program membership and an App Store Connect API key. Sign, package an `.ipa`, upload with `asc` from the Linux iOS toolkit (`~/Dev/Contrib/linux-ios-toolkit/tools/asc.py`, venv `~/.venvs/ios-ship`). No distribution pipeline is wired in this repo yet.

## Lessons

- **gomobile is not used for iOS.** It only targets Apple platforms from a Mac with Xcode. The bridge is a Go c-archive built with the xtool SDK clang wrapper and hand-assembled into a static XCFramework.
- **`-tags ios` matters.** It selects Tailscale's iOS netmon path; without it the tsnet build picks darwin code that does not belong in an iOS app.
- **`xtool.yml` product must match `Package.swift`.** The library product is `PiRoam`; `product: Pi Roam` fails with "Could not find library product".
- **WKWebView navigation delegate must be the async form.** `webView(_:decidePolicyFor:) async -> WKNavigationActionPolicy` is called; the completion-handler variant only "nearly matches" the SDK requirement, warns, and never runs. The origin jail and external-link handling depend on it. JS dialog delegates (`runJavaScriptAlertPanelWithMessage` and friends) take `@MainActor` completion handlers (`WK_SWIFT_UI_ACTOR` in the SDK header); without it they only "nearly match" too.
- **Config keys match Android (`snake_case`).** `server_url`, `use_embedded_tailnet`, `local_port`, `device_name`, decoded with `decodeIfPresent` so a missing key keeps its default instead of resetting the whole config.
- **The allowed origin depends on the mode.** Embedded mode allows only the loopback origin and rewrites server-origin links to it; direct mode allows the server origin. Allow only one at a time, and never open external links for subframes.
- **The C header uses `char*`, not `const char*`.** Swift passes `UnsafeMutablePointer(mutating:)` from `withCString`, and every returned C string is freed with `PiRoamFree`.
- **CGO cross-compiling needs the SDK target flag.** The clang wrapper must pass `-target arm64-apple-ios17.0 -isysroot <iPhoneOS.sdk>`; `-arch arm64 -miphoneos-version-min` fails on the Linux clang target.
- **Static Go archive is large** (about 54 MB); the linked app is about 20 MB. Both are build artifacts.
- **iOS suspends apps in the background.** The tunnel and live streams stop off screen and reconnect on return; there is no foreground service equivalent.
- **`ulimit -n 65536`** avoids SwiftPM file-descriptor failures on this box.
- **App icon: classic size set, not the single-size format.** The Linux actool produced blank white icons from a single `universal` 1024 entry. The full iPhone/iPad/ios-marketing `Contents.json` (like Baluard's) compiles correctly. xtool itself never compiles asset catalogs: `scripts/build-app.sh` runs `tools/compile-app-icon.sh` from the toolkit after the build, with `ACTOOL=ios/actool`.
- **The `actool` dispatcher is required.** SwiftBuild queries `--print-asset-tag-combinations`, which the Linux actool does not answer; `ios/actool` prints an empty plist for that query and forwards everything else to the toolkit actool.
- **Downloads and popups**: `WKDownloadDelegate` handles `blob:`/`data:`/attachment downloads into `Documents/PiRoamDownloads`; `WKDownloadDelegate` callbacks take `@MainActor` completion handlers too. `about:blank` `window.open` returns a placeholder object whose `location.href` routes through the guard, which keeps Pi Roam's browser sign-in tab working in a single webview.
- **Runtime is not verified by the build.** A clean `xtool dev build` proves compile and link only. Running on a device needs the signing step above.
