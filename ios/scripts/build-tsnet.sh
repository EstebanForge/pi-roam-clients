#!/usr/bin/env bash
# Builds PiRoamTsnet.xcframework on Linux: Go c-archive for ios/arm64 with the
# xtool Darwin SDK, then a hand-assembled static XCFramework (same shape as
# Baluard's Linux iOS leg). No macOS or Xcode needed.
set -euo pipefail

IOS_DIR=$(cd "$(dirname "$0")/.." && pwd)
TSNET_DIR="$IOS_DIR/tsnet"
OUT="$IOS_DIR/Frameworks/PiRoamTsnet.xcframework"
SDK=${IOS_SDK:-$HOME/.config/xtool/darwin.xtoolsdk/Xcode.app/Contents/Developer/Platforms/iPhoneOS.platform/Developer/SDKs/iPhoneOS.sdk}
CLANG=${IOS_CLANG:-$HOME/Apps/swift/usr/bin/clang}
MIN_IOS=${IOS_MIN_VERSION:-17.0}

[[ -d $SDK ]] || { echo "missing iPhoneOS SDK at $SDK" >&2; exit 1; }
[[ -x $CLANG ]] || { echo "missing clang at $CLANG" >&2; exit 1; }

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

cat > "$WORK/clangwrap-ios.sh" <<EOF
#!/bin/sh
exec "$CLANG" -target arm64-apple-ios$MIN_IOS -isysroot "$SDK" "\$@"
EOF
chmod +x "$WORK/clangwrap-ios.sh"

echo "==> go c-archive for ios/arm64"
(
  cd "$TSNET_DIR"
  GOOS=ios GOARCH=arm64 CGO_ENABLED=1 CC="$WORK/clangwrap-ios.sh" \
    go build -buildmode=c-archive -tags ios,ts_omit_logtail,ts_omit_netlog -o "$WORK/libpiroamtsnet.a" ./cmd/lib
)

echo "==> assembling XCFramework"
rm -rf "$OUT"
mkdir -p "$OUT/ios-arm64/Headers"
cp "$WORK/libpiroamtsnet.a" "$OUT/ios-arm64/libpiroamtsnet.a"
cp "$WORK/libpiroamtsnet.h" "$OUT/ios-arm64/Headers/libpiroamtsnet.h"
cat > "$OUT/ios-arm64/Headers/module.modulemap" <<'EOF'
module PiRoamTsnet {
    header "libpiroamtsnet.h"
    export *
}
EOF
cat > "$OUT/Info.plist" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundlePackageType</key>
    <string>XFWK</string>
    <key>XCFrameworkFormatVersion</key>
    <string>1.0</string>
    <key>AvailableLibraries</key>
    <array>
        <dict>
            <key>HeadersPath</key>
            <string>Headers</string>
            <key>LibraryIdentifier</key>
            <string>ios-arm64</string>
            <key>LibraryPath</key>
            <string>libpiroamtsnet.a</string>
            <key>SupportedArchitectures</key>
            <array>
                <string>arm64</string>
            </array>
            <key>SupportedPlatform</key>
            <string>ios</string>
        </dict>
    </array>
</dict>
</plist>
EOF

echo "built $OUT"
ls -la "$OUT/ios-arm64"
