# Architecture & Engineering Decisions

This log records all non-trivial architectural and product decisions made for Relay SMS v2 so contributors and self-hosters can audit why the system works the way it does.

## D1 — Runtime Firebase Initialization Without `google-services.json` (`Part A`)

- **Decision:** Remove the `com.google.gms.google-services` Gradle plugin and remove build-time `DEFAULT_RELAY_URL` `BuildConfig` fields from the Android build. `apps/relay` persists public instance configuration (`relayUrl`, `supabaseUrl`, `supabasePublishableKey`, and public Firebase `apiKey`, `appId`, `senderId`, `projectId` for `in.relaysms.v2`) under `noBackupFilesDir` (`AndroidInstanceConfigStore`) and initializes `FirebaseApp` dynamically via `FirebaseOptions.Builder` at startup and enrollment.
- **Reason:** Enables a single signed universal APK built once from CI/releases to connect to any user's self-hosted Supabase + Firebase deployment without rebuilding APKs per fork.
- **Verification:** Verified via `r8Verify` (R8-minified/shrunk) runtime checks with zero bundled `google-services.json` resources (`AndroidInstanceConfigStore` + `FirebaseOptions`).

## D2 — Admin Panel Public Config vs Memory-Only Session (`Part C`)

- **Decision:** Keep admin authentication tokens, TOTP factors/secrets, and generated 64-hex invites **strictly in RAM** (`AdminSessionStore` Map + 10-minute idle timeout, zero cookies/sessionStorage/IndexedDB). Allow only the isolated `admin/src/instance_store.ts` helper to persist **non-secret public** Supabase & Firebase instance parameters in `localStorage`, enforce a strict forbidden-field blocklist (`secret`, `password`, `token`, `invite`, etc.), and immediately strip URL fragments via `history.replaceState` on boot.
- **CSP Choice:** Preserve strict CSP (`default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self' https://*.supabase.co; base-uri 'none'; form-action 'none'`) with SHA-384 Subresource Integrity. Self-hosters placing Supabase behind a non-`*.supabase.co` reverse proxy adjust `CSP_META_CONTENT` in `admin/scripts/build.mjs`.

## D3 — No Certificate Pinning on Mobile Clients (Stage 4b Q1)

- **Decision:** Use the Android system trust store with `usesCleartextTraffic="false"` rather than pinning leaf or intermediate CA certificates.
- **Reason:** All SMS payloads and window grants are end-to-end signed (`Ed25519`) and sealed (`crypto_box_seal`). Pinning risks silently locking out enrolled devices on routine CA or CDN certificate rotations. Documented in `THREAT_MODEL.md` and `LIMITATIONS.md`.

## D4 — Keystore Separation by Role & Option B Receiver Signing (Stage 4b Q2)

- **Decision:** Sender wraps signing/box keys in Keystore without user-authentication gating so background SMS capture & sealing works while the phone is locked inside an open window or Always-On grant. Receiver wraps its **signing** key (`relaysms/v2/window`, `relaysms/v2/ack`) behind `BIOMETRIC_STRONG` using `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)` (`BiometricPrompt.CryptoObject` prompt on every window open, extend, Always-On toggle, and signed close; local ledger close uses no signing key and needs no prompt; invalidated permanently on new biometric enrollment), while wrapping its **box** decryption key and `RelayedFeedStore` AES-GCM key (`noBackupFilesDir/relay_feed/feed.bin`) without user auth so incoming SMS can still decrypt and queue into the encrypted feed during an active session.

## D5 — Pure-Compose Default SMS Sender & Unfiltered Forwarding (Updated for Unified App)

- **Decision:** Replace the legacy `FossifyOrg/Messages` fork (`apps/sender`, `org.fossify:commons`) with a pure Kotlin & Jetpack Compose Material 3 Default SMS engine inside `apps/relay/src/main/kotlin/in/relaysms/v2/sender/`, keeping only `org.fossify:mmslib` (`1.0.1`, Apache-2.0) strictly for local Android MMS PDU/transport (`TransactionService`, `PushReceiver`, `MmsReceiver`) so daily SMS/MMS messaging continues cleanly on the Sender phone.
- **Reason:** Eliminates `org.fossify:commons` sideloading/signature warning popups on launch and gives complete control over conversations, threads, dual-SIM send/reply, and the live Relay status bar.
- **Policy:** Relay forwarding remains text-SMS-only with **zero content filters and zero address allowlists**; while forwarding is enabled and a receiver timed window or Always-On grant is active, every incoming SMS newer than the enablement watermark is forwarded. Users must switch off RCS chats in Google Messages before making Relay SMS their default SMS app.

## D6 — Reuse Release Keystore Across Tag Releases (`Part C`)

- **Decision:** Preserve the original release signing keystore (`relaysms-release`) in repository GitHub Actions secrets rather than generating a new signing key, so previously installed devices upgrade seamlessly without uninstalling or re-pairing.

## D7 — Unified Single-APK Architecture & Runtime Role Isolation (Replaces Dual-APK Separation)

- **Decision:** Consolidate `apps/sender` and `apps/receiver` into one standalone pure-Compose APK (`apps/relay`, `in.relaysms.v2`) with first-run role selection (`AndroidRoleStore`: `SENDER` or `RECEIVER`, auto-selected by Setup QR or chosen manually, switchable only via explicit **Reset & Switch Role** wipe). Enforce release manifest allowlists, `minSdk >= 34`, `allowBackup=false`, `usesCleartextTraffic=false`, and zero Fossify/probe component leaks via `tools/check_merged_manifests.py`.
- **Trade-off (Explicitly Accepted):** Because the single APK must support `ROLE_SMS` in Sender mode, `AndroidManifest.xml` declares SMS/Telephony permissions (`READ_SMS`, `WRITE_SMS`, `SEND_SMS`, `RECEIVE_SMS`, `RECEIVE_MMS`, `RECEIVE_WAP_PUSH`, `READ_PHONE_STATE`, `READ_CONTACTS`) with `android.hardware.telephony` marked `required="false"`. In **Receiver mode**, the app never requests runtime SMS/Telephony permissions, never requests `ROLE_SMS`, and immediately short-circuits `RelaySmsHook` and SMS/MMS broadcast receivers (`mode != AppMode.SENDER`), trading compile-time manifest-level permission isolation for single-APK distribution, single Firebase Android app registration (`in.relaysms.v2`), and streamlined onboarding.

## D8 — Release & Daily-Use Verdict Stays NO-GO Until Physical Testing

- **Decision:** Keep all release and daily-use verdicts explicitly **NO-GO** until owner physical-device verification (Stage 7) and fresh-eyes adversarial review (Stage 6) pass on physical hardware.

## D9 — Private-Repository Gate Behavior Under GitHub Free Plan

- **Decision:** Keep `CodeQL`, `dependency-review`, and `actions/attest-build-provenance` enabled in workflows while gating Code Scanning SARIF upload (`upload: never` when private, `always` when public), `dependency-review` PR execution (`!github.event.repository.private`), and artifact provenance attestation (`github.event.repository.private == false`).
- **Reason:** On GitHub Free, Code Scanning API upload, Dependency Review API calls, Secret Scanning / Push Protection, Private Vulnerability Reporting, and Sigstore Artifact Attestations require GitHub Advanced Security on private repositories and become free automatically once repository visibility is switched to Public. CodeQL still runs full database extraction & analysis on private runs and logs any local SARIF findings directly.

## D10 — Release Ancestry Guard & Env-Only Workflow Secrets

- **Decision:** Enforce that every `v*` release tag in `.github/workflows/release.yml` resolves to an ancestor of `origin/main` before building release artifacts, and eliminate all `${{ secrets.* }}` shell interpolations and CLI `--password` arguments in `.github/workflows/deploy-instance.yml` (relying strictly on step `env:` variables `SUPABASE_ACCESS_TOKEN`, `SUPABASE_DB_PASSWORD`, and `FCM_SA_JSON`).
- **Reason:** Prevents accidental release tagging from unreviewed side branches and keeps secret values out of command-line `argv` and bash template expansion. Also rely on local `tools/setup_wizard.mjs` / `tools/bootstrap_admin.mjs` / `#c=` public setup link for single-owner provisioning without placing secrets into version control.

## D11 — Always-On (`type = 3`), Persistent Active Grants, and Keystore-Encrypted Multi-SMS Feed

- **Decision:**
  1. **Wire Protocol Continuity:** Preserve the exact **187-byte** sealed control envelope (`74`-byte inner payload) for window signals without risky mailbox schema changes: `type = 1` covers Timed Windows (`5m`, `15m`, `1h`, `24h`; `MAX_TIMED_GRANT_MS = 24h`, removing the legacy 30-minute session cap), `type = 2` covers signed close (`expiry == issued`), and `type = 3` represents **Always On (Forever)** (`expiry = ALWAYS_ON_EXPIRY = MAX_TIME - 1L`, valid continuously until explicitly closed/unpaired/revoked).
  2. **Persistent Active Grants & Zero-Drop Sender Pipeline:** Persist active grants (`active-grant/<receiverId>`) in `StateStore` across Android process restarts and reboots (`Protocol.loadActiveGrantsIn`). For `type = 3` (Always On), `AUTO_TIME` disabled, temporary `ROLE_SMS` loss, or NTP/NITZ `clock_jump` (`> 2000ms`) pauses forwarding safely without purging the persisted grant (resuming automatically once preconditions recover; `checkWindow` skips the `±120s` `issued` wall-clock check for `type = 3` and grants `30m` past freshness for delayed timed syncs). Incoming SMS hooks (`RelaySenderRuntime.onIncomingSmsPersisted`) use cached grants immediately and allow up to `7,000 ms` inside `goAsync()` for cold sync, with `15m` message transit lifetime, `60m` server `msg` TTL, and `3h` `sent_ids` dedupe retention (`202612120001_invite_and_deploy_fixes.sql`).
  3. **Keystore-Encrypted Multi-SMS Session Feed & Adaptive Polling:** Replace the single-slot `OneShotOtpModel` UI sink with `RelayedFeedModel` + Keystore AES-256-GCM `RelayedFeedStore` (`noBackupFilesDir/relay_feed/feed.bin`), storing up to `50` relayed messages (`24h` auto-expiry, auto-extracted verification code chip, cleared on local close / Always-On off / unpair / **Clear All**, protected by `FLAG_SECURE`). `WindowForegroundService` (`remoteMessaging`) adapts its polling cadence to `15s` while any Timed Window is open and `60s` (alongside FCM wakes and `WorkManager`) in Always-On mode.
  4. **Admin Onboarding vs. Permanent Pairing Semantics:** Extend `/v2/admin/create-invite` `ttl_minutes` to `1..525600` (1 year) or `0` (non-expiring, default `10080` = 7 days), expose boolean-only `fcm_configured` / `has_push_token` diagnostics in `/v2/admin/registry`, provide a 5-minute guided web Setup Wizard + Live Integration Self-Check (`admin/`) + `tools/setup_wizard.mjs`, and make explicit in UI and docs that invites only unlock initial enrollment while paired routes remain active forever.
- **Reason:** Eliminates silent forwarding loss caused by RAM-only `Protocol.active`, slow 3s cold-sync timeouts, single-message overwrite races, and short invite/window ceilings while preserving hardware-bound encryption, biometric gating, and zero-knowledge server guarantees.
