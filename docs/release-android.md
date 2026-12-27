# Release: Android

Builds the signed APK locally and publishes it as a GitHub release asset named `app-release.apk`.

## Requirements

- JDK 17 and Android SDK 35 (`android/local.properties` points at the SDK, gitignored).
- The tsnet AAR at `android/app/libs/piroamtsnet.aar`. It is a build artifact and gitignored. Rebuild it with `android/tsnet/README.md` when the Go bridge or the pinned Tailscale tree changes: it needs the NDK, `gomobile`, and the patched Tailscale tree (`android/tsnet/tailscale-patched/`). A clean checkout has no AAR until it is rebuilt.
- Optional signing: `android/keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) or `PI_ROAM_SIGNING_PROPS` pointing at it. Without one, `assembleRelease` falls back to the debug key, which is how previous releases were signed.

## Steps

1. Bump `versionCode` and `versionName` in `android/app/build.gradle.kts`. Commit as `chore(release): X.Y.Z`.
2. Run the unit tests and build the release APK:

   ```sh
   cd android
   ./gradlew :app:testDebugUnitTest --offline
   ./gradlew assembleRelease --offline
   ```

   Output: `android/app/build/outputs/apk/release/app-release.apk`. Drop `--offline` if the Gradle cache is cold and dependencies must download.
3. Check the APK version before publishing:

   ```sh
   $ANDROID_HOME/build-tools/<version>/aapt2 dump badging android/app/build/outputs/apk/release/app-release.apk | head -2
   ```

   `versionName` must be `X.Y.Z` and `versionCode` the new number.
4. Tag and push: `git tag X.Y.Z && git push && git push origin X.Y.Z`.
5. Publish:

   ```sh
   gh release create X.Y.Z --title 'X.Y.Z' --notes-file /tmp/piroam-notes.md \
     android/app/build/outputs/apk/release/app-release.apk
   ```

6. Verify: `gh release view X.Y.Z --json tagName,isDraft,assets --jq '{tag:.tagName,draft:.isDraft,assets:[.assets[].name]}'` lists `app-release.apk`.

## Lessons

- The AAR is not in git. A release on a fresh clone fails until `android/tsnet/README.md` is followed and `piroamtsnet.aar` exists in `android/app/libs/`.
- Gradle writes `android/app/build/` and `android/.gradle/`; both are gitignored. `local.properties` is machine-local and gitignored too.
- The Android build is independent of the iOS toolchain; no Mac or xtool is involved.
- The release workflow `.github/workflows/android.yml` is `workflow_dispatch` only. Local builds are the default path; CI is a fallback that rebuilds the AAR itself.
- Releases before `0.2.3` used `v`-prefixed tags; they were migrated. Keep new tags and titles plain (`0.2.3`).
