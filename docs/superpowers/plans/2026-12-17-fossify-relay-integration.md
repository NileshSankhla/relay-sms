# Relay SMS — Fossify Messages Native Integration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Rebuild `apps/relay` (`in.relaysms.v2`) directly onto untouched latest `FossifyOrg/Messages` (`1.10.3` / `main`) so the entire daily SMS app is 100% Fossify Messages, while moving all Relay SMS setup, cross-sharing (`Sender`, `Receiver`, `Both`), per-device forwarding switches, and ephemeral received feed strictly inside the three-dot `Relay SMS` menu item and replacing the Fossify `About` page with a clean Fossify-themed custom About page.

**Architecture:** We split the implementation into five self-contained tasks: (1) `core/` support for `AppMode.BOTH` and dual-invite `SetupInvitePayload`, (2) `admin/` Support for `Sender`/`Receiver`/`Both` invites bundled into one setup QR, (3) cloning upstream `FossifyOrg/Messages` cleanly into `apps/relay` with the four surgical edits (app name `Relay SMS`, removing unofficial-app check & `PurchaseThankYouItem`, wiring `Relay SMS` + custom `About` menu entries, and attaching `RelaySmsHook`), (4) `AppMode.BOTH` + per-receiver toggles + Fossify-themed `SimpleActivity` XML screens (`RelaySectionActivity`, `RelayPairActivity`, `RelayQrScannerActivity`, `RelayAboutActivity`) + tests, and (5) manifest security checker updates + verification + docs.

**Tech Stack:** Upstream `FossifyOrg/Messages` (Kotlin 2.4.20, AndroidX ViewBinding/XML, `org.fossify:commons:7.1.3`, `org.fossify:mmslib:1.0.1`, Room 2.8.5 KSP, EventBus 3.3.1), `:jvm-core` & `:android-core` (AndroidKeystore AES-GCM, `lazysodium-android`, CameraX, ZXing, WorkManager, Firebase Messaging), TypeScript / `esbuild` / Node 22 (`admin/`), Python 3 (`tools/check_merged_manifests.py`).

**Spec:** `docs/superpowers/specs/2026-12-17-fossify-relay-integration-design.md`

## Global Constraints

- Single APK `applicationId = "in.relaysms.v2"`, visible app name `Relay SMS` across every locale (`app_name` and `app_launcher_name`), `minSdk = 34`, `targetSdk = 36`, `compileSdk = 37` (`minorApiLevel = 2`), Java 21 / Kotlin `2.4.20`.
- Reuse Gradle dependencies already pinned in `gradle/verification-metadata.xml` (`org.fossify:commons:7.1.3`, `org.fossify:mmslib:1.0.1`, `org.fossify:IndicatorFastScroll:4524cd0b61`, `org.greenrobot:eventbus:3.3.1`, `androidx.room:room-*:2.8.5`, `androidx.constraintlayout:constraintlayout:2.2.2`, `androidx.swiperefreshlayout:swiperefreshlayout:1.2.0`, `com.googlecode.ez-vcard:ez-vcard:0.12.2`, `org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0`, Firebase/WorkManager/CameraX/ZXing) so `--dependency-verification=strict` passes unchanged.
- Zero `appLaunched` / `checkAppSideloading()` unofficial-app dialog; zero `<org.fossify.commons.views.PurchaseThankYouItem>` in Settings; zero Fossify promotion/donate links in About (`org.fossify.commons.activities.AboutActivity` forbidden).
- Preserve `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, `@xml/network_security_config`, and `android.permission.USE_BIOMETRIC` (overriding upstream Fossify's `tools:node="remove"`).
- Keep Supabase SQL schema, Edge `handler.mjs`, `Protocol.kt`, `Outbox.kt`, and `0s` `AUTH_BIOMETRIC_STRONG` `singleUseSigningWrapper` invariants unchanged.
- Never write relayed messages received from peers into Android `Telephony.Sms` (prevents cross-sharing forwarding loops).
- Note on host toolchain: `java`/`gradle` is not installed locally in this environment (`node`, `npm`, `python3`, `gh` are available), so Kotlin/Gradle code is verified locally via structural checks, Python/Node suites, and compiled/tested via GitHub Actions CI (`ci.yml`).

## Review Focus

- **Receiver-only phone never trapped by Default SMS prompt:** When `AndroidRoleStore.mode() == AppMode.RECEIVER` (or user declines `ROLE_SMS` on fresh launch), `MainActivity` must stay usable so `⋮ -> Relay SMS` opens freely instead of calling `finish()` or trapping the user. (Pinned in Task 3 & tested in Task 4.)
- **`Both` partial-enrollment recovery without losing burned invites:** Pre-validate both tokens + `InstanceConfig` + strong biometric before calling `/v2/enroll`; enroll Receiver (`BIOMETRIC_STRONG`) before Sender; retain whichever role succeeded on failure and allow upgrading `SENDER` or `RECEIVER` to `BOTH` cleanly without wiping keys or pairings. (Pinned in Task 4.)
- **Zero forwarding loop in `Both` cross-sharing:** Relayed texts saved by `ReceiverRuntime` go strictly to encrypted `RelayedFeedStore` (`RelaySectionActivity` feed), never to `Telephony.Sms` or `RelaySmsHook`. (Pinned in Task 3 & Task 4.)
- **Full feed auto-clear whenever Receiver relay stops or expires:** Toggling `Relay Receiving` OFF immediately closes all local grants (`closeAllWindowsLocally`) and wipes `RelayedFeedModel` + notification without biometric delay; background window expiry pruning (`syncNow` / foreground tick) also clears the feed once zero windows remain active. (Pinned in Task 4.)
- **`USE_BIOMETRIC` not stripped by manifest merger & Launcher Icon aliases intact:** Override Fossify's `tools:node="remove"` on `USE_BIOMETRIC`, and allowlist the 19 exact upstream `.activities.SplashActivity.*` aliases in `tools/check_merged_manifests.py` while rejecting `org.fossify.commons.activities.AboutActivity` and probe activities. (Pinned in Task 3 & Task 5.)

---

### Task 1: Multi-Role Core Support (`core/jvm-core` & `core/android-core`)

**Files:**
- Modify: `core/jvm-core/src/main/kotlin/relay/InstanceConfig.kt:168-335`
- Modify: `core/android-core/src/main/kotlin/in/relaysms/v2/config/AndroidRoleStore.kt:9-60`
- Test: `core/jvm-core/src/test/kotlin/relay/InstanceConfigTest.kt`
- Create: `core/android-core/src/test/kotlin/in/relaysms/v2/config/AndroidRoleStoreLogicTest.kt`

**Interfaces:**
- Produces:
  - `data class SetupInvitePayload(val version: Int = 1, val role: String, val instanceConfig: InstanceConfig, val inviteToken: String = "", val senderInviteToken: String? = null, val receiverInviteToken: String? = null)` with `fun effectiveSenderInvite(): String?`, `fun effectiveReceiverInvite(): String?`, `fun isBothRole(): Boolean = role == "both"`, preserving `SetupInvitePayload.parse(rawInput, expectedRole = null)` and `toCompactJson()` / `toSetupUri()` backward compatibility for `"sender"` and `"receiver"`.
  - `enum class AppMode { UNCONFIGURED, SENDER, RECEIVER, BOTH }` with helpers `fun AppMode.includesSender(): Boolean`, `fun AppMode.includesReceiver(): Boolean`, `fun AppMode.withAddedRole(added: AppMode): AppMode`.

- [ ] **Step 1: Write failing tests in `InstanceConfigTest.kt` and `AndroidRoleStoreLogicTest.kt`**

Add tests in `core/jvm-core/src/test/kotlin/relay/InstanceConfigTest.kt`:
- `setupInviteRoundTripsBothRoleCompoundTokens()`: construct/parse `role = "both"` with distinct 64-hex `senderInviteToken` and `receiverInviteToken`, round-trip through `toCompactJson()` and `toSetupUri()`, assert `effectiveSenderInvite()` and `effectiveReceiverInvite()` match and `isBothRole()` is `true`.
- `setupParserRejectsBothWithMissingOrDuplicateTokens()`: verify `SetupConfigException(SetupErrorKind.INVALID_INVITE, ...)` when either token is missing/invalid or `senderInviteToken == receiverInviteToken`.
- Add unit test assertions in `AndroidRoleStoreLogicTest.kt` for `AppMode.BOTH` string parsing, `includesSender()`, `includesReceiver()`, and `withAddedRole()` transitions (`UNCONFIGURED + SENDER -> SENDER`, `SENDER + RECEIVER -> BOTH`, `RECEIVER + SENDER -> BOTH`).

- [ ] **Step 2: Run reference checks / note test syntax**

Verify all imports match `org.junit.Assert.*` and Kotlin 2.4.20 syntax cleanly (if `gradle` present, run `gradle :jvm-core:test`).

- [ ] **Step 3: Implement `SetupInvitePayload` `'both'` support and `AppMode.BOTH`**

In `core/jvm-core/src/main/kotlin/relay/InstanceConfig.kt`:
- Allow `role in setOf("sender", "receiver", "both")`.
- For `"sender"` / `"receiver"`: validate `inviteToken` matches 64-hex, omit optional dual fields unless set.
- For `"both"`: validate `senderInviteToken` & `receiverInviteToken` both match 64-hex and differ; serialize `"senderInviteToken"` and `"receiverInviteToken"` cleanly without requiring `"inviteToken"`.
- In `effectiveSenderInvite()` / `effectiveReceiverInvite()`: return `inviteToken` when single role matches, or `senderInviteToken`/`receiverInviteToken` when `"both"`.

In `core/android-core/src/main/kotlin/in/relaysms/v2/config/AndroidRoleStore.kt`:
- Add `BOTH` to `AppMode` and add `includesSender()`, `includesReceiver()`, and `withAddedRole(added: AppMode)` methods (pure functions cleanly unit-testable on JVM too).

- [ ] **Step 4: Commit Task 1**

```bash
git add core/jvm-core/src/main/kotlin/relay/InstanceConfig.kt core/jvm-core/src/test/kotlin/relay/InstanceConfigTest.kt core/android-core/src/main/kotlin/in/relaysms/v2/config/AndroidRoleStore.kt core/android-core/src/test/kotlin/in/relaysms/v2/config/AndroidRoleStoreLogicTest.kt
git commit -m "feat(core): add AppMode.BOTH and dual-invite SetupInvitePayload support"
```

---

### Task 2: Admin Panel `Both` Enrollment Invites & Setup QR (`admin/`)

**Files:**
- Modify: `admin/src/types.ts`
- Modify: `admin/src/logic.ts`
- Modify: `admin/src/setup_payload.ts`
- Modify: `admin/src/strings.ts`
- Modify: `admin/src/ui.ts`
- Modify: `admin/tests/` (inspect exact test file names in `admin/tests/` first)

**Interfaces:**
- Consumes: `SetupInvitePayload` compound JSON contract from Task 1 (`v: 1, role: 'both', relayUrl, supabaseUrl, supabasePublishableKey, firebaseApiKey, firebaseAppId, firebaseSenderId, firebaseProjectId, senderInviteToken, receiverInviteToken`).
- Produces:
  - `export type InviteRoleChoice = DeviceRole | 'both'`
  - `export type InviteBundleTokens = string | { sender: string; receiver: string }`
  - `buildSetupBundle(cfg: RuntimeConfig, role: InviteRoleChoice, inviteOrPair: InviteBundleTokens): SetupBundle | null`

- [ ] **Step 1: Add failing tests in `admin/tests/` for `both` role invite validation and compound QR payload**

Add tests verifying:
- `validateInviteInput('both', 'My Phone', 10080)` returns `{ ok: true, role: 'both', label: 'My Phone', ttlMinutes: 10080 }`.
- `buildSetupBundle(cfg, 'both', { sender: 'a'.repeat(64), receiver: 'b'.repeat(64) })` produces valid JSON (`role === 'both'`, `senderInviteToken`, `receiverInviteToken`, `firebaseAppId`), encodes cleanly via `encodeQrCode(bundle.json)`, and returns `null` if tokens are identical or malformed.

- [ ] **Step 2: Run `npm --prefix admin test` to verify failure**

Run: `npm --prefix admin test`
Expected: FAIL (`validateInviteInput` rejects `'both'`, `buildSetupBundle` does not handle `'both'`).

- [ ] **Step 3: Implement `InviteRoleChoice = 'both'` across `admin/src/`**

- `types.ts`: Add `InviteRoleChoice = DeviceRole | 'both'`; extend `IssuedInvite` so `role: InviteRoleChoice`, `invite: string` (primary/display), optional `senderInvite?: string`, `receiverInvite?: string`.
- `logic.ts`: Accept `'both'` in `validateInviteInput` and format role badges cleanly.
- `setup_payload.ts`: Update `resolveFirebaseAppIdForRole` / `hasFirebaseForRole` and `buildSetupBundle` to support `role: InviteRoleChoice` and `{ sender, receiver }` token pairs cleanly.
- `strings.ts` & `ui.ts`: Add `"Both (Sender + Receiver)"` `<option value="both">` in Enrollment Invites; when submitted with `'both'`, issue `{ role: 'sender', label, ttl_minutes }` and `{ role: 'receiver', label, ttl_minutes }` via existing `this.api.createInvite`, store both in `IssuedInvite`, render both fallback tokens + **one** Setup QR + `relaysms://setup#c=...` link cleanly.

- [ ] **Step 4: Run Admin typecheck, build, and tests**

Run: `npm --prefix admin run typecheck && npm --prefix admin run build && npm --prefix admin test`
Expected: PASS (0 TS errors, clean Vite/esbuild bundle with SRI, all unit tests passing).

- [ ] **Step 5: Commit Task 2**

---

### Task 3: Clone Exact Latest Fossify Messages into `apps/relay` with Minimal Hooks

**Files:**
- Replace UI/Fossify sources in `apps/relay/src/main/` from clean upstream `FossifyOrg/Messages` (`875091379bae363284cd7db02a1d5a361c11486c` / `1.10.3`)
- Preserve all `apps/relay/src/main/kotlin/in/relaysms/v2/` engine files (`crypto/`, `receiver/`, `sender/`, `MessagingService.kt`) + `apps/relay/src/probe/` + `apps/relay/src/main/res/xml/network_security_config.xml` + `data_extraction_rules.xml` + `backup_rules.xml`
- Modify: `apps/relay/build.gradle.kts`, `apps/relay/proguard-rules.pro`
- Modify: `apps/relay/src/main/AndroidManifest.xml`
- Modify: `apps/relay/src/main/res/values/donottranslate.xml`, `res/values/strings.xml`, `res/values*/strings.xml` (app name **`Relay SMS`** everywhere)
- Modify: `apps/relay/src/main/res/layout/activity_settings.xml` (remove `PurchaseThankYouItem` lines 73-76)
- Modify: `apps/relay/src/main/res/menu/menu_main.xml` (add `R.id.relay_sms`, keep `R.id.about`)
- Modify: `apps/relay/src/main/kotlin/org/fossify/messages/App.kt` (wire active Relay runtime initialization)
- Modify: `apps/relay/src/main/kotlin/org/fossify/messages/activities/MainActivity.kt` (remove `appLaunched` + `checkAppSideloading()`, route `R.id.relay_sms` -> `RelaySectionActivity`, route `R.id.about` -> `RelayAboutActivity`, preserve usability when `ROLE_SMS` declined or `RECEIVER` mode)
- Modify: `apps/relay/src/main/kotlin/org/fossify/messages/receivers/SmsReceiver.kt` (invoke `RelaySmsHook.onSmsPersisted` strictly after local SMS persistence + notification)

- [ ] **Step 1: Snapshot our preserved `in.relaysms.v2` files & backup/security XMLs, copy clean upstream `FossifyOrg/Messages` `app/` sources into `apps/relay/`, and update `build.gradle.kts`**

- Keep our existing `in.relaysms.v2.*` runtime/crypto/hook files and `apps/relay/src/probe/` + `apps/relay/src/test/` + `apps/relay/src/androidTest/` + `res/xml/network_security_config.xml` + `res/xml/data_extraction_rules.xml` + `res/xml/backup_rules.xml`.
- Replace `org/fossify/messages/**` and upstream Fossify `res/` cleanly from upstream `FossifyOrg/Messages` (`875091379bae363284cd7db02a1d5a361c11486c`), removing old Compose-only `SenderScreens.kt`, `ReceiverScreens.kt`, `OnboardingScreens.kt`, `RelayTheme.kt`, `MainActivity.kt` (`in.relaysms.v2`), `ComposeSmsActivity.kt` (Fossify's `NewConversationActivity` handles `SENDTO`/`SEND`), `TelephonyRepository.kt` (Fossify handles telephony), `SmsDispatch.kt` (only keep `SmsDispatch.kt` if needed or replace tests for Fossify hook — keep only clean `RelaySmsHook` + shared helpers!).
- Configure `apps/relay/build.gradle.kts` with exact dependencies already in `gradle/verification-metadata.xml` (`fossify:commons:7.1.3`, `mmslib:1.0.1`, `IndicatorFastScroll:4524cd0b61`, `eventbus:3.3.1`, `room-*:2.8.5`, `constraintlayout:2.2.2`, `swiperefreshlayout:1.2.0`, `ez-vcard:0.12.2`, `kotlinx-serialization-json:1.11.0`, `firebase-messaging:26.0.2`, `work-runtime-ktx:2.12.0`, `camerax:1.4.2`, `zxing:3.5.3`, `kotlin-serialization` & `ksp` plugins, `viewBinding = true`, `minSdk = 34`, `targetSdk = 36`, `compileSdk = release(37) { minorApiLevel = 2 }`, `applicationId = "in.relaysms.v2"`, `namespace = "org.fossify.messages"`).

- [ ] **Step 2: Apply exact upstream Fossify modifications (app name, removals, manifest security, minimal hooks)**

- Override `app_name` and `app_launcher_name` to `Relay SMS` in `values/donottranslate.xml` and `values/strings.xml`, and strip `app_launcher_name` translations across `values-*/strings.xml` so the app name is always `Relay SMS`.
- Delete `<org.fossify.commons.views.PurchaseThankYouItem ... />` from `res/layout/activity_settings.xml`.
- In `MainActivity.kt`: remove `appLaunched(BuildConfig.APPLICATION_ID)` and `if (checkAppSideloading()) { return }`; wire `R.id.relay_sms` -> `RelaySectionActivity` and `R.id.about` -> `RelayAboutActivity`; skip auto-prompting `ROLE_SMS` if `AndroidRoleStore(this).mode() == AppMode.RECEIVER`, do not call `finish()` if `MAKE_DEFAULT_APP_REQUEST` is declined (`resultCode != RESULT_OK`), and auto-load messages on `onResume()` if `ROLE_SMS` becomes held.
- In `App.kt` & `SmsReceiver.kt`: keep all Fossify startup & SMS delivery intact, calling `RelayRuntimeBootstrap.initialize(this)` in `App.onCreate` and `RelaySmsHook.onSmsPersisted(context, address, body, subscriptionId, date)` after `context.showReceivedMessageNotification(...)` in `SmsReceiver.handleMessageSync`.
- In `AndroidManifest.xml`: keep upstream Fossify components + 19 `SplashActivity.*` icon aliases, remove `org.fossify.commons.activities.AboutActivity`, remove `tools:node="remove"` on `USE_BIOMETRIC`, enforce `allowBackup="false"`, `usesCleartextTraffic="false"`, `@xml/network_security_config`, `telephony` `required="false"`, add `INTERNET`, `ACCESS_NETWORK_STATE`, `CAMERA`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_REMOTE_MESSAGING`, declare `RelaySectionActivity` (with `relaysms://setup` deep link), `RelayPairActivity`, `RelayQrScannerActivity`, `RelayAboutActivity`, `MessagingService`, `WindowForegroundService`, and check `@xml/backup_rules` / `@xml/data_extraction_rules` preserve zero backup of `noBackupFilesDir`.

- [ ] **Step 3: Commit Task 3 (alongside Task 4 or self-contained stub-free build target)**

---

### Task 4: Multi-Role Runtime, Per-Device Forwarding, Native Fossify XML Screens & Tests (`apps/relay`)

**Files:**
- Modify: `apps/relay/src/main/kotlin/in/relaysms/v2/sender/RelayForwardingSettings.kt`
- Modify: `apps/relay/src/main/kotlin/in/relaysms/v2/sender/RelaySenderRuntime.kt`
- Modify: `apps/relay/src/main/kotlin/in/relaysms/v2/sender/RelaySmsHook.kt`
- Modify: `apps/relay/src/main/kotlin/in/relaysms/v2/sender/RelaySenderFlushWorker.kt`
- Modify: `apps/relay/src/main/kotlin/in/relaysms/v2/MessagingService.kt`
- Modify: `core/android-core/src/main/kotlin/in/relaysms/v2/receiver/ReceiverRuntime.kt` (ensure pruning/expiry clears feed when 0 active windows remain)
- Modify: `apps/relay/src/main/kotlin/in/relaysms/v2/crypto/KeystoreWrappers.kt` (update `RoleResetHelper` cleanly)
- Create: `apps/relay/src/main/kotlin/in/relaysms/v2/ui/RelayRuntimeBootstrap.kt`
- Create: `apps/relay/src/main/kotlin/in/relaysms/v2/ui/RelaySectionActivity.kt` & `res/layout/activity_relay_section.xml`, `res/menu/menu_relay_section.xml`, `res/layout/item_relay_receiver_toggle.xml`, `res/layout/item_relay_feed_message.xml`
- Create: `apps/relay/src/main/kotlin/in/relaysms/v2/ui/RelayPairActivity.kt` & `res/layout/activity_relay_pair.xml`, `res/layout/item_relay_paired_peer.xml`
- Create: `apps/relay/src/main/kotlin/in/relaysms/v2/ui/RelayQrScannerActivity.kt` & `res/layout/activity_relay_qr_scanner.xml`
- Create: `apps/relay/src/main/kotlin/in/relaysms/v2/ui/RelayAboutActivity.kt` & `res/layout/activity_relay_about.xml`
- Modify: `apps/relay/src/probe/kotlin/in/relaysms/v2/*` (keep debug probes compiling cleanly)
- Modify: `apps/relay/src/test/kotlin/in/relaysms/v2/RelayAppLogicTest.kt` & `apps/relay/src/androidTest/kotlin/in/relaysms/v2/RelayAppInstrumentedTest.kt`

**Interfaces:**
- Produces:
  - `RelayForwardingSettings.isReceiverForwardingEnabled(receiverId: String): Boolean` (default `true`) and `setReceiverForwardingEnabled(receiverId: String, enabled: Boolean)`
  - `RelayRuntimeBootstrap.initialize(context: Context)` (called from `org.fossify.messages.App.onCreate`)
  - `RelaySectionActivity`, `RelayPairActivity`, `RelayQrScannerActivity`, `RelayAboutActivity` (all extending `org.fossify.messages.activities.SimpleActivity`)

- [ ] **Step 1: Write unit & logic tests for `AppMode.BOTH`, per-receiver forwarding filter, receiver stop/expiry feed clearing, and `MainActivity` SMS role prompt decision**

Update `apps/relay/src/test/kotlin/in/relaysms/v2/RelayAppLogicTest.kt` with failing assertions covering:
- `RelaySmsHook` eligibility across `AppMode.UNCONFIGURED` (`false`), `RECEIVER` (`false`), `SENDER` (`true`), `BOTH` (`true`).
- Per-receiver toggle filtering (`receiver1` ON, `receiver2` OFF -> only `receiver1` eligible).
- `shouldPromptSmsRoleOnLaunch(AppMode.RECEIVER, hasRole = false) == false` vs `true` for `UNCONFIGURED`/`SENDER`/`BOTH`.
- `shouldClearReceiverFeedWhenInactive(activeWindowsCount = 0) == true`.

- [ ] **Step 2: Implement multi-role & per-receiver forwarding updates in `RelaySenderRuntime`, `RelayForwardingSettings`, `MessagingService`, `ReceiverRuntime`, and `RoleResetHelper`**

- `RelayForwardingSettings`: persist `disabled_receivers` StringSet (`isReceiverForwardingEnabled`, `setReceiverForwardingEnabled`).
- `RelaySenderRuntime`: accept `AppMode.SENDER || AppMode.BOTH` in `initializeApp` and filter `readyIds` by `settings.isReceiverForwardingEnabled(receiverId)` inside `onIncomingSmsPersisted`.
- `RelaySmsHook` & `RelaySenderFlushWorker`: allow `AppMode.SENDER || AppMode.BOTH`.
- `MessagingService`: dispatch `BOTH` wakes to both `handleSenderWake()` and `handleReceiverWake()`, and register new FCM tokens on all enrolled slots (`SENDER`, `RECEIVER`, or both in `BOTH`).
- `ReceiverRuntime`: whenever `syncNow()` / foreground polling detects 0 open windows (`consentSnapshot().openCount == 0` when feed is non-empty after window expiry/close), clear `feedModel` & cancel notification cleanly.
- `RelaySectionActivity` + `RelayPairActivity` + `RelayQrScannerActivity` + `RelayAboutActivity`: build clean Fossify-themed XML screens implementing exact user spec (`UNCONFIGURED` setup + fail-safe `Both` enrollment + in-place role upgrade; `SENDER` single/per-device switches; `RECEIVER` sender chips + duration + sequential `BIOMETRIC_STRONG` start/stop + live auto-clearing received SMS list; `BOTH` combined view; `RelayPairActivity` bilateral QR + per-peer Unpair; `RelayAboutActivity` custom GPL-3.0 + future OTA placeholder with zero Fossify promotion).

- [ ] **Step 3: Commit Task 4**

---

### Task 5: Manifest Checker, CI/Workflow Alignment, Docs & Whole-Repo Verification

**Files:**
- Modify: `tools/check_merged_manifests.py`
- Modify: `tools/t2_synthetic_sender.mjs` (if component/UI text changes affect E2E harness, align cleanly)
- Modify: `NOTICE`, `README.md`, `docs/SELF_HOST_GUIDE.md`, `docs/OWNER_CHECKLIST.md`, `docs/DECISIONS.md`, `THREAT_MODEL.md`

**Interfaces:**
- Produces verified `tools/check_merged_manifests.py` enforcing package `in.relaysms.v2`, `minSdkVersion >= 34`, `allowBackup="false"`, `usesCleartextTraffic="false"`, `USE_BIOMETRIC`, allowed Fossify + Relay components + 19 `SplashActivity.*` aliases, and forbidding `AboutActivity` / probe leaks.

- [ ] **Step 1: Update `tools/check_merged_manifests.py` & self-test fixtures**

Allowlist exact upstream Fossify `org.fossify.messages.*` + `org.fossify.commons.activities.CustomizationActivity`/`ManageBlockedNumbersActivity` + 19 `.activities.SplashActivity.*` aliases + `in.relaysms.v2.ui.*` / `MessagingService` / `WindowForegroundService`, while adding negative self-test assertions for `org.fossify.commons.activities.AboutActivity`, disallowed `<activity-alias>`, `allowBackup="true"`, `usesCleartextTraffic="true"`, probe activities, and stripped `USE_BIOMETRIC`.

- [ ] **Step 2: Run local test suites & checkers**

Run:
- `python3 tools/check_merged_manifests.py --self-test`
- `python3 tools/reference_vectors.py`
- `npm test`
- `npm --prefix admin run typecheck && npm --prefix admin run build && npm --prefix admin test`
Expected: All pass cleanly (`0` failures).

- [ ] **Step 3: Update documentation (`NOTICE`, `README.md`, `docs/SELF_HOST_GUIDE.md`, `docs/OWNER_CHECKLIST.md`, `docs/DECISIONS.md`, `THREAT_MODEL.md`) & verify cleanly**

Document exact upstream `FossifyOrg/Messages` commit/tag (`1.10.3` / `875091379bae363284cd7db02a1d5a361c11486c`), `Sender`/`Receiver`/`Both` setup, per-receiver switches, receiver auto-clearing feed, future OTA update design rules, and manifest guarantees.

- [ ] **Step 4: Commit Task 5 & perform final whole-branch review**
