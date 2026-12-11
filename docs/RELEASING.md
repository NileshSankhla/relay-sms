# Releasing Relay SMS

Relay SMS publishes signed Android release APKs for both `:sender` (`in.relaysms.v2.sender`) and `:receiver` (`in.relaysms.v2.receiver`) via `.github/workflows/release.yml` whenever a `v*` tag is pushed.

## Required Repository Secrets (Maintainer One-Time Setup)

These secrets exist only in GitHub Actions (uploaded via `gh secret set < file` and **never** printed or stored in the repository):
- `RELEASE_KEYSTORE_BASE64`: Base64-encoded PKCS#12 / JKS release keystore.
- `RELEASE_STORE_PASSWORD`: Keystore store password.
- `RELEASE_KEY_ALIAS`: Signing key alias inside the keystore.
- `RELEASE_KEY_PASSWORD`: Key password.

> **Warning:** Keep an encrypted offline backup of your release keystore and passwords. Losing the signing key forces every phone to uninstall, lose local pairings, and re-pair in person.

## Tag Release Steps

1. Confirm `main` CI (`ci.yml`) and security checks (`security.yml`) are green.
2. Update `CHANGELOG.md` and bump `versionCode` / `versionName` in `apps/sender/build.gradle.kts` and `apps/receiver/build.gradle.kts` if cutting a new version.
3. Create and push an annotated tag:
   ```sh
   git tag -a v0.9.0-rc.1 -m "Relay SMS v0.9.0-rc.1"
   git push origin v0.9.0-rc.1
   ```
4. Wait for `.github/workflows/release.yml` to finish:
   - Builds signed `:sender:assembleRelease` and `:receiver:assembleRelease`.
   - Enforces `tools/check_merged_manifests.py` against both merged release manifests.
   - Generates `SHA256SUMS.txt` and CycloneDX SBOM (`sbom.cdx.json`).
   - Attaches SLSA build provenance attestations (`actions/attest-build-provenance`).
   - Publishes APKs, checksums, and SBOM to the GitHub Release (tags containing `-rc` / `-alpha` / `-beta` are automatically flagged as pre-releases).
