# Releasing Relay SMS

Relay SMS publishes signed Android release APKs for both `:sender` (`in.relaysms.v2.sender`) and `:receiver` (`in.relaysms.v2.receiver`) via `.github/workflows/release.yml` whenever a `v*` tag is pushed.

## Required Repository Secrets (Maintainer One-Time Setup)

These secrets exist only in GitHub Actions (uploaded via `gh secret set < file` and **never** printed or stored in the repository):
- `RELEASE_KEYSTORE_BASE64`: Base64-encoded PKCS#12 / JKS release keystore.
- `RELEASE_STORE_PASSWORD`: Keystore store password.
- `RELEASE_KEY_ALIAS`: Signing key alias inside the keystore.
- `RELEASE_KEY_PASSWORD`: Key password.

> **Warning:** Keep an encrypted offline backup of your release keystore and passwords. Losing the signing key forces every phone to uninstall, lose local pairings, and re-pair in person.

## Versioning Scheme (`versionCode` and `versionName`)

Both `:sender` (`apps/sender/build.gradle.kts`) and `:receiver` (`apps/receiver/build.gradle.kts`) derive `versionCode` and `versionName` automatically from the Git tag via [`gradle/versioning.gradle.kts`](../gradle/versioning.gradle.kts). Never hardcode `versionCode` in Gradle files.

- **Accepted tag syntax:**
  - Release candidate: `vMAJOR.MINOR.PATCH-rc.N` where `minor`, `patch` are `0..99` and `N` is `1..98`
  - Final release: `vMAJOR.MINOR.PATCH`
- **Monotonic `versionCode` formula:**
  - `versionCode = major * 1_000_000 + minor * 10_000 + patch * 100 + offset`
  - `offset = N` (`1..98`) for `-rc.N`, and `offset = 99` for final tags
  - `versionName = tag` without the leading `v`
  - Examples:
    - `v0.9.0-rc.1` -> `versionCode = 90001`, `versionName = "0.9.0-rc.1"`
    - `v0.9.0-rc.2` -> `versionCode = 90002`, `versionName = "0.9.0-rc.2"`
    - `v0.9.0` -> `versionCode = 90099`, `versionName = "0.9.0"`
    - `v1.0.0-rc.1` -> `versionCode = 1000001`, `versionName = "1.0.0-rc.1"`
    - `v1.0.0` -> `versionCode = 1000099`, `versionName = "1.0.0"`
- **Untagged local builds:** Use `git describe --tags` to stay at the nearest ancestor tag's `versionCode` with `-dev.<shortSha>` appended to `versionName` (or `versionCode = 2`, `0.0.0-dev.<shortSha>` when no `v*` tag is reachable), so tagged RCs and final releases always upgrade cleanly over previous APKs.

## Tag Release Steps

1. Confirm `main` CI (`ci.yml`) and security checks (`security.yml`) are green.
2. Update `CHANGELOG.md` and `NOTICE` if needed (`versionCode` and `versionName` follow the Git tag automatically).
3. Create and push an annotated tag:
   ```sh
   git tag -a v0.9.0-rc.2 -m "Relay SMS v0.9.0-rc.2"
   git push origin v0.9.0-rc.2
   ```
4. Wait for `.github/workflows/release.yml` to finish:
   - Builds signed `:sender:assembleRelease` and `:receiver:assembleRelease`.
   - Enforces `tools/check_merged_manifests.py` against both merged release manifests.
   - Generates `SHA256SUMS.txt` and CycloneDX SBOM (`sbom.cdx.json`).
   - Attaches SLSA build provenance attestations (`actions/attest-build-provenance`).
   - Publishes APKs, checksums, and SBOM to the GitHub Release (tags containing `-rc` / `-alpha` / `-beta` are automatically flagged as pre-releases).
