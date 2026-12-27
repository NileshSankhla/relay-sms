# Dependencies

Dependency versions are declared in Gradle build files and npm manifests. Gradle dependency verification and npm lockfiles keep CI installs reproducible. The release workflow publishes a CycloneDX SBOM with each APK.

## Main components

- Fossify Messages 1.10.3 provides the upstream Android messaging app. Its GPL-3.0-or-later attribution is retained in NOTICE.
- Lazysodium and libsodium provide the public-key cryptographic operations used by the protocol.
- AndroidX, Kotlin, Room, and WorkManager support the Android app and background work.
- Firebase Cloud Messaging provides generic device wake-ups.
- TypeScript, esbuild, and pinned dev-only tools build and test the static admin panel, which ships with zero runtime dependencies.
- PGlite and PostgreSQL support backend migration and relay tests.

Review the dependency manifests and the generated release SBOM for exact versions and transitive packages. Follow each upstream project's license and security advisories.
