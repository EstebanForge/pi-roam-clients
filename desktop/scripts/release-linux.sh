#!/usr/bin/env bash
# Builds the Linux host binaries: sidecar + release app with the UI embedded,
# then packs them as a tarball for a release.
# Usage: release-linux.sh [output-dir]
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$REPO_ROOT"

OUT=${1:-$REPO_ROOT/dist/linux}
VERSION=$(grep -oP '(?<="version": ")[^"]+' src-tauri/tauri.conf.json | head -1)
[[ -n $VERSION ]] || { echo "could not read version" >&2; exit 1; }
ARCH=$(uname -m)
case $ARCH in
  x86_64) ARCH=amd64 ;;
  aarch64 | arm64) ARCH=arm64 ;;
esac

echo "==> sidecar for linux/$ARCH"
./scripts/build-sidecar.sh

echo "==> release build for the host"
cargo build --manifest-path src-tauri/Cargo.toml --release --features tauri/custom-protocol

mkdir -p "$OUT"
PKG_DIR="$OUT/PiRoam-$VERSION-linux-$ARCH"
rm -rf "$PKG_DIR"
mkdir -p "$PKG_DIR"
cp src-tauri/target/release/pi-roam-desktop "$PKG_DIR/"
cp src-tauri/target/release/piroam-tsnet "$PKG_DIR/"
cp ../config.example.json ../LICENSE "$PKG_DIR/"
chmod +x "$PKG_DIR/pi-roam-desktop" "$PKG_DIR/piroam-tsnet"

TARBALL="$OUT/PiRoam-$VERSION-linux-$ARCH.tar.gz"
tar -czf "$TARBALL" -C "$OUT" "PiRoam-$VERSION-linux-$ARCH"
rm -rf "$PKG_DIR"

echo "==> done (v$VERSION)"
ls -la "$TARBALL"
sha256sum "$TARBALL"
