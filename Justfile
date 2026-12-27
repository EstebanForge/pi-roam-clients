default:
    @just --list

# Set the shared version in every client (X.Y.Z, no v prefix)
set-version version:
    ./scripts/set-version.sh {{version}}

# Fail if any client disagrees with VERSION
check-version:
    ./scripts/check-version.sh

# Desktop: Go sidecar tests, Rust tests, debug build
ci-desktop:
    cd desktop && just ci

# Android: unit tests (needs the tsnet AAR, see android/tsnet/README.md)
ci-android:
    cd android && ./gradlew :app:testDebugUnitTest

# iOS: Go bridge tests (the app build needs the Darwin SDK: just build-ios)
ci-ios:
    cd ios/tsnet && go vet ./... && go test ./...

# Full local gate for all three clients
ci: check-version ci-desktop ci-android ci-ios

build-android:
    cd android && ./gradlew assembleRelease

build-ios:
    ios/scripts/build-tsnet.sh
    ios/scripts/build-app.sh

release-desktop-linux:
    cd desktop && just release-linux

release-desktop-macos:
    cd desktop && just release-macos
