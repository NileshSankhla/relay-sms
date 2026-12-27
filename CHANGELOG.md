# Changelog

All notable changes are recorded here. This project follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- Redesigned the Relay SMS brand identity with the geometric Aperture Bolt emblem, dark and light vector wordmarks, refreshed message-flow diagram, and `1280×640` Open Graph social preview.
- Redesigned the static Admin Panel with dual Obsidian Switchboard (dark) and Mineral Alabaster (light) themes, self-hosted variable fonts (`Red Hat Display`, `Commissioner`, `JetBrains Mono`) under `font-src 'self'`, persistent sidebar navigation, Invite & Setup QR Studio, searchable Device Fleet with lifecycle steppers, 4-char cryptographic Fingerprint Matrix, filterable Audit Log, sticky 4-step Setup Wizard, and native `<dialog>` confirmation modals.
- Added curated Admin Panel screenshots under `docs/assets/screenshots/` and refreshed the landing page in `docs/site/`.

### Changed

- Reorganized repository documentation, scripts, protocol fixtures, and backend tests.
- Switched `.github/workflows/pr-title.yml` from `pull_request_target` to `pull_request` with `synchronize`, timeout, and concurrency guards to eliminate `startup_failure` runs on Dependabot PRs.
- Refreshed `README.md`, `CONTRIBUTING.md`, `CITATION.cff`, `.github/labels.yml`, issue/PR templates, and npm package metadata.

## [0.10.0-rc.2] - 2026-12-27

### Fixed

- Refined Android package name override for R8-minified release builds.
- Hard-suppressed the upstream sideloading warning check in `App` and `ActivityKt`.
- Updated `.gitignore` to exclude local Android Studio and Gradle clutter.

### Changed

- Updated `jose` and `@electric-sql/pglite` plus minor/patch GitHub Actions dependency groups.

## [0.10.0-rc.1] - 2026-12-21

### Added

- Unified Android app with sender, receiver, and combined roles.
- Receiver-controlled always-on windows and an encrypted multi-message feed.
- Runtime Firebase setup QR flow and a guided admin setup wizard.
- CI and security checks for the shared core, Android app, backend, admin panel, and release artifacts.

### Changed

- Replaced the earlier two-app release candidate build with the unified app.
- Improved consent controls, route management, and pre-release documentation.

## [0.9.0-rc.2] - Superseded

### Changed

- Earlier two-app build. Superseded by the unified Android app in `0.10.0-rc.1`.

## [0.9.0-rc.1] - Superseded

### Added

- Earlier two-app release candidate. Superseded by the unified Android app in `0.10.0-rc.1`.

[Unreleased]: https://github.com/NileshSankhla/relay-sms/compare/v0.10.0-rc.2...HEAD
[0.10.0-rc.2]: https://github.com/NileshSankhla/relay-sms/compare/v0.10.0-rc.1...v0.10.0-rc.2
[0.10.0-rc.1]: https://github.com/NileshSankhla/relay-sms/compare/v0.9.0-rc.2...v0.10.0-rc.1
[0.9.0-rc.2]: https://github.com/NileshSankhla/relay-sms/compare/v0.9.0-rc.1...v0.9.0-rc.2
[0.9.0-rc.1]: https://github.com/NileshSankhla/relay-sms/releases/tag/v0.9.0-rc.1
