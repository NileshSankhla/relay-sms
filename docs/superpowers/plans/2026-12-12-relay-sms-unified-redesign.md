# Relay SMS v2 Unified App, Reliable Relay & 5-Minute Setup Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Consolidate Relay SMS into one standalone pure-Compose Android app (`in.relaysms.v2`) with full Default SMS support, persistent Timed & Always-On multi-SMS relay, a 5-minute guided web/CLI onboarding experience, live integration checks, and an upgraded Admin Panel.

**Architecture:** We split the overhaul into six self-contained tasks across four layers: (1) backend SQL/Edge TTL & invite-expiry fixes plus non-secret FCM readiness flags, (2) `core/jvm-core` protocol persistence for Always-On (`type = 3`) and 24h windows plus multi-SMS `RelayedFeedModel`, (3) `core/android-core` Keystore-encrypted feed storage and unified device role store, (4) pure Jetpack Compose unified Android app (`apps/relay`, dropping `org.fossify:commons` while retaining `org.fossify:mmslib` strictly for local MMS PDU transport), (5) redesigned `admin/` single-page 5-minute Setup Wizard, Integration Checker, and Control Plane, and (6) `tools/setup_wizard.mjs` CLI helper plus documentation updates.

**Tech Stack:** PostgreSQL / Supabase PL/pgSQL (`PGlite` tests), Deno Edge (`handler.mjs`), Kotlin 2 / JVM 21 / Jetpack Compose Material 3 / Android SDK 34–36 (`WorkManager`, `CameraX`, `ZXing`, `Firebase Messaging`, `lazysodium-android`, `org.fossify:mmslib`), TypeScript / `esbuild` / Node 22.

**Spec:** `docs/superpowers/specs/2026-12-12-relay-sms-unified-redesign.md`

## Global Constraints

- Single standalone Android application ID `in.relaysms.v2`, app name `Relay SMS`, `minSdk = 34`, `targetSdk = 36`, zero `org.fossify:commons` / `FossifyApp` / `BaseSimpleActivity` / `eventbus` code.
- Reuse dependencies already verified in `gradle/verification-metadata.xml` (only retain `org.fossify:mmslib` for local MMS PDU download/send; zero new unverified Maven coordinates unless metadata is regenerated).
- Keep exact 187-byte sealed control envelope (`74`-byte inner payload) for `window` / `ack` signals (`type = 1` timed `1..86_400_000` ms, `type = 2` close, `type = 3` Always-On with `expiry = MAX_TIME - 1`).
- Never store `sb_secret_`, FCM service-account keys, Admin JWTs, TOTP secrets, or device credentials in browser `localStorage`, cookies, `sessionStorage`, IndexedDB, logs, or QR payloads.
- Admin Panel keeps strict CSP (`default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self' https://*.supabase.co; base-uri 'none'; form-action 'none'`) and SHA-384 SRI.
- Zero plaintext SMS content or phone numbers on Supabase (`relay_private.mailbox` stores sealed blobs only, `msg` transit TTL `60m`, `sent_ids` dedupe `3h`).
- Note on toolchain: `java`/`javac` is not currently on `$PATH` in this workspace environment; Kotlin/Android tasks verify all code cleanly via inspection and update CI/manifest checks, and run Gradle tests/builds wherever JDK 21 is available.

## Review Focus

- **Clock drift & reboot during Always-On:** If NTP shifts wall clock by >2s or the Sender phone reboots, `Protocol.observe()` must pause/resume cleanly without erasing persisted `type = 3` grants or crashing `Outbox`. (Pinned in Task 2.)
- **Delayed cold-sync >120s on `window` grants:** If Receiver opens Always-On while Sender is offline for 10 minutes, `Protocol.checkWindow()` must accept `type = 3` without rejecting on `±120s` wall-clock `issued` skew while still enforcing `seq > high` and `cutoff`. (Pinned in Task 2.)
- **Unexpired `ttl_minutes = 0` invite cleanup:** `relay_private.cleanup()` deletes invites where `expires_at <= statement_timestamp()`; a non-expiring invite (`9999-12-31T23:59:59Z`) must survive cleanup and remain single-use on `enroll`. (Pinned in Task 1.)
- **Receiver mode safety in unified APK:** When configured in `RECEIVER` mode, `SmsReceiver` and `MmsReceiver` must no-op immediately without invoking `RelaySmsHook` or writing relay state, and onboarding must never request SMS permissions or `ROLE_SMS`. (Pinned in Task 4.)
- **Admin Integration Checker secret isolation:** `/v2/admin/registry` readiness metadata (`fcm_configured`, `has_push_token`) must remain strict booleans (`false`/`true`) and never leak FCM tokens or service-account strings, and `admin/` tests must verify zero forbidden URLs/secrets in `admin/dist/`. (Pinned in Task 1 & Task 5.)

---

### Task 1: Backend Migrations, Edge Readiness Flags & Deploy Fix

**Files:**
- Modify: `backend/supabase/migrations/202612070001_controls.sql`? No — never edit shipped migrations; create: `backend/supabase/migrations/202612120001_invite_and_deploy_fixes.sql`
- Modify: `backend/supabase/functions/relay/handler.mjs:18-45,118-226`
- Modify: `backend/supabase/functions/relay/index.ts:80-81`
- Modify: `.github/workflows/deploy-instance.yml:132-136`
- Modify: `fixtures/relay-conformance.json:4-7,38-39`
- Modify: `tests/database.test.mjs`, `tests/conformance.test.mjs`, `tests/edge.test.mjs`, `tests/transfer.test.mjs`

**Interfaces:**
- Produces HTTP contract:
  - `POST /v2/admin/create-invite`: `{ role: 'sender'|'receiver', label: string, ttl_minutes?: 0 | 1..525600 }` (default `10080`).
  - `POST /v2/admin/registry`: `{ fcm_configured: boolean, installations: Array<{ id, role, label, revoked, has_push_token: boolean }>, routes: Array<...> }`.

- [ ] **Step 1: Write failing backend, conformance & Edge contract tests**

Load `202612070001`, `202612070003`, `202612090001`, and `202612120001` chronologically in `tests/database.test.mjs`, `tests/conformance.test.mjs`, `tests/edge.test.mjs`, and `tests/transfer.test.mjs`, and update/add assertions for:
- `fixtures/relay-conformance.json`: `msg_ttl_ms = 3600000`, `dedupe_ttl_ms = 10800000`, `msg_before_expiry.age_ms = 3595000`, `msg_at_expiry.age_ms = 3600000`.
- `tests/database.test.mjs:71`: `msg` cleanup TTL `3600` seconds (60 minutes).
- `tests/edge.test.mjs`:
  - `create-invite` accepting `ttl_minutes: 0` (persisting `9999-12-31T23:59:59Z`, surviving `relay_private.cleanup()`, usable once on `enroll`), `ttl_minutes: 525600`, and rejecting `ttl_minutes: -1` or `ttl_minutes: 525601` (`400`).
  - `/v2/admin/registry` returning `fcm_configured: false` (when `waker === null`) and `fcm_configured: true` (when `waker !== null`) plus `has_push_token: boolean` per installation without exposing any token strings (`wake-token-...` absent).
- `tests/transfer.test.mjs`: `msg` valid at 45 minutes and expired at 60 minutes + 1s, and `cleanup()` preserving `sent_ids` at 2.5 hours and deleting at 3 hours + 1s.

- [ ] **Step 2: Run backend tests to verify they fail**

Run: `npm --prefix relay-sms test`
Expected: FAIL (`ttl_minutes: 0` / `525600` rejected `400`, missing `fcm_configured` / `has_push_token`, `msg` expired at 45m).

- [ ] **Step 3: Add `202612120001_invite_and_deploy_fixes.sql` and update `handler.mjs`, `index.ts`, and `deploy-instance.yml`**

- In `202612120001_invite_and_deploy_fixes.sql`:
  - Recreate `relay_private.cleanup()` with `msg` TTL `interval '60 minutes'` (`window`/`ack` `30 minutes`) and `sent_ids` `interval '3 hours'`.
  - Recreate `public.relay_transfer(...)` with `msg` fetch TTL `interval '60 minutes'`.
  - Recreate `public.relay_access_control(...)` so `create-invite` handles `(body->>'ttl_minutes')::integer = 0` -> `'9999-12-31T23:59:59Z'::timestamptz` (and allows `0..525600`), `list` uses `interval '60 minutes'` for `'msg'`, and `registry` adds `'has_push_token', exists(select 1 from relay_private.push_tokens pt where pt.owner_id = i.id)` on each installation.
- In `backend/supabase/functions/relay/handler.mjs`:
  - Update `create-invite` schema `ttl_minutes` to `z.number().int().refine((n) => n === 0 || (n >= 1 && n <= 525600)).default(10080)`.
  - Update `registryResponse` to include `fcm_configured: z.boolean()` and `has_push_token: z.boolean()` on installation items; inject `fcm_configured: fcmConfigured` in `createHandler({ ..., fcmConfigured = Boolean(waker) })`.
- In `.github/workflows/deploy-instance.yml`: fix line 134 `INSERT INTO relay_private.admins (user_id)` -> `INSERT INTO relay_private.admins (id)`.

- [ ] **Step 4: Run backend test suite**

Run: `npm --prefix relay-sms test`
Expected: PASS (all PGlite backend, Edge contract, and conformance tests green; native PG concurrency tests cleanly skipped if `psql` absent).

- [ ] **Step 5: Commit Task 1**

---

### Task 2: Core Protocol Persistence, Always-On (`type = 3`), 24h Windows & `RelayedFeedModel`

**Files:**
- Modify: `core/jvm-core/src/main/kotlin/relay/State.kt:192-244`
- Modify: `core/jvm-core/src/main/kotlin/relay/Protocol.kt:7-373`
- Modify: `core/jvm-core/src/main/kotlin/relay/ReceiverWindows.kt:6-73`
- Modify: `core/jvm-core/src/main/kotlin/relay/ReceiverModels.kt:304-775`
- Modify: `core/jvm-core/src/main/kotlin/relay/InstanceConfig.kt:31-304`
- Modify: `core/jvm-core/src/testFixtures/kotlin/relay/MemoryRelay.kt:217`
- Modify: `core/jvm-core/src/test/kotlin/relay/StateTest.kt`, `ReceiverWindowTest.kt`, `ReceiverModelsTest.kt`, `PipelineTest.kt`, `DeviceApiTest.kt`, `InstanceConfigTest.kt`

**Interfaces:**
- Produces:
  - `const val ALWAYS_ON_EXPIRY = MAX_TIME - 1L`
  - `const val MAX_TIMED_GRANT_MS = 24 * 60 * 60 * 1000L`
  - `ReceiverWindows.openAlwaysOn(sender: String): SignalRequest`
  - `ConsentStateModel.openAlwaysOnWithAuthenticatedKeys(senderId: String, authedKeys: KeyWrapper, api: DeviceApi?, random: SecureRandom = SecureRandom()): Result<SignalRequest>`
  - `PeerConsentView(..., val isAlwaysOn: Boolean = false)` and `ConsentUiSnapshot(..., val isAlwaysOnActive: Boolean = peers.any { it.isAlwaysOn })`
  - `class RelayedFeedModel(senderLabelLookup: (String) -> String, wallMsProvider: () -> Long, maxItems: Int = 50, itemTtlMs: Long = 24 * 60 * 60 * 1000L, onChanged: () -> Unit = {}) : PlaintextSink` with `items(): List<RelayedMessageItem>`, `clearSender(senderId: String)`, `clearAll()`, `encodeSnapshot(): String`, `restoreSnapshot(encoded: String)`.
  - `InstanceConfig` & `SetupInvitePayload` supporting single unified `firebaseAppId` (while still accepting legacy `senderAppId`/`receiverAppId` JSON keys).

- [ ] **Step 1: Add/update unit tests in `core/jvm-core/src/test/`**

Update and add assertions in `StateTest.kt`, `ReceiverWindowTest.kt`, `ReceiverModelsTest.kt`, `PipelineTest.kt`, `DeviceApiTest.kt`, and `InstanceConfigTest.kt`:
- Align `DeviceApiTest.kt:62-80` and `MemoryRelay.kt:217` with `msg` TTL `3_600_000L` (`60m`) and `sent_ids` dedupe `10_800_000L` (`3h`).
- Align `PipelineTest.kt:58` with `DEFAULT_MSG_LIFETIME_MS == 900_000L` (`15m`).
- Sender `Protocol` persists `type = 1` (`5m..24h`, survives process restart on same `boot` when `c.wall < expiry`, still closes on `boot` change / `clock_jump`) and `type = 3` (`Always On`, survives process restart AND `boot` change / reboot AND `>2s` wall-clock jump).
- `Protocol.observe()` pauses rather than destroying `active-grant/` or queued outbox entries on temporary `!c.automatic` or `!c.hasRole`, resuming once preconditions return (`StateTest.roleLossPausesGrantUntilRoleReturns`, updating `StateTest.kt:24-31` & `PipelineTest.kt` case 5).
- `Protocol.checkWindow()` accepts `type = 3` even when `issued` is 15 minutes older than Sender's wall clock, while rejecting `seq <= high` and `issued < cutoff`.
- `ConsentStateModel` & `ReceiverWindows` allow `[5m, 15m, 1h, 24h]` + `openAlwaysOn` (updating `ReceiverWindowTest.sessionPolicy...` & `ReceiverModelsTest` 30m-cap assertions).
- `RelayedFeedModel` preserves multiple distinct SMS delivered in the same window (no single-item overwrite), extracts 4–8 digit OTP codes, caps at 50 items, expires items at `24h`, and clears by sender or `clearAll()`.

- [ ] **Step 2: Verify test assertions align with specs (and run `./gradlew :jvm-core:test` if JDK 21 is available)**

- [ ] **Step 3: Implement updates in `State.kt`, `Protocol.kt`, `ReceiverWindows.kt`, `ReceiverModels.kt`, and `InstanceConfig.kt`**

- Update `State.kt`: allow `Grant` `expires - issued in 1..MAX_TIMED_GRANT_MS || expires == ALWAYS_ON_EXPIRY`.
- Update `Protocol.kt`:
  - `DEFAULT_MSG_LIFETIME_MS = 15 * 60 * 1000L`.
  - Persist `active-grant/<receiver>` (`grantId:seq:issuedWall:bootId:openedElapsed:expiry:alwaysOnFlag:closedGen`) on `checkWindow()` open, remove on `type = 2` close / `control` / `unpair`, and reload into `active` in `init` (`deadline = Long.MAX_VALUE` for `alwaysOn` to avoid overflow; `openedElapsed + (expiry - issuedWall)` on same `boot` for timed).
  - In `checkWindow()`, add `type = 3` (`expiry == ALWAYS_ON_EXPIRY`), skip `±120s` `issued` check on `type = 3`, widen `type = 1` freshness to `30 * 60_000L` (bounded by `expiry > c.wall`).
  - In `observe()`, on `!c.automatic || roleLost`: pause (`throw Rejected("clock_or_role")`) without wiping `active-grant/*` or outbox; on `boot` change / `clock_jump`: drop timed (`!alwaysOn`) grants, preserve `alwaysOn` grants and update `last = c`, only throwing `"clock_jump"` if a timed grant was invalidated or no `alwaysOn` grant is active (so Always-On + NTP sync recovers smoothly on next call or immediately if NTP keeps `automatic = true`).
  - Preserve `checkMessage` lifetime `1..MAX_MSG_LIFETIME_MS` (`15m`) and `created in g.issued..minOf(g.expires, g.closed ?: g.expires)`.
- Update `ReceiverWindows.kt` & `ReceiverModels.kt`: support `[5m, 15m, 1h, 24h]` + `openAlwaysOn`, remove 30-minute session cap, implement `RelayedFeedModel` + OTP extraction helper (keeping `OneShotOtpModel` if referenced by existing tests).
- Update `InstanceConfig.kt`: make `SetupInvitePayload` work seamlessly with unified `in.relaysms.v2` `firebaseAppId` + backward-compatible `role` pre-selection.

- [ ] **Step 4: Review and run `:jvm-core:test` (if JDK present) or verify parity against `fixtures/`**

- [ ] **Step 5: Commit Task 2**

---

### Task 3: Android Core Encrypted Feed Store, Role Store & Runtime Fixes (`core/android-core`)

**Files:**
- Create: `core/android-core/src/main/kotlin/in/relaysms/v2/config/AndroidRoleStore.kt`
- Create: `core/android-core/src/main/kotlin/in/relaysms/v2/storage/RelayedFeedStore.kt`
- Modify: `core/android-core/src/main/kotlin/in/relaysms/v2/receiver/ReceiverRuntime.kt:1-875`

**Interfaces:**
- Produces:
  - `enum class AppMode { UNCONFIGURED, SENDER, RECEIVER }`
  - `class AndroidRoleStore(context: Context)` with `mode(): AppMode`, `setMode(mode: AppMode)`, `clear()`
  - `class RelayedFeedStore(context: Context)` with `load(): String?`, `save(snapshot: String)`, `clear()` (Keystore AES-GCM encrypted under `noBackupFilesDir/relay_feed/feed.bin`, zero plaintext at rest)
  - `ReceiverRuntime.feedModel(): RelayedFeedModel`, `ReceiverRuntime.openAlwaysOn(senderId: String, authenticatedCipher: Cipher): Result<SignalRequest>`, updated `closeWindowLocally` clearing feed items for `senderId`.

- [ ] **Step 1: Implement `AndroidRoleStore` and `RelayedFeedStore`**

Reuse `KeystoreAesGcmHelper` and atomic temp+fsync+rename file commits matching `AndroidStateStore.kt`.

- [ ] **Step 2: Update `ReceiverRuntime.kt` for `RelayedFeedModel`, `RelayedFeedStore`, and `openAlwaysOn`**

Persist encrypted feed snapshot via `RelayedFeedStore` whenever `RelayedFeedModel` changes, restore snapshot on `initializeFromDisk()`, wipe `RelayedFeedStore` on `resetAllStateForRePair()` or `closeAllWindowsLocally()`, and wire `openAlwaysOn` through `ReceiverWindows.openAlwaysOn` / `ConsentStateModel.openAlwaysOnWithAuthenticatedKeys`.

- [ ] **Step 3: Verify `core/android-core` types & ProGuard rules**

Check `core/android-core/proguard-r8verify.pro` and `consumer-rules.pro` keep all serialized/JNI types cleanly.

- [ ] **Step 4: Commit Task 3**

---

### Task 4: Unified Pure-Compose Android App (`apps/relay`, replacing `apps/sender` & `apps/receiver`)

**Files:**
- Create: `apps/relay/build.gradle.kts`, `apps/relay/proguard-rules.pro`, `apps/relay/src/main/AndroidManifest.xml`, `apps/relay/src/main/res/...`
- Create: `apps/relay/src/main/kotlin/in/relaysms/v2/`:
  - `RelayApplication.kt` (no `FossifyApp`, routes startup by `AndroidRoleStore`)
  - `MainActivity.kt` (Compose host: Role Setup / Onboarding, Sender 4-tab shell, Receiver 4-tab shell, `relaysms://setup#c=` deep-link handler, `BiometricPrompt` integration)
  - `MessagingService.kt` (unified `FirebaseMessagingService` dispatching to Sender or Receiver runtime by `AndroidRoleStore`)
  - `ui/RelayTheme.kt`, `ui/OnboardingScreens.kt`, `ui/QrScannerView.kt`, `crypto/KeystoreWrappers.kt`
  - `sender/TelephonyRepository.kt` (clean `ContentResolver` queries against `Telephony.Sms`, `Telephony.Mms`, `Threads`, `ContactsContract` + mark-read/delete)
  - `sender/SmsDispatch.kt` (`SmsManager.getSmsManagerForSubscriptionId`, dual-SIM subscription enumeration, multipart SMS, `SmsStatusSentReceiver`, `SmsStatusDeliveredReceiver`, `HeadlessSmsSendService`, `SmsReceiver`, `MmsReceiver`, `PushReceiver` using `org.fossify:mmslib` strictly for local MMS PDU download/send)
  - `sender/RelaySenderRuntime.kt` (with `7,000 ms` cold-sync window inside `goAsync()`, default-friendly onboarding prompt, `AlwaysOn` badge support) & `sender/RelaySenderFlushWorker.kt`
  - `sender/SenderScreens.kt` (Messages Inbox + Thread + Compose + SIM picker + pinned Relay Status Strip, Relay Control tab, Pair tab, Diagnostics tab)
  - `receiver/ReceiverScreens.kt` (Multi-SMS Relayed Feed + 1-tap OTP Copy, Windows `5m/15m/1h/24h` + `Always On (Forever)` toggle, Pair tab, Status & Health tab)
  - `receiver/WindowForegroundService.kt` (`15s` poll during Timed Windows, `60s` fallback poll + FCM wake during Always On) & `receiver/RelaySyncWorker.kt` & `receiver/Notifications.kt`
- Remove: `apps/sender/` and `apps/receiver/` after migrating/verifying all Relay logic and updating Gradle settings.
- Modify: `settings.gradle.kts`, `tools/check_merged_manifests.py`, `.github/workflows/ci.yml`, `.github/workflows/release.yml`

**Interfaces:**
- Consumes: `core:android-core` (`AndroidRoleStore`, `RelayedFeedStore`, `ReceiverRuntime`, `AndroidInstanceConfigStore`, `AndroidCrypto`, `AndroidKeystoreKeyWrapper`, `AndroidStateStore`).
- Produces: Single signed release APK `relaysms-${TAG_NAME}.apk` with `applicationId = "in.relaysms.v2"`.

- [ ] **Step 1: Create `apps/relay` Gradle config, `AndroidManifest.xml`, and core application/service plumbing**

Ensure `AndroidManifest.xml` declares `ROLE_SMS` intent-filters (`SMS_DELIVER`, `WAP_PUSH_DELIVER`, `RESPOND_VIA_MESSAGE`, `SENDTO`), `FOREGROUND_SERVICE_REMOTE_MESSAGING`, `allowBackup="false"`, `usesCleartextTraffic="false"`, and `relaysms://setup` intent-filter, with zero `org.fossify:commons` references. Enforce `FLAG_SECURE` in `MainActivity` whenever `AndroidRoleStore.mode() == AppMode.RECEIVER`.

- [ ] **Step 2: Implement clean Telephony SMS/MMS repository, dual-SIM dispatch & receivers (`TelephonyRepository.kt`, `SmsDispatch.kt`)**

Verify `SmsReceiver` and `MmsReceiver` check `AndroidRoleStore(context).mode() == AppMode.SENDER` first (immediate no-op in `RECEIVER` mode without invoking `RelaySmsHook`), persist incoming SMS/MMS locally via `Telephony` providers, update live UI flow, and give `RelaySenderRuntime` cold-sync up to `7,000 ms` inside `goAsync()` plus `RelaySenderFlushWorker.enqueueExpedited`.

- [ ] **Step 3: Implement unified Compose Onboarding, Sender UI (Messages, Relay, Pair, Diagnostics) & Receiver UI (Feed, Windows+Always-On, Pair, Status)**

Ensure `FLAG_SECURE` is active when in `RECEIVER` mode, multi-SMS feed renders all cards cleanly with 1-tap OTP copy, and Sender displays a clear pinned Relay Status Strip on the Inbox.

- [ ] **Step 4: Update `settings.gradle.kts`, `tools/check_merged_manifests.py`, `.github/workflows/ci.yml`, `.github/workflows/release.yml`, and remove old `apps/sender` & `apps/receiver`**

Update `check_merged_manifests.py` and its `--self-test` suite to enforce the unified `:relay` manifest allowlist (no cleartext traffic, `allowBackup="false"`, `remoteMessaging` service type, zero test probe activities in release, single APK path).

- [ ] **Step 5: Run `python3 tools/check_merged_manifests.py --self-test` and Gradle checks (if JDK 21 present)**

Run: `python3 relay-sms/tools/check_merged_manifests.py --self-test`
Expected: PASS.

- [ ] **Step 6: Commit Task 4**

---

### Task 5: 5-Minute Single-Page Setup Wizard, Integration Checker & Redesigned Admin Panel (`admin/`)

**Files:**
- Modify: `admin/src/types.ts`, `admin/src/strings.ts`, `admin/src/logic.ts`, `admin/src/api.ts`, `admin/src/instance_store.ts`, `admin/src/setup_payload.ts`, `admin/src/ui.ts`, `admin/src/styles.css`, `admin/src/main.ts`
- Modify: `admin/tests/api_and_scripts.test.mjs`, `admin/tests/instance_and_setup.test.mjs`, `admin/tests/security_build.test.mjs`, `admin/tests/session_and_logic.test.mjs`

**Interfaces:**
- Consumes: Task 1 `/v2/admin/create-invite` (`ttl_minutes`: `0 | 1..525600`) and `/v2/admin/registry` (`fcm_configured`, `has_push_token`).
- Produces: Single-page 5-Minute Setup Wizard, live Integration Self-Check diagnostic suite (`runIntegrationDiagnostics()`), Invite TTL presets (`60`, `1440`, `10080`, `43200`, `0`), unified `Relay SMS` Setup QR (`in.relaysms.v2` `firebaseAppId` + backward-compatible `senderAppId`/`receiverAppId`).

- [ ] **Step 1: Write failing tests for invite TTL (`0` & `1..525600`), unified `google-services.json` parsing (`in.relaysms.v2`), `fcm_configured`/`has_push_token` parsing, and integration diagnostics in `admin/tests/`**

- [ ] **Step 2: Run `npm --prefix relay-sms/admin test` to verify RED**

Expected: FAIL on new assertions (`validateInviteInput('sender', 'Test', 0)` and `parseGoogleServicesJson` for `in.relaysms.v2`).

- [ ] **Step 3: Implement backend-aligned API/logic/setup updates and full `impeccable` **Operate**-mode UI redesign in `admin/src/`**

- `logic.ts`: update `validateInviteInput` to accept `ttl === 0 || (Number.isInteger(ttl) && ttl >= 1 && ttl <= 525600)`.
- `instance_store.ts` & `setup_payload.ts`: parse `in.relaysms.v2` (falling back to `in.relaysms.v2.sender`/`receiver` or first Android client) from `google-services.json`, store optional unified `appId` alongside legacy fields cleanly.
- `api.ts`: add `checkIntegrationStatus(aal2Token?: string)` calling `probeHealth`, Auth endpoint check, and (when signed in) `/v2/admin/registry` to report Edge reachability, CORS match, Auth readiness, `fcm_configured`, and per-device `has_push_token`.
- `ui.ts`, `strings.ts`, `styles.css`: build the clean **5-Minute Setup Wizard** (clickable Supabase Dashboard `https://supabase.com/dashboard` & Firebase Console `https://console.firebase.google.com` links, drag-and-drop `google-services.json`, 1-command CLI generator, and Live Integration Self-Check panel) plus the redesigned Control Plane (permanent-pairing clarity banner, Invite TTL presets including `Never expire`, unified Setup QR, FCM push readiness badges, Route approval, Audit log). Update `admin/tests/security_build.test.mjs` URL allowlist to explicitly include only `https://supabase.com/dashboard` (and `https://supabase.com/dashboard/project/...` ref prefix check) and `https://console.firebase.google.com` alongside existing Supabase placeholders, keeping zero arbitrary external URLs or secrets in `admin/dist/`.

- [ ] **Step 4: Run `npm --prefix relay-sms/admin run typecheck && npm --prefix relay-sms/admin run build && npm --prefix relay-sms/admin test`**

Expected: PASS (all admin unit, security, CSP/SRI, and build checks green).

- [ ] **Step 5: Verify live rendered `admin/dist/` UI in browser via `/browser` (local preview or built files)**

- [ ] **Step 6: Commit Task 5**

---

### Task 6: All-in-One CLI Setup Wizard (`tools/setup_wizard.mjs`) & Documentation Updates (`docs/`)

**Files:**
- Create: `tools/setup_wizard.mjs`
- Modify: `admin/tests/api_and_scripts.test.mjs` (add CLI arg/config-parsing/secret-scrubbing tests for `tools/setup_wizard.mjs`)
- Modify: `README.md`, `docs/SELF_HOST_GUIDE.md`, `docs/OWNER_CHECKLIST.md`, `THREAT_MODEL.md`, `LIMITATIONS.md`, `docs/DECISIONS.md`

**Interfaces:**
- Produces: `node tools/setup_wizard.mjs [--ref <20-char-ref>] [--origin https://...] [--help]` (interactive single-pass wizard that links Supabase, pushes migrations, sets `ADMIN_ORIGIN` + `FCM_*` secrets via temp 0600 env-file, deploys `relay --no-verify-jwt`, creates + allowlists admin in `relay_private.admins (id)`, checks `/health`, and prints the prefilled `https://<origin>/relay-sms/admin/#c=...` URL).

- [ ] **Step 1: Add failing tests for `tools/setup_wizard.mjs` arg parsing, `google-services.json` + FCM service account extraction, and `#c=` URL assembly in `admin/tests/api_and_scripts.test.mjs`**

- [ ] **Step 2: Run `npm --prefix relay-sms/admin test` to verify RED**

- [ ] **Step 3: Implement `tools/setup_wizard.mjs` (reusing `resolveSupabaseCli`, `sanitizeSecretError`, `promptHidden` patterns cleanly) and update all docs**

Ensure `setup_wizard.mjs` refuses `--password` CLI flags, scrubs secrets from errors, cleans temporary secret files in `finally`, and guides the user cleanly through any manual Supabase Dashboard toggles (Auth Email Sign-ups OFF, TOTP MFA ON). Update `README.md`, `SELF_HOST_GUIDE.md`, `OWNER_CHECKLIST.md`, `THREAT_MODEL.md`, `LIMITATIONS.md`, and `DECISIONS.md` (`D7` unified-app revision, `D11` Always-On & persistent grants), while preserving the `docs/DEPLOY.md` prerequisites assertions required by `tests/regressions.test.mjs`.

- [ ] **Step 4: Run full verification suites**

Run:
- `npm --prefix relay-sms test`
- `npm --prefix relay-sms/admin run typecheck && npm --prefix relay-sms/admin run build && npm --prefix relay-sms/admin test`
- `python3 relay-sms/tools/check_merged_manifests.py --self-test`
- `python3 relay-sms/tools/reference_vectors.py` (if `libsodium` present)
Expected: All executed suites PASS with 0 failures.

- [ ] **Step 5: Commit Task 6**
