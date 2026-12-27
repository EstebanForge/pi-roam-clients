#!/usr/bin/env bash
# Builds PiRoam.app on Linux: xtool build, then the app icon (xtool has no
# asset catalog support; the Linux iOS toolkit actool compiles it into
# Assets.car and Info.plist, as Xcode's app target does).
set -euo pipefail

IOS_DIR=$(cd "$(dirname "$0")/.." && pwd)
cd "$IOS_DIR"

TOOLKIT=${LINUX_IOS_TOOLKIT:-$HOME/Dev/Contrib/linux-ios-toolkit}
export PATH="$HOME/Apps/swift/bin:$HOME/Apps/swift/usr/bin:$PATH"
ulimit -n 65536 2>/dev/null || true

CONFIG=${1:-release}
xtool dev build --configuration "$CONFIG"

APP="xtool/PiRoam.app"
ICON_SCRIPT="$TOOLKIT/tools/compile-app-icon.sh"
if [[ -x "$ICON_SCRIPT" ]]; then
  ACTOOL="$IOS_DIR/actool" PY=python3 "$ICON_SCRIPT" "$APP"
else
  echo "warning: $ICON_SCRIPT not found; app icon skipped" >&2
fi

echo "built $IOS_DIR/$APP"
