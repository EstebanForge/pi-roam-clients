#!/usr/bin/env bash
# Assembles Pi Roam.app from a macOS-cross-compiled binary and the darwin sidecar.
# Usage: bundle-app.sh <binary> <sidecar> [output-dir]
set -euo pipefail

BIN=${1:-}
SIDECAR=${2:-}
OUT=${3:-}
if [[ -z $BIN || -z $SIDECAR || ! -e $BIN || ! -e $SIDECAR ]]; then
  echo "usage: $0 <binary> <sidecar> [output-dir]" >&2
  exit 1
fi
BIN=$(readlink -f "$BIN")
SIDECAR=$(readlink -f "$SIDECAR")

REPO_ROOT=$(cd "$(dirname "$0")/../.." && pwd)
APP_NAME="Pi Roam"
EXEC_NAME="pi-roam-desktop"
VERSION=$(grep -oP '(?<="version": ")[^"]+' "$REPO_ROOT/src-tauri/tauri.conf.json" | head -1)
OUT=${OUT:-$REPO_ROOT/dist/macos}
APP_DIR="$OUT/$APP_NAME.app"
CONTENTS="$APP_DIR/Contents"
ICON_SRC="$REPO_ROOT/src-tauri/icons/icon.icns"

[[ -e $ICON_SRC ]] || { echo "missing $ICON_SRC" >&2; exit 1; }

rm -rf "$APP_DIR"
mkdir -p "$CONTENTS/MacOS" "$CONTENTS/Resources"

cat > "$CONTENTS/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleName</key>
    <string>$APP_NAME</string>
    <key>CFBundleDisplayName</key>
    <string>$APP_NAME</string>
    <key>CFBundleIdentifier</key>
    <string>xyz.actitud.piroamdesktop</string>
    <key>CFBundleExecutable</key>
    <string>$EXEC_NAME</string>
    <key>CFBundleIconFile</key>
    <string>icon</string>
    <key>CFBundlePackageType</key>
    <string>APPL</string>
    <key>CFBundleInfoDictionaryVersion</key>
    <string>6.0</string>
    <key>CFBundleShortVersionString</key>
    <string>$VERSION</string>
    <key>CFBundleVersion</key>
    <string>$VERSION</string>
    <key>LSMinimumSystemVersion</key>
    <string>11.0</string>
    <key>LSApplicationCategoryType</key>
    <string>public.app-category.developer-tools</string>
    <key>NSHighResolutionCapable</key>
    <true/>
    <key>NSAppTransportSecurity</key>
    <dict>
        <key>NSAllowsLocalNetworking</key>
        <true/>
    </dict>
</dict>
</plist>
PLIST

cp "$BIN" "$CONTENTS/MacOS/$EXEC_NAME"
cp "$SIDECAR" "$CONTENTS/MacOS/piroam-tsnet"
chmod +x "$CONTENTS/MacOS/$EXEC_NAME" "$CONTENTS/MacOS/piroam-tsnet"
cp "$ICON_SRC" "$CONTENTS/Resources/icon.icns"

echo "assembled $APP_DIR (v$VERSION)"
file "$CONTENTS/MacOS/$EXEC_NAME" "$CONTENTS/MacOS/piroam-tsnet"
