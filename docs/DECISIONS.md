# Architecture & Engineering Decisions

This log records all non-trivial architectural and product decisions made for Relay SMS v2 so contributors and self-hosters can audit why the system works the way it does.

## D1 — Runtime Firebase Initialization Without `google-services.json` (`Part A`)

- **Decision:** Remove the `com.google.gms.google-services` Gradle plugin and remove build-time `DEFAULT_RELAY_URL` `BuildConfig` fields from both APKs. Both apps persist public instance configuration (`relayUrl`, `supabaseUrl`, `supabasePublishableKey`, and public Firebase `apiKey`, `appId`, `senderId`, `projectId`) under `noBackupFilesDir` (`AndroidInstanceConfigStore`) and initialize `FirebaseApp` dynamically via `FirebaseOptions.Builder` at startup and enrollment.
- **Reason:** Enables signed universal APKs built once from CI/releases to connect to any user's self-hosted Supabase + Firebase deployment without rebuilding APKs per fork.
- **Verification:** Verified via `r8Verify` (R8-minified/shrunk) emulator run with zero `google-services.json` resources (`T2_RUNTIME_FCM initialized=true tokenPresent=true`, `RelayMessagingService.onNewToken` triggered).

## D2 — Admin Panel Public Config vs Memory-Only Session (`Part C`)

- **Decision:** Keep admin authentication tokens, TOTP factors/secrets, and generated 64-hex invites **strictly in RAM** (`AdminSessionStore` Map + 10-minute idle timeout, zero cookies/sessionStorage/IndexedDB). Allow only the isolated `admin/src/instance_store.ts` helper to persist **non-secret public** Supabase & Firebase instance parameters in `localStorage`, enforce a strict forbidden-field blocklist (`secret`, `password`, `token`, `invite`, etc.), and immediately strip URL fragments via `history.replaceState` on boot.
- **CSP Choice:** Preserve strict CSP (`default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self' https://*.supabase.co; base-uri 'none'; form-action 'none'`) with SHA-384 Subresource Integrity. Self-hosters placing Supabase behind a non-`*.supabase.co` reverse proxy adjust `CSP_META_CONTENT` in `admin/scripts/build.mjs`.

## D3 — No Certificate Pinning on Mobile Clients (Stage 4b Q1)

- **Decision:** Use the Android system trust store with `usesCleartextTraffic="false"` rather than pinning leaf or intermediate CA certificates.
- **Reason:** All SMS payloads and window grants are end-to-end signed (`Ed25519`) and sealed (`crypto_box_seal`). Pinning risks silently locking out enrolled devices on routine CA or CDN certificate rotations. Documented in `THREAT_MODEL.md` and `LIMITATIONS.md`.

## D4 — Keystore Separation by Role & Option B Receiver Signing (Stage 4b Q2)

- **Decision:** Sender wraps signing/box keys in Keystore without user-authentication gating so background SMS capture & sealing works while the phone is locked inside an open window. Receiver wraps its **signing** key (`relaysms/v2/window`, `relaysms/v2/ack`) behind `BIOMETRIC_STRONG` using `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)` (`BiometricPrompt.CryptoObject` prompt on every window open, extend, and signed close; local ledger close uses no signing key and needs no prompt; invalidated permanently on new biometric enrollment), while wrapping its **box** decryption key without user auth so incoming codes can still arrive/process inside an open window.

## D5 — Sender Fork Strategy & Unfiltered Window Forwarding

- **Decision:** Fork `FossifyOrg/Messages` at pinned release tag `v1.10.3` (`60f3557be0cb5d8dfe472f2434a224236eb6620a`, GNU GPL-3.0-or-later), modifying **12** upstream files to keep the upstream merge diff small and auditable.
- **Policy:** Forwarding has **zero content filters and zero address allowlists**; while forwarding is enabled and a receiver window is open, every incoming SMS newer than the enablement watermark is forwarded. Users must switch off RCS chats in Google Messages before making Relay SMS Sender their default SMS app.

## D6 — Reuse Release Keystore Across Tag Releases (`Part C`)

- **Decision:** Preserve the original release signing keystore (`relaysms-release`) in repository GitHub Actions secrets rather than generating a new signing key, so previously installed devices upgrade seamlessly without uninstalling or re-pairing.

## D7 — Separate APKs & Merged-Manifest Enforcement (`Stage 4b K3`)

- **Decision:** Keep Sender (`in.relaysms.v2.sender`) and Receiver (`in.relaysms.v2.receiver`) strictly separate APKs (`android-core` shared logic), enforced automatically by `tools/check_merged_manifests.py` so Receiver can never hold SMS permissions or SMS components.

## D8 — Release & Daily-Use Verdict Stays NO-GO Until Physical Testing

- **Decision:** Keep all release and daily-use verdicts explicitly **NO-GO** until owner physical-device verification (Stage 7) and fresh-eyes adversarial review (Stage 6) pass on physical hardware.

## D9 — Private-Repository Gate Behavior Under GitHub Free Plan

- **Decision:** Keep `CodeQL`, `dependency-review`, and `actions/attest-build-provenance` enabled in workflows while gating Code Scanning SARIF upload (`upload: never` when private, `always` when public), `dependency-review` PR execution (`!github.event.repository.private`), and artifact provenance attestation (`github.event.repository.private == false`).
- **Reason:** On GitHub Free, Code Scanning API upload, Dependency Review API calls, Secret Scanning / Push Protection, Private Vulnerability Reporting, and Sigstore Artifact Attestations require GitHub Advanced Security on private repositories and become free automatically once repository visibility is switched to Public. CodeQL still runs full database extraction & analysis on private runs and logs any local SARIF findings directly.

## D10 — Release Ancestry Guard & Env-Only Workflow Secrets

- **Decision:** Enforce that every `v*` release tag in `.github/workflows/release.yml` resolves to an ancestor of `origin/main` before building release artifacts, and eliminate all `${{ secrets.* }}` shell interpolations and CLI `--password` arguments in `.github/workflows/deploy-instance.yml` (relying strictly on step `env:` variables `SUPABASE_ACCESS_TOKEN`, `SUPABASE_DB_PASSWORD`, and `FCM_SA_JSON`).
- **Reason:** Prevents accidental release tagging from unreviewed side branches and keeps secret values out of command-line `argv` and bash template expansion. Also rely on local `tools/bootstrap_admin.mjs` / GitHub Pages setup link for single-owner provisioning without placing secrets into version control.
