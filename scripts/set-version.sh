#!/usr/bin/env bash
# Writes one version into every client. All three share a single semver,
# including a leg that ships nothing in a given release.
# Usage: set-version.sh X.Y.Z   (GNU sed; releases are cut on Linux)
set -euo pipefail
cd "$(dirname "$0")/.."

v=${1:-}
[[ $v =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "usage: $0 X.Y.Z (no v prefix)" >&2; exit 1; }

gradle=android/app/build.gradle.kts
old=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' "$gradle")
if [[ $old != "$v" ]]; then
  # Android refuses an update whose versionCode did not grow.
  code=$(sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' "$gradle")
  sed -i "s/versionCode = $code/versionCode = $((code + 1))/" "$gradle"
fi
sed -i "s/versionName = \".*\"/versionName = \"$v\"/" "$gradle"

printf '%s\n' "$v" >VERSION
sed -i "s/^  \"version\": \".*\"/  \"version\": \"$v\"/" desktop/src-tauri/tauri.conf.json
sed -i "/^\[package\]/,/^\[lib\]/ s/^version = \".*\"/version = \"$v\"/" desktop/src-tauri/Cargo.toml
sed -i "/^name = \"pi-roam-desktop\"$/{n;s/.*/version = \"$v\"/}" desktop/src-tauri/Cargo.lock
for key in CFBundleShortVersionString CFBundleVersion; do
  sed -i "/<key>$key<\/key>/{n;s/<string>.*<\/string>/<string>$v<\/string>/}" ios/Info.plist
done

./scripts/check-version.sh
