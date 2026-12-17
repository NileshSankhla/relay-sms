# Relay SMS — Fossify Messages Native Integration & Multi-Role Cross-Sharing Design

**Date:** 2026-12-17  
**Status:** Design Specification (Approved direction; awaiting builder review)  
**Target Branch:** `feat/fossify-relay`  
**Upstream Base:** `FossifyOrg/Messages` `main` (`875091379bae363284cd7db02a1d5a361c11486c`, Kotlin/XML identical to release `1.10.3`)

---

## 1. Intent & Why

Turn `Relay SMS` (`in.relaysms.v2`) back into an exact, authentic **Fossify Messages** SMS/MMS app with zero standalone UI divergence, while preserving all zero-knowledge Relay SMS v2 security and cross-sharing capabilities strictly inside a dedicated **Relay SMS** overflow menu section:

1. **Exact Fossify Messages everywhere outside Relay:** Keep Fossify's untouched conversations inbox, thread view, MMS/SMS engine, themes, icons, typography, dark/light/custom colors, search, archive, recycle bin, scheduled sends, app lock, and import/export. Anyone who installs the app without setting up Relay gets a complete, working daily SMS app immediately.
2. **Surgical Fossify removals only:**
   - Remove Fossify's unofficial-app / sideloading startup popup (`appLaunched` + `checkAppSideloading()` in `MainActivity.onCreate`).
   - Remove **Purchase Fossify Thank You** (`PurchaseThankYouItem` / `settings_purchase_thank_you_holder`) from Settings (`activity_settings.xml`).
   - Remove Fossify's upstream **About** screen (`org.fossify.commons.activities.AboutActivity` / `startAboutActivity` with Fossify promotion, contributors, and FAQ) and replace the exact same top-right three-dot **About** entry with a custom `RelayAboutActivity` styled like Fossify.
   - Change visible app name / launcher name everywhere to **`Relay SMS`**.
3. **All Relay functionality strictly inside three-dot `Relay SMS`:**
   - Setup, pairing, sender forwarding switches, and receiver live relay/feed live exclusively inside **`Relay SMS`** (`RelaySectionActivity`), styled cleanly with Fossify's native `SimpleActivity` + `org.fossify.commons` views/colors/fonts.
   - Supports Admin-granted **`Sender`**, **`Receiver`**, or **`Both`** access in one setup QR scan—enabling arbitrary multi-device cross-sharing (e.g., 1 phone receiving from 3 devices while forwarding selectively to 2 other devices) with zero backend SQL/crypto schema rewrites.
4. **Future OTA compatibility preserved from Day 1:** Keep `applicationId = "in.relaysms.v2"`, release keystore, monotonic `versionCode`, isolated Relay storage under `noBackupFilesDir` + `AndroidKeystore`, minimal ~4-point hook surface into `org.fossify.messages.*`, and a future-ready update slot on `RelayAboutActivity`.

---

## 2. Constraints, Goals, Non-Goals & Anti-Goals

### Hard Constraints
- **`applicationId`:** `in.relaysms.v2` (must match existing Firebase Android app + GitHub Release signing keystore).
- **Platform:** `minSdk = 34`, `targetSdk = 36`, `compileSdk = 37` (`minorApiLevel = 2`), Java 21 / Kotlin `2.4.20`, AGP `9.4.1`, strict Gradle dependency verification (`gradle/verification-metadata.xml`).
- **Manifest & Security Invariants (`tools/check_merged_manifests.py` + `THREAT_MODEL.md`):**
  - `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, `@xml/network_security_config`.
  - Keep `android.permission.USE_BIOMETRIC` (upstream Fossify removes it with `tools:node="remove"`—must override so Receiver hardware Keystore prompts work).
  - Keep `<uses-feature android:name="android.hardware.telephony" android:required="false" />` and `camera` `required="false"` so Wi-Fi/non-cellular receivers can install cleanly.
  - No `org.fossify.commons.activities.AboutActivity` or debug probe activities in `release` merged manifest.
- **Zero backend / crypto wire-format breaking changes:** Keep existing deployed Supabase SQL schema (`202612120001`), Edge `handler.mjs`, `Protocol.kt`, and `Outbox.kt` 187-byte / E2EE blob guarantees unchanged.

### Non-Goals (Out of Scope Now)
- Implementing the HTTPS APK self-updater / OTA downloader itself (planned future work; only ensure compatibility and a non-promotional `RelayAboutActivity` structure ready for a future "Check for updates" action).
- Intercepting Google Messages RCS (still requires disabling RCS on Sender phones per `OWNER_CHECKLIST.md`).
- Relaying MMS binary media attachments (local MMS still works natively via Fossify; relayed SMS forwarding stays text-SMS-only).

### Anti-Goals
- Never keep or leak Fossify promotion, donate, Thank You, or "unofficial Fossify app" popups.
- Never alter Fossify's inbox, thread screen, settings list (other than removing `PurchaseThankYouItem`), fonts, colors, or launcher icons outside the `Relay SMS` and `About` entries.
- Never lock a `RECEIVER`-only user out of `MainActivity` if they keep Google/Samsung Messages as Default SMS app (`ROLE_SMS`).
- Never allow forwarding loops on a `BOTH` device: relayed SMS received via `ReceiverRuntime` go strictly into the ephemeral Relay live list while active—never inserted into Android `Telephony.Sms` or passed to `RelaySmsHook`.

---

## 3. Architecture & Approaches Considered

### Approach Considered & Rejected: Native `'both'` Role Across SQL, Edge, & `jvm-core`
Rewriting Postgres `installations.role`, `relay_access_control`, `relay_transfer`, Edge Zod schemas, and `core/jvm-core` `Peer` validation to support a single `'both'` identity would invalidate already-deployed Supabase migrations (`gdiappugzohsmnihslzg`), mix background-unattended Sender Keystore keys with `BIOMETRIC_STRONG` Receiver Keystore keys, and bloat the migration surface unnecessarily.

### Selected Approach: Exact Upstream Fossify Fork + Dual-Slot `Both` Identity + Compound Admin QR
1. **Android App (`apps/relay`):** Replace the standalone Compose UI in `apps/relay` with a clean copy of untouched `FossifyOrg/Messages` (`1.10.3` / `main`), keeping only our existing `in.relaysms.v2` runtime engine (`RelaySenderRuntime`, `ReceiverRuntime`, `MessagingService`, `WindowForegroundService`, `RelaySyncWorker`, `RelaySenderFlushWorker`, `Notifications`, `KeystoreWrappers`) wired through minimal, clean integration points:
   - `App.kt` -> initializes `Notifications`, `FirebaseApp`, and active role runtime(s) (`SENDER`, `RECEIVER`, or `BOTH`).
   - `MainActivity.kt` -> removes `appLaunched` + `checkAppSideloading()`; adds `R.id.relay_sms` in `menu_main.xml` launching `RelaySectionActivity`; replaces `launchAbout()` with `RelayAboutActivity`; keeps `MainActivity` openable without exiting (`finish()`) if `ROLE_SMS` is declined or `mode == AppMode.RECEIVER` so Receiver phones can open `⋮ -> Relay SMS` without changing their system Default SMS app.
   - `activity_settings.xml` -> removes `<org.fossify.commons.views.PurchaseThankYouItem ... />`.
   - `SmsReceiver.kt` -> invokes `RelaySmsHook.onSmsPersisted(...)` strictly after Telephony persistence + local Fossify notification.
2. **Role & Multi-Device Cross-Sharing (`core/` + `admin/`):**
   - `RelaySenderRuntime` and `ReceiverRuntime` **already** use completely distinct `AndroidStateStore`, `AndroidCredentialStore`, and `AndroidKeystore` key alias prefixes (`relay_sender_*` vs `relay_*`).
   - Extend `AppMode` in `AndroidRoleStore.kt` to `{ UNCONFIGURED, SENDER, RECEIVER, BOTH }`.
   - Add per-receiver forwarding toggles in `RelayForwardingSettings` + `RelaySenderRuntime.onIncomingSmsPersisted(...)` so a phone sending to 2+ receivers can toggle each destination ON/OFF independently alongside the master toggle.
   - Extend Admin Panel **Enrollment Invites** to offer **`Sender`**, **`Receiver`**, or **`Both`**. Selecting **`Both`** calls existing `/v2/admin/create-invite` twice (`role: 'sender'` and `role: 'receiver'` with the chosen device label) and packs both tokens (`senderInviteToken`, `receiverInviteToken`) into **one** `relaysms://setup#c=...` QR/link (`SetupInvitePayload`). One QR scan inside the phone's **Relay SMS** section automatically enrolls the needed role(s) without modifying Supabase SQL or Edge APIs.

---

## 4. Detailed Component Design

### 4.1 `core/jvm-core` (`InstanceConfig.kt`)
- Extend `SetupInvitePayload` (`v = 1`):
  - `role = "sender"`: `inviteToken` (64-hex) non-empty, `senderInviteToken = null`, `receiverInviteToken = null` (or helper accessors `effectiveSenderInvite()`, `effectiveReceiverInvite()`).
  - `role = "receiver"`: `inviteToken` (64-hex) non-empty.
  - `role = "both"`: `senderInviteToken` (64-hex) and `receiverInviteToken` (64-hex) both required and distinct (`senderInviteToken != receiverInviteToken`); `inviteToken` may be null/omitted in JSON (`role == "both"` payloads omit single `inviteToken` cleanly, or allow helper lookup).
  - Maintain full backward compatibility for existing `role = "sender"` and `role = "receiver"` JSON / `relaysms://setup#c=...` links.

### 4.2 `core/android-core` (`AndroidRoleStore.kt` & `ReceiverRuntime.kt`)
- Add `AppMode.BOTH` to `AppMode` enum (`UNCONFIGURED`, `SENDER`, `RECEIVER`, `BOTH`).
- Keep `ReceiverRuntime` independent of SMS role (`SmsRoleObserver { true }`) and `RelaySenderRuntime` non-biometric so both operate concurrently under `AppMode.BOTH` without keystore or state lock contention.

### 4.3 `admin/` (Admin Panel)
- `types.ts`: Keep `DeviceRole = 'sender' | 'receiver'` (for backend installations & routes) and add `InviteRoleChoice = 'sender' | 'receiver' | 'both'`.
- `logic.ts` & `ui.ts`: Allow selecting `Sender`, `Receiver`, or `Both` in **Enrollment Invites**. When `Both` is selected, `createInvite` runs for `'sender'` and `'receiver'` with the same device label and selected TTL preset, producing one unified Setup QR & copyable `relaysms://setup#c=...` link.
- `setup_payload.ts`: Update `buildSetupBundle` / add `buildMultiRoleSetupBundle(cfg, 'both', { senderInvite, receiverInvite })` emitting compact JSON with `role: "both"`, `senderInviteToken`, `receiverInviteToken`.

### 4.4 Android Runtime Adaptation for `BOTH` & Per-Receiver Forwarding (`apps/relay`)
- **`RelayForwardingSettings.kt`:**
  - Keep existing master `isForwardingEnabled()`, `enabledWatermarkMs`, `simScopeSubId`, `rcsDisabledConfirmed`.
  - Add persisted disabled-receiver set (`KEY_DISABLED_RECEIVERS`, string set of 32-hex `receiverId`s) with `isReceiverForwardingEnabled(receiverId): Boolean` (defaults `true` so newly paired receivers work immediately while master forwarding is ON, and per-device switch lets owner turn individual receivers OFF/ON) and `setReceiverForwardingEnabled(receiverId, enabled)`.
- **`RelaySenderRuntime.kt`:**
  - `initializeApp(context)` activates for `AppMode.SENDER` and `AppMode.BOTH`.
  - Inside `onIncomingSmsPersisted(...)`, filter active ready receivers through `settings.isReceiverForwardingEnabled(receiverId)` so only toggled-ON receivers receive sealed blobs.
- **`RelaySmsHook.kt`, `RelaySenderFlushWorker.kt`, `MessagingService.kt`, `App.kt`:**
  - Accept `AppMode.BOTH` alongside `AppMode.SENDER` / `AppMode.RECEIVER`:
    - `RelaySmsHook` runs on `SENDER || BOTH`.
    - `RelaySenderFlushWorker` runs on `SENDER || BOTH`.
    - `MessagingService.onMessageReceived` runs `handleSenderWake()` on `SENDER`, `handleReceiverWake()` on `RECEIVER`, and both sequentially on `BOTH`.
    - `MessagingService.handleTokenUpdate` registers the single FCM token on whichever slot(s) are enrolled (`SENDER`, `RECEIVER`, or both in `BOTH`).
    - `App.onCreate` runs upstream Fossify startup (`contactsObserver`, `rescheduleAllScheduledMessages`) **plus** initializes `RelaySenderRuntime` (`SENDER`/`BOTH`) and `ReceiverRuntime` + `WindowForegroundService` (`RECEIVER`/`BOTH`).

### 4.5 Native Fossify-Styled UI Screens (`apps/relay`)

All UI screens inherit Fossify's `SimpleActivity` (`org.fossify.messages.activities.SimpleActivity`) using ViewBinding + `org.fossify.commons` views/styles (`getProperBackgroundColor()`, `getProperTextColor()`, `getProperPrimaryColor()`, `setupTopAppBar`, `updateTextColors`) so theme, fonts, dark mode, and accent color stay 100% identical to Fossify Messages.

1. **`MainActivity` & `menu_main.xml` (Fossify untouched + 2 clean menu actions):**
   - `menu_main.xml`: Add **`Relay SMS`** (`@id/relay_sms`), keep **`Recycle bin`**, **`Archived`**, **`Settings`**, and **`About`** (`@id/about`) in exact Fossify order.
   - `MainActivity`:
     - Remove `appLaunched(BuildConfig.APPLICATION_ID)` and `checkAppSideloading()` (no unofficial Fossify dialog).
     - `R.id.relay_sms` opens `RelaySectionActivity`.
     - `R.id.about` opens `RelayAboutActivity`.
     - `loadMessages()` skips auto-prompting `ROLE_SMS` when `AndroidRoleStore.mode() == AppMode.RECEIVER` and `ROLE_SMS` is not held; otherwise prompts cleanly once without closing the app on `RESULT_CANCELED`, and automatically loads conversations in `onResume` whenever `ROLE_SMS` is held.

2. **`RelayAboutActivity` (replaces Fossify About completely):**
   - Toolbar title: `About`, back arrow (`NavigationIcon.Arrow`), matching Fossify Settings/About visuals.
   - Content (zero Fossify promotion/donate/FAQ):
     - App Icon + **`Relay SMS`** + Version (`BuildConfig.VERSION_NAME`).
     - Concise description of end-to-end encrypted SMS relay over self-hosted relay.
     - Future OTA row: **`Check for updates`** (currently shows clean status/note that automatic OTA update checks will connect in a future update + current installed version).
     - **`Open Source License (GPL-3.0)`** row & repository reference (`https://github.com/NileshSankhla/relay-sms`) fulfilling upstream GPLv3 license attribution cleanly without Fossify promotion.

3. **`RelaySectionActivity` (strictly all Relay SMS UX, role-adaptive & simple):**
   - Handles incoming `relaysms://setup#c=...` deep link intents cleanly.
   - **Toolbar overflow (`menu_relay_section.xml`):**
     - `Pair / Manage devices` -> opens `RelayPairActivity` (available once enrolled; in `BOTH` mode, asks whether pairing as Sender or Receiver).
     - `Add second role` -> visible when enrolled as `SENDER`-only or `RECEIVER`-only, allowing upgrading in place to `AppMode.BOTH` via a complementary setup QR/link without wiping existing keys or pairs.
     - `Reset Relay setup` -> explicit confirmation dialog wiping Relay keys/role without touching normal SMS inbox.
   - **State 1 — `UNCONFIGURED` (First-Time Setup) & Partial-Upgrade Recovery:**
     - Clean single card: *"Scan the Setup QR from your Admin Panel or paste the setup link. Your device role (`Sender`, `Receiver`, or `Both`) is assigned automatically."*
     - **`Scan Setup QR`** button (launches `RelayQrScannerActivity`) + **`Paste Setup Link`** input.
     - Once a valid `SetupInvitePayload` is scanned/pasted: displays detected role badge (`Sender` / `Receiver` / `Both`), device display name field, minimal role-specific requirement (`Sender`/`Both`: confirm RCS is off in Google Messages + optional one-tap `Set Default SMS` button if not held; `Receiver`/`Both`: `isStrongBiometricReady` precheck), and **`Finish Setup`** button.
     - **`Both` enrollment sequence & partial-failure resilience (explicit call):** Validate config + both tokens + strong biometric readiness **before** any network call. Always enroll the **Receiver** slot first (`BIOMETRIC_STRONG`), persist `AppMode.RECEIVER`, then enroll the **Sender** slot and promote to `AppMode.BOTH`. If slot 2 fails (e.g., network interruption after slot 1 succeeds, or biometric cancel on Receiver), keep the successfully enrolled slot cleanly and prompt the user to retry the remaining role—never destroying valid already-enrolled keys. An existing `SENDER` or `RECEIVER` phone can also scan a complementary single-role or `Both` setup link to enroll only the missing slot and become `BOTH` without losing existing pairs.
   - **State 2 — `SENDER` (or Sending section in `BOTH`):**
     - Clean header/status line (minimal readiness cue if `ROLE_SMS` missing or 0 receivers paired, with 1-tap `Pair Device` button).
     - Single master **`SMS Relay Sending`** switch (`ON / OFF`). Turning ON prompts the concise privacy disclosure once (every incoming SMS while an active receiver window exists is forwarded).
     - If **1** paired receiver: no extra switches needed (shows target receiver label under master toggle).
     - If **2+** paired receivers: simple list of per-receiver switches (`Send to <Receiver Label>` `[ON/OFF]`), nothing else—clean and minimal (`simScopeSubId` remains `null` = All SIMs by default inside `RelayForwardingSettings` without adding SIM UI clutter).
   - **State 3 — `RECEIVER` (or Receiving section in `BOTH`):**
     - Compact sender selection when paired with **2+** senders (chips / checkable rows for which sender phone(s) to activate; auto-selected when 1 sender is paired; `Pair Device` prompt if 0 senders). Selector & duration lock while `Relay Receiving` is `ON`.
     - Compact duration selector (`5 min`, `15 min`, `1 hr`, `24 hr`, `Always On`).
     - **`Relay Receiving` Start / Stop** switch (preserving strict per-use `0s` `AUTH_BIOMETRIC_STRONG` `singleUseSigningWrapper` per `D4`):
       - Toggling **ON** prompts `BIOMETRIC_STRONG` sequentially for each selected sender (`"Approve relay for <Sender> (i of N)"`) and opens its window, updates `WindowForegroundService`, and triggers sync. If user cancels mid-sequence, any already-opened sender remains visibly active rather than silently dropped.
       - Toggling **OFF** immediately calls `ReceiverRuntime.closeAllWindowsLocally()`, sets notification/feed cleared (`feedModel.clearAll()`), and cancels OTP notification with zero biometric delay; if a single active sender was open, optionally offers one non-blocking signed close notice prompt (`sendSignedClose`).
     - **Live Received Messages list (strictly below the controls):**
       - Visible **only while at least one relay session/window is active**. Shows received SMS cards (sender label, origin number, time, message body, 1-tap OTP copy marked `EXTRA_IS_SENSITIVE`).
       - Enforced across UI, `ReceiverRuntime.syncNow`, and foreground polling: whenever all windows stop or expire so zero active windows remain, **all relayed messages are cleared immediately** and the list disappears.

4. **`RelayPairActivity` & `RelayQrScannerActivity` (bilateral QR pairing & per-peer unpair):**
   - Native `SimpleActivity` XML screens matching Fossify styling.
   - Preserves full 2-step QR exchange + 6-word & numeric safety-code verification + `/v2/pair/confirm` submission (`SenderPairingModel` / `PairingStateModel`), plus slot selector (`Pair to Receive from phone` vs `Pair to Send to phone`) when `mode == AppMode.BOTH`.
   - Includes a compact **"Paired Devices"** section at the bottom (grouped by Sender / Receiver slots in `BOTH` mode) with a confirmed **`Unpair`** action per peer (`RelaySenderRuntime.unpair` / `ReceiverRuntime.unpairPeer` + clearing cleared sender's feed) so removing one peer in multi-device cross-sharing never requires resetting everything.

---

## 5. Verification, Manifest Security & Documentation Plan

- **`tools/check_merged_manifests.py`:**
  - Update allowlists for the clean upstream Fossify `org.fossify.messages.*` activities/receivers/services/file-provider (`MainActivity`, `ThreadActivity`, `NewConversationActivity`, `SettingsActivity`, `ManageBlockedKeywordsActivity`, `ArchivedConversationsActivity`, `RecycleBinConversationsActivity`, `ConversationDetailsActivity`, `VCardViewerActivity`, `SplashActivity` + the 19 exact `.activities.SplashActivity.*` color-icon `<activity-alias>` entries, `org.fossify.commons.activities.CustomizationActivity`, `org.fossify.commons.activities.ManageBlockedNumbersActivity`, Fossify `SmsReceiver`/`MmsReceiver`/`HeadlessSmsSendService`/`TransactionService`/alarm receivers) alongside `in.relaysms.v2.*` components (`RelaySectionActivity`, `RelayPairActivity`, `RelayQrScannerActivity`, `RelayAboutActivity`, `MessagingService`, `WindowForegroundService`, `RelaySyncWorker`, `RelaySenderFlushWorker`).
  - Keep strict rejection of `org.fossify.commons.activities.AboutActivity`, debug probe activities (`RelayProbeActivity`, `K1EnrollmentProbeActivity`, `T2HostedProbeActivity`), `allowBackup="true"`, `usesCleartextTraffic="true"`, `minSdkVersion < 34`, or unexpected permissions/components.
- **Automated Tests:**
  - `core/jvm-core` unit tests for `SetupInvitePayload` (`sender`, `receiver`, `both`, error cases).
  - `apps/relay` unit tests for `AppMode.BOTH`, per-receiver forwarding toggles in `RelayForwardingSettings`, `shouldPromptSmsRoleOnLaunch`, and clearing received feed when relay stops/expires.
  - `admin` TypeScript tests (`admin/tests/`) covering `InviteRoleChoice = 'both'`, compound setup bundle serialization, and Admin UI invite issuance.
  - `tools/check_merged_manifests.py --self-test`, `npm test`, `npm --prefix admin run typecheck && npm --prefix admin run build && npm --prefix admin test`, `python3 tools/reference_vectors.py`.
- **Docs & Notice:**
  - Update `NOTICE`, `README.md`, `docs/SELF_HOST_GUIDE.md`, `docs/OWNER_CHECKLIST.md`, `docs/DECISIONS.md`, and `THREAT_MODEL.md` to match the Fossify-integrated app and `Both` cross-sharing role.

---

## 6. Design Calls Settled During Builder Review

1. **Sequential `BIOMETRIC_STRONG` per sender for `N >= 2` receivers (`D4` intact):** Keep `singleUseSigningWrapper` single-use per `CryptoObject` (`0s` auth); sequential labeled prompts on multi-sender `ON`, instant local close + full feed wipe with zero biometric prompt on `OFF`, and locked sender/duration controls while `Receiving` is `ON`.
2. **Fail-safe `Both` enrollment & in-place second-role upgrade:** Pre-validate both tokens + biometric hardware first, enroll Receiver before Sender, retain whichever slot succeeded on partial failure, and let `SENDER` or `RECEIVER` devices enroll the missing slot later without wiping keys or pairs.
3. **Per-peer `Unpair` inside `RelayPairActivity`:** Keep `RelaySectionActivity` uncluttered while exposing per-peer `Unpair` (grouped by slot in `BOTH` mode) in `RelayPairActivity`.
4. **Dual-SIM filter omitted from minimal Sender UI:** Retain `simScopeSubId` (`null` = All SIMs) inside `RelayForwardingSettings` + `RelaySenderRuntime` without adding SIM picker UI clutter.
