# Changelog

User-facing release notes for the latest CR-ROAR version (Remote Orbbec Android Relay, a fork of CR-BYOB originally
created by NickLD). This file is the single source for release notes: the app shows only the latest release in
"What's new" and the repository release body is cut from it.

Format: keep only the latest dated `## [X.Y.Z] - YYYY-MM-DD` section (with `### Added` / `### Changed` / `### Fixed` /
`### Known limitations` subsections) written for people using the app. A release build fails if its version has no
dated section here.

## [0.8.2] - 2026-12-30

### Changed
- **Single-version changelog & smaller APK (`CHANGELOG.md`, `WhatsNew`, `Changelog`, `build.gradle.kts`)**: capped
  the repository changelog, the bundled APK `assets/CHANGELOG.md`, and the in-app "What's new" dialog (both after an
  update and from the dashboard footer) to show only the latest release version, trimming the signed release APK to
  ~382 KB (`373 KiB`).
- **Repository cleanup**: removed unused `.github/FUNDING.yml` and internal `docs/stability-audit.md` notes, and
  added automated regression tests verifying single-version changelog bundling and display.
- **Carries all `v0.8.1` clean-room & hardening work**: clean-room bundled models (`models/mirror-protocol.json`,
  `models/scanners.json`), `Otter` capture-refcounted USB shutdown and monotonic XU `wireReqId` / length verification,
  `0xFC3` stereo IR ceiling fallback, `ScannerModel` depth/bounds validation, GVCP pre-policy flood isolation,
  confirmed-host/private-link Mirror auto-connect gating with 64 KiB signaling caps, streaming JSONL redaction,
  namespaced `:mirror` crash records, and `android-37.0` CI checks.
