#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
triple="${TAURI_TARGET_TRIPLE:-$(rustc -vV | sed -n 's/^host: //p')}"
mkdir -p src-tauri/binaries
out="src-tauri/binaries/piroam-tsnet-${triple}"
if [[ -n "${GOOS:-}" ]]; then
  (cd sidecar && CGO_ENABLED=0 GOOS="$GOOS" GOARCH="${GOARCH:-amd64}" go build -trimpath -tags ts_omit_logtail,ts_omit_netlog -o "../$out" .)
else
  (cd sidecar && CGO_ENABLED=0 go build -trimpath -tags ts_omit_logtail,ts_omit_netlog -o "../$out" .)
fi
echo "built $out"
