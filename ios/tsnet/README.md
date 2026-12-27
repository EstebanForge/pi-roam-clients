# ios/tsnet

The Go half of the iOS embedded tailnet: a C archive that runs a tsnet node plus an `httputil.ReverseProxy` on a fixed loopback port, so the WKWebView keeps a stable origin while all traffic rides the embedded node.

C surface (`cmd/lib`, header `libpiroamtsnet.h`, module `PiRoamTsnet`): `PiRoamStart(stateDir, hostname, upstream, port)`, `PiRoamLastError`, `PiRoamState`, `PiRoamLoginURL`, `PiRoamProxyURL`, `PiRoamStop`, `PiRoamSignOut`, `PiRoamFree`.

## Build the XCFramework

Runs on Linux. Needs Go 1.27+, the Swift toolchain clang in `~/Apps/swift/usr/bin/clang`, and the xtool Darwin SDK.

```sh
ios/scripts/build-tsnet.sh
```

It runs `GOOS=ios GOARCH=arm64 CGO_ENABLED=1 go build -buildmode=c-archive -tags ios ./cmd/lib` with a clang wrapper (`-target arm64-apple-ios17.0 -isysroot <iPhoneOS.sdk>`) and assembles `ios/Frameworks/PiRoamTsnet.xcframework` by hand (static lib, headers, modulemap, Info.plist). The XCFramework is a build artifact and stays out of git. `go test ./...` still runs on the host.
