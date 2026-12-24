#!/usr/bin/env bash
# Builds the macOS arm64 app on Linux: cross-compiles the Rust binary and the
# Go sidecar, assembles Pi Roam.app, signs, notarizes, staples, and zips.
# Usage: release-macos.sh [output-dir]
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$REPO_ROOT"
# Homebrew's rust shadows rustup's rustc (no darwin std); prefer rustup.
PATH="$HOME/.cargo/bin:$PATH"
export PATH

OUT=${1:-$REPO_ROOT/dist/macos}
SDK=${SDKROOT_OVERRIDE:-$HOME/.local/opt/macos-sdk/MacOSX.sdk}
KEYS_DIR=${RELEASE_SIGN_KEYS:-$HOME/Dev/Sign-Keys-Certs/xyz-actitud}
P12=${P12_FILE:-$KEYS_DIR/developer-id-application.p12}
P12_PASS=${P12_PASSWORD_FILE:-$KEYS_DIR/p12-password}
API_KEY=$KEYS_DIR/asc-api-key.json
ENTITLEMENTS="$REPO_ROOT/scripts/macos-cross/entitlements.plist"
TARGET=aarch64-apple-darwin

for cmd in cargo rustc clang llvm-ar rcodesign go zip; do
  command -v "$cmd" >/dev/null || { echo "missing command: $cmd" >&2; exit 1; }
done
command -v ld64.lld >/dev/null || { echo "missing command: ld64.lld" >&2; exit 1; }
for file in "$SDK/System" "$P12" "$P12_PASS" "$API_KEY" "$ENTITLEMENTS" \
  "$REPO_ROOT/src-tauri/icons/icon.icns" "$REPO_ROOT/scripts/macos-cross/bundle-app.sh"; do
  [[ -e $file ]] || { echo "missing: $file" >&2; exit 1; }
done

VERSION=$(grep -oP '(?<="version": ")[^"]+' src-tauri/tauri.conf.json | head -1)
[[ -n $VERSION ]] || { echo "could not read version" >&2; exit 1; }

mkdir -p "$OUT"
LINKER="$OUT/apple-link.sh"
cat > "$LINKER" <<EOF
#!/usr/bin/env bash
exec $(command -v clang) -target arm64-apple-macos11 \\
  -isysroot "$SDK" \\
  -fuse-ld=$(command -v ld64.lld) -Wl,-platform_version,macos,11.0,27.0 "\$@"
EOF
chmod +x "$LINKER"

echo "==> sidecar for darwin/arm64"
GOOS=darwin GOARCH=arm64 CGO_ENABLED=0 TAURI_TARGET_TRIPLE=$TARGET ./scripts/build-sidecar.sh

echo "==> cross-compiling the app for $TARGET"
(
  cd src-tauri
  SDKROOT="$SDK" \
    CC_aarch64_apple_darwin="$(command -v clang)" \
    AR_aarch64_apple_darwin="$(command -v llvm-ar)" \
    CFLAGS_aarch64_apple_darwin="-isysroot $SDK -mcpu=apple-a14" \
    RUSTFLAGS="-C linker=$LINKER" \
    cargo build --release --target "$TARGET" --features tauri/custom-protocol
)

echo "==> bundling"
SIDECAR="src-tauri/binaries/piroam-tsnet-$TARGET"
bash scripts/macos-cross/bundle-app.sh \
  "src-tauri/target/$TARGET/release/pi-roam-desktop" "$SIDECAR" "$OUT"
APP="$OUT/Pi Roam.app"

echo "==> signing"
signed=0
for attempt in 1 2 3 4 5; do
  if rcodesign sign --for-notarization --code-signature-flags runtime \
    --entitlements-xml-file "$ENTITLEMENTS" \
    --p12-file "$P12" --p12-password-file "$P12_PASS" "$APP" >/dev/null 2>&1; then
    signed=1
    break
  fi
  echo "rcodesign sign attempt ${attempt}/5 failed (tsa/network flake); retrying" >&2
  sleep 5
done
[[ $signed -eq 1 ]] || { echo "signing failed for $APP" >&2; exit 1; }
rcodesign verify "$APP/Contents/MacOS/pi-roam-desktop"

echo "==> notarizing"
ZIP="$OUT/PiRoam-$VERSION-macos-arm64.zip"
(cd "$OUT" && zip -q -rX "$ZIP" "Pi Roam.app")
submitted=0
for attempt in 1 2 3 4 5; do
  if submit_out="$(rcodesign notary-submit --api-key-file "$API_KEY" "$ZIP" 2>&1)"; then
    submitted=1
    break
  fi
  echo "notary submit attempt ${attempt}/5 failed (network flake); retrying" >&2
  sleep 8
done
if [[ $submitted -ne 1 ]]; then
  echo "${submit_out:-}" >&2
  echo "notary submit failed" >&2
  exit 1
fi
submission_id="$(grep -oE '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}' <<<"$submit_out" | head -1)"
[[ -n $submission_id ]] || { echo "${submit_out:-}" >&2; echo "could not read submission id" >&2; exit 1; }
echo "submission id: $submission_id"

wait_ok=0
for attempt in $(seq 1 20); do
  if rcodesign notary-wait --api-key-file "$API_KEY" --max-wait-seconds 60 "$submission_id" >/dev/null 2>&1; then
    wait_ok=1
    break
  fi
  sleep 10
done
if [[ $wait_ok -ne 1 ]]; then
  echo "notary polling kept failing; resume with:"
  echo "  rcodesign notary-wait --api-key-file $API_KEY $submission_id"
  exit 1
fi
final_state="$(rcodesign notary-list --api-key-file "$API_KEY" 2>/dev/null | grep "$submission_id" | awk '{print $NF}' || true)"
if [[ -z "$final_state" ]]; then
  final_state="$(rcodesign notary-log --api-key-file "$API_KEY" "$submission_id" 2>/dev/null | grep -o '"status": *"[^"]*"' | head -1 | sed 's/.*"status": *"\([^"]*\)".*/\1/' || true)"
fi
if [[ "${final_state,,}" != "accepted" ]]; then
  rcodesign notary-log --api-key-file "$API_KEY" "$submission_id" 2>&1 | tail -40 >&2 || true
  echo "notarization verdict: ${final_state:-unknown}" >&2
  exit 1
fi
echo "notarization accepted: $submission_id"

stapled=0
for attempt in 1 2 3 4 5; do
  if rcodesign staple "$APP" >/dev/null 2>&1; then
    stapled=1
    break
  fi
  echo "rcodesign staple attempt ${attempt}/5 failed (ticket-delivery flake); retrying" >&2
  sleep 10
done
[[ $stapled -eq 1 ]] || { echo "stapling failed for $APP" >&2; exit 1; }
rm -f "$ZIP"

TARBALL="$OUT/PiRoam-$VERSION-macos-arm64.tar.gz"
tar -czf "$TARBALL" -C "$OUT" "Pi Roam.app"
(cd "$OUT" && zip -q -rX "$ZIP" "Pi Roam.app")

echo "==> done (v$VERSION)"
ls -la "$ZIP" "$TARBALL"
sha256sum "$ZIP" "$TARBALL"
