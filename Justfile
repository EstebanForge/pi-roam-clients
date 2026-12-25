default:
    @just --list

# Build the embedded tailnet sidecar for the host triple
sidecar:
    ./scripts/build-sidecar.sh

# Run the Go sidecar tests
test-sidecar:
    cd sidecar && go vet ./... && go test ./...

# Run the Rust tests
test-rust:
    cargo test --manifest-path src-tauri/Cargo.toml

# Build the app in debug mode (sidecar first)
build: sidecar
    cargo build --manifest-path src-tauri/Cargo.toml

# Build a release binary
build-release: sidecar
    cargo build --manifest-path src-tauri/Cargo.toml --release

# Full local CI gate
ci: test-sidecar test-rust build

# Build Linux binaries (sidecar + release app) into a release tarball
release-linux:
    ./scripts/release-linux.sh

# Build, sign, notarize and staple the macOS arm64 app on Linux
release-macos:
    ./scripts/macos-cross/release-macos.sh

# Full local release: CI gate, Linux binaries, notarized macOS app
release: ci release-linux release-macos
