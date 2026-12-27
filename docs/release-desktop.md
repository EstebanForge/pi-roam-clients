# Release: desktop

Follow [release.md](release.md) for version, tag and publish. Build from the repo root:

```sh
just release-desktop-linux   # desktop/dist/linux/PiRoam-X.Y.Z-linux-<arch>.tar.gz
just release-desktop-macos   # desktop/dist/macos/PiRoam-X.Y.Z-macos-arm64.{zip,tar.gz}
```

The macOS build signs and notarizes; its requirements are in [desktop/AGENTS.md](../desktop/AGENTS.md).
