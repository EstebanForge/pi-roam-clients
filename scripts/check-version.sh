#!/usr/bin/env bash
# Fails when any client disagrees with the VERSION file.
set -euo pipefail
cd "$(dirname "$0")/.."

v=$(<VERSION)
status=0
check() {
  [[ $2 == "$v" ]] || { echo "$1 has '$2', VERSION says '$v'" >&2; status=1; }
}
plist() { sed -n "/<key>$1<\/key>/{n;s/.*<string>\(.*\)<\/string>.*/\1/p}" ios/Info.plist; }

check tauri.conf.json "$(sed -n 's/^  "version": "\(.*\)".*/\1/p' desktop/src-tauri/tauri.conf.json)"
check Cargo.toml "$(sed -n '/^\[package\]/,/^\[lib\]/ s/^version = "\(.*\)"/\1/p' desktop/src-tauri/Cargo.toml)"
check Cargo.lock "$(sed -n '/^name = "pi-roam-desktop"$/{n;s/^version = "\(.*\)"/\1/p}' desktop/src-tauri/Cargo.lock)"
check build.gradle.kts "$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' android/app/build.gradle.kts)"
check "Info.plist short version" "$(plist CFBundleShortVersionString)"
check "Info.plist build version" "$(plist CFBundleVersion)"

[[ $status -ne 0 ]] || echo "version $v in every client"
exit $status
