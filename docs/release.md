# Releasing Pi Roam Mobile

How to build and publish each mobile leg: [Android](release-android.md) and [iOS](release-ios.md). Both build locally on this Linux machine; no remote CI is required.

## Shared rules

- **Tags and releases have no `v` prefix.** Use `0.2.4`, never `v0.2.4`, in git tags, release titles and release URLs. This applies to every new project.
- **One version everywhere.** `versionName` in `android/app/build.gradle.kts` and the release tag must match. Bump `versionCode` by one on every Android release.
- **Bump commit first.** Change the version files and commit as `chore(release): X.Y.Z` (Conventional Commits). Tag that commit, not a later one.
- **Clean tree before tagging.** `git status` must be clean and `git pull --ff-only` must leave nothing behind. This repo also receives direct edits from GitHub (README images, docs); pull before pushing or the push is rejected.
- **Push main and the tag together.** `git push` then `git push origin X.Y.Z`. Never force-push a release tag; if the build is wrong, bump the version instead.
- **Release notes come from the change set.** Write a short notes file with the user-visible changes since the last tag, pass it with `--notes-file`, and keep it out of git.
- **Verify after publishing.** `git ls-remote --tags origin`, `gh release view X.Y.Z --json tagName,isDraft,assets`, and download one asset URL. A release is done when the tag, the release and every asset are visible.
- **Assets are build artifacts.** APK, AAR, XCFramework, `.app` and `ios/xtool/` stay out of git (see `.gitignore`). Rebuild them on every release; never commit them.

## Release order

1. Pull and confirm the tree is clean.
2. Update `CHANGELOG`-style notes and bump versions in the version files; commit `chore(release): X.Y.Z`.
3. Run the Android leg ([release-android.md](release-android.md)).
4. Run the iOS leg ([release-ios.md](release-ios.md)).
5. Tag `X.Y.Z`, push `main` and the tag.
6. Create the GitHub release with all assets: `gh release create X.Y.Z --title 'X.Y.Z' --notes-file <notes> <assets...>`.
7. Verify with `gh release view X.Y.Z`.

## Lessons that cost time

- Old releases were tagged with a leading `v`. They were migrated to plain versions; keep new tags plain.
- `git pull --rebase --autostash` is the safe pull when uncommitted work is in the tree; it keeps those edits unstaged and rebases your commits.
- Stage explicit paths for a release commit. A dirty tree can hold unrelated work from another session; do not sweep it in with `git add -A`.
- An Android release built without `keystore.properties` is debug-signed. That matches past releases; if a real key is added, put `android/keystore.properties` in place (gitignored) or point `PI_ROAM_SIGNING_PROPS` at it before building.
