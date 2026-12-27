# Releasing

One version covers the desktop, Android and iOS clients: [desktop](release-desktop.md), [Android](release-android.md), [iOS](release-ios.md). All build locally on the Linux machine.

## Shared rules

- **One semver.** Set it with `just set-version X.Y.Z`; `just check-version` must pass. A client with no changes is not rebuilt, but still carries the number.
- **No `v` prefix** in tags, release titles or URLs.
- **One tag, one release per version**, holding the assets of the clients that changed.
- **Bump commit first:** `chore(release): X.Y.Z`. Tag that commit.
- **Clean tree before tagging**, and `git pull --ff-only` first: README images and docs are sometimes edited on GitHub.
- **Never force-push a release tag.** If a build is wrong, bump the version.
- **Release notes** list the user-visible changes and say which clients the release ships.
- **Assets are build artifacts** and stay out of git.

## Order

1. Pull; confirm a clean tree.
2. Move the CHANGELOG entry out of Unreleased, run `just set-version X.Y.Z`, then `just ci`.
3. Commit `chore(release): X.Y.Z`.
4. Build the clients that changed, following their runbooks.
5. `git tag X.Y.Z && git push && git push origin X.Y.Z`.
6. `gh release create X.Y.Z --title X.Y.Z --notes-file <notes> <assets...>`
7. Verify with `gh release view X.Y.Z --json tagName,isDraft,assets`.

## Lessons

- `git pull --rebase --autostash` keeps uncommitted work from another session unstaged.
- Stage explicit paths for a release commit; never `git add -A`.
- An Android build without `android/keystore.properties` (or `PI_ROAM_SIGNING_PROPS`) is debug-signed, as past releases were.
