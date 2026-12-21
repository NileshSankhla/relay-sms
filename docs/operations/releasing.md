# Releasing

The repository publishes one signed Android APK, its checksum file, a CycloneDX software bill of materials, and provenance when available. Release signing configuration remains in GitHub Actions secrets and is never stored in the repository.

## Release checklist

1. Update the Unreleased section in [CHANGELOG.md](../../CHANGELOG.md).
2. Confirm the proposed release commit is merged to main and CI plus security checks pass.
3. Confirm Android unit tests, debug and release builds, merged manifest checks, backend tests, and admin tests pass.
4. Create the release tag using the versioning scheme in the Gradle versioning file.
5. Review the generated release notes, APK signature, checksum, SBOM, and provenance attachment.
6. Mark pre-release builds clearly and link to the [known limitations](../security/limitations.md).

Users should verify the downloaded APK against SHA256SUMS.txt and confirm the signing certificate fingerprint published by the maintainer. Never replace a release asset silently; publish a new version with a clear note.
