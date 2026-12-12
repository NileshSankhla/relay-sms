# Relay SMS v2 Unified App, Reliable Relay & 5-Minute Setup Redesign

**Date:** 2026-12-12  
**Status:** Finalized (Pending Owner Approval)

---

## 1. Intent & Why

Turn Relay SMS from a fragmented two-app prototype (with an invasive Fossify Messages fork warning, silent background forwarding failures, confusing 1440-minute limits, and multi-doc setup friction) into a cohesive, authentic, end-to-end reliable product:

1. **One standalone Android app** (`Relay SMS`) installed on both phones, with an authentic Material 3 Compose UI and zero Fossify dependencies or popups.
2. **Full Default SMS replacement in Sender mode** (`ROLE_SMS`) so incoming SMS arrive directly and reliably while the phone remains a clean daily SMS client.
3. **Bulletproof SMS forwarding** that never silently drops texts—fixing the RAM-only window persistence bug, slow cold-sync timeouts, single-message overwrite bug, and adding **Always On (Forever)** continuous relay alongside **Timed Consent Windows** (`5m`, `15m`, `1h`, `24h`).
4. **5-Minute Single-Page Guided Setup + Upgraded Admin Control Plane** with live integration diagnostics, clear permanent-pairing vs. invite-expiry semantics, and a single-command CLI deployment/bootstrap helper.

---

## 2. Root Causes Found in the Current Codebase

| Symptom Reported | Verified Root Cause in Current Code |
|---|---|
| Fossify "not official / corrupt version" popup every launch | `apps/sender` extends `org.fossify.commons.FossifyApp` (`App.kt`) and `BaseSimpleActivity` (`SimpleActivity.kt`), triggering `org.fossify:commons` sideload/signature checks (`sideloaded_app`) under package `in.relaysms.v2.sender`. |
| Relay did not forward SMS after linking & pairing | 1) `Protocol.active` (`core/jvm-core/.../Protocol.kt:51`) keeps open windows **in RAM only** while `RelaySenderRuntime.syncAndFlushNow` immediately `ack`-deletes the `window` blob from Supabase. Any Android process restart/Doze kill wipes the active window permanently.<br>2) `RelayForwardingSettings.forwardingEnabled` defaults to `false` inside an overflow menu.<br>3) `onIncomingSmsPersisted` only grants a `3,000 ms` timeout (`CompletableFuture.get`) to `syncControlsAndWindowsOnly()` while `HttpsControlApi` uses 5s connect + 5s read timeouts per call—dropping SMS whenever cold sync exceeds 3s or FCM push secrets are absent.<br>4) Receiver `OneShotOtpModel` stores only one `current` message, overwriting earlier SMS if multiple texts arrive in a window. |
| "1440 min limit" confusion & short forwarding lifespan | Admin invites are capped at `1440` min (`admin/src/logic.ts:50`, `handler.mjs:18`) while consent windows cap at `15 min` (`ReceiverWindows.kt:7`, `Protocol.kt:247`) and sessions at `30 min` (`ReceiverWindows.kt:6`), with no continuous "Always On" mode. |
| Fragmented setup & broken Admin actions | Setup is scattered across 4 markdown docs, GitHub Actions (`deploy-instance.yml:134` has a `user_id` vs `id` column bug on `relay_private.admins`), and `tools/bootstrap_admin.mjs`. |

---

## 3. Goals, Non-Goals & Anti-Goals

### Goals
- **Single standalone APK (`in.relaysms.v2`)** supporting first-run selection of **Sender Mode** or **Receiver Mode**, with zero Fossify code or popups.
- **Full Material 3 Default SMS client** in Sender mode (conversations list, thread view, send/reply via `SmsManager`, search, delete/mark-read, dual-SIM support, `HeadlessSmsSendService`, `SENDTO` handling) plus a first-class **Relay** navigation tab and live status banner.
- **Reliable multi-SMS forwarding** across process restarts and reboots, supporting **both** Timed Windows (`5m`, `15m`, `1h`, `24h`) and **Always On (Forever)** continuous relay, and displaying all messages relayed in a window/session on Receiver.
- **5-minute single-page Guided Setup + Integration Checker + modern Admin Panel** (`admin/`), plus an interactive all-in-one CLI setup helper (`tools/setup_wizard.mjs`).
- **Maintain end-to-end encryption & zero-knowledge server guarantees:** `Ed25519` signed + `X25519 crypto_box_seal` sealed blobs; Supabase stores zero plaintext SMS or private keys; Admin Panel keeps auth tokens and invites strictly in browser RAM.

### Non-Goals / Out of Scope
- Bypassing Google Messages **RCS** at the OS level (Android does not pass encrypted RCS chats to `ROLE_SMS`; onboarding clearly checks/reminds the owner to disable RCS on the Sender phone).
- MMS attachment media forwarding (text SMS + multi-part SMS bodies remain the relayed payload; `MmsReceiver` / `PushReceiver` stubs stay present solely as required by Android `ROLE_SMS` eligibility).
- Cloud-hosted multi-tenant SaaS accounts (still 100% self-hosted on the owner's Supabase + Firebase + GitHub Pages).

### Anti-Goals
- Never keep or work around Fossify `commons` libraries; delete the Fossify dependency entirely.
- Never silently drop incoming SMS when forwarding is enabled and a window/Always-On grant is valid.
- Never leak `sb_secret_`, FCM service-account keys, JWTs, or device credentials into browser `localStorage` or QR payloads.

---

## 4. Approaches Considered & Selected Architecture

### Approach A (Rejected): Patch Fossify Sender + Keep 2 Separate APKs
- *Pros:* Preserves Receiver's zero-SMS-permission manifest (`D7`).
- *Cons:* Keeps legacy XML/ViewBinding Fossify UI, risks future upstream `commons` quirks, forces installing/maintaining 2 separate apps and 2 Firebase Android app IDs, and leaves Sender relay controls bolted onto a third-party messenger.

### Approach B (Selected): Unified Pure-Compose Standalone App (`apps/relay`) + Shared `core` + Upgraded `admin` & `backend`
- *Pros:* Eliminates Fossify completely; delivers one cohesive, authentic `Relay SMS` app for both phones; registers a single Firebase Android app (`in.relaysms.v2`); lets us design the Default SMS Inbox + Relay Controls + Receiver Feed around a unified Material 3 design system; simplifies CI/release to one signed APK.
- *Trade-off (Explicitly Accepted):* Because one APK must support `ROLE_SMS` in Sender mode, the unified APK declares SMS permissions in `AndroidManifest.xml`. When configured in **Receiver mode**, the app never requests runtime SMS permissions, never requests `ROLE_SMS`, and disables/ignores `RelaySmsHook` (`role == "receiver"`), trading manifest-level permission isolation (`DECISIONS.md` D7) for single-app simplicity.

---

## 5. System Design

### 5.1 Unified Android Application (`apps/relay`, replacing `apps/sender` & `apps/receiver`)
- **Application ID & Branding:** `in.relaysms.v2`, app name `Relay SMS`, pure Kotlin + Jetpack Compose + Material 3, minSdk `34`, targetSdk `36`.
- **Dependencies:** Reuse verified dependencies already in `gradle/verification-metadata.xml` (`compose-bom`, `material3`, `room`, `work-runtime-ktx`, `firebase-messaging`, `camera-*`, `zxing`, `lifecycle-*`, `fragment`, and `org.fossify:mmslib` strictly for Android MMS PDU/transport — zero `org.fossify:commons`, zero `FossifyApp`/`BaseSimpleActivity`, zero `eventbus`).
- **Mode Selection & Role Isolation (`AndroidRoleStore`):**
  - On first run (or via Setup QR `relaysms://setup#c=...`), device mode is initialized as either **`SENDER`** or **`RECEIVER`** (setup QR pre-selects the invited role automatically; user can also reset/switch role via an explicit "Reset & Switch Role" confirmation that wipes keys/state).
  - **Manifest `ROLE_SMS` components** (`SmsReceiver` for `SMS_DELIVER`, `PushReceiver`/`MmsReceiver` minimal stubs for `WAP_PUSH_DELIVER`, `HeadlessSmsSendService` for `RESPOND_VIA_MESSAGE`, `ComposeSmsActivity` for `SENDTO`) only execute SMS forwarding when `mode == SENDER` and `RelayForwardingSettings` is enabled.
- **Unified Runtime Config (`InstanceConfig`):**
  - Uses one `firebaseAppId` for `in.relaysms.v2` (`SetupInvitePayload` keeps backward-compatible field parsing while preferring `firebaseAppId`).
  - `AndroidInstanceConfigStore` handles config persistence in `noBackupFilesDir` and dynamic `FirebaseApp.initializeApp(...)`.

### 5.2 Sender Mode UX & Default SMS Engine (`apps/relay/.../sender/`)
- **Navigation (Bottom Bar):**
  1. **Messages** (Conversations list: contact lookup via `ContactsContract`, unread badge, search bar, thread preview, quick **Relay Status Bar** pinned at the top showing `Always On` / `Window Open (mm:ss)` / `Ready (Waiting for Receiver)` / `Action Needed`).
  2. **Relay** (Dedicated control panel: master **Enable SMS Relay** switch, **Always-On / Timed** indicator, SIM filter `All SIMs / SIM 1 / SIM 2`, paired receivers with live window state, **Test & Sync Now** button, forwarded count).
  3. **Pair** (Bilateral QR pairing flow: display Sender QR, scan Receiver reply QR, compare 6-word + digit safety code, confirm & link via Admin Panel).
  4. **Setup & Diagnostics** (Live readiness checklist: Default SMS Role ✓/Fix, Notifications ✓/Fix, Battery Unrestricted ✓/Open Settings, Automatic Time ✓, RCS Reminder, Relay `/health` ✓, FCM Push Token ✓).
- **Thread & Compose Screens:**
  - Read SMS and MMS conversations/threads from `android.provider.Telephony.Sms`, `Telephony.Mms`, and `Threads` (`ContentResolver` + Room cache) with zero `org.fossify` UI code.
  - Send SMS using `SmsManager.getSmsManagerForSubscriptionId(subId)` with multipart support (`divideMessage` / `sendMultipartTextMessage`), sent/delivered `PendingIntent` receivers updating `Telephony.Sms`, mark-as-read, and delete message/thread.
  - Download and persist incoming local MMS/group chats (`WAP_PUSH_DELIVER` via `org.fossify:mmslib` transport) into `Telephony.Mms` so daily Sender messaging never silently drops group chats or MMS locally (relay forwarding remains text-SMS-only).
- **Keystore Policy (Sender):**
  - Identity signing + X25519 box keys wrapped under hardware-backed AES-GCM without `AUTH_BIOMETRIC_STRONG` gating so background forwarding runs smoothly while locked.

### 5.3 Receiver Mode UX & Multi-SMS Feed (`apps/relay/.../receiver/`)
- **Navigation (Bottom Bar):**
  1. **Messages Feed** (Replaces single-slot `OneShotOtpModel` with Keystore-encrypted `RelayedFeedModel` holding up to `50` relayed messages across app restarts/reboots during an active session: each card shows sender label, SMS origin address, received time, full body, auto-extracted verification code chip with 1-tap **Copy**, `24h` auto-expiry or **Clear All** / auto-clear on turning off Always On or closing window, and `FLAG_SECURE` screen protection).
  2. **Windows** (Per paired Sender: **Timed Windows** `5 min`, `15 min`, `1 hr`, `24 hr`, **AND** an **`Always On (Forever)`** toggle switch. Shows live countdown or `Always On · Active`, plus `Sender Acknowledged ✓` / `Waiting for Sender Sync` badge, and 1-tap immediate **Close / Pause** without biometric prompt).
  3. **Pair** (Scan Sender QR, show Reply QR, compare 6-word + digit safety code, submit confirmation).
  4. **Status & Health** (Relay `/health`, FCM Push status, biometric Keystore health, manual Sync Now, Re-pair/Reset).
- **Biometric & Window Auth Policy:**
  - Opening a Timed Window (`5m`–`24h`) or enabling **Always On (Forever)** uses Receiver's `BIOMETRIC_STRONG` hardware Keystore signing key (`setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)`).
  - Closing locally (`Pause / Turn Off Always-On`) executes immediately without requiring biometric auth, then optionally sends a best-effort signed close notice.

### 5.4 Reliable Relay Protocol & Persistence Fixes (`core/jvm-core` + `backend`)
1. **Persist Active Grants Across Process Death & Reboots (`Protocol.kt`):**
   - Persist active windows and Always-On grants in `StateStore` (`grant-active/<receiverId>` containing `grantId:seq:issued:expiry:kindFlag:closedGen`).
   - Reload persisted grants automatically during `Protocol` init.
   - **Pause vs. Destroy on Clock/Role Anomalies (`Protocol.observe`):**
     - For **Always-On grants (`type = 3`)**: pause forwarding cleanly while `AUTO_TIME` is off, `ROLE_SMS` is temporarily lost, or an NTP/NITZ `clock_jump` (`> 2s`) occurs—retaining the persisted grant across reboots and drift so forwarding resumes automatically once preconditions recover (purging only on explicit close, `peer_revoked`, or key/storage corruption).
     - For **Timed Windows (`type = 1`, `5m`–`24h`)**: validate `c.wall < expiry` and retain across normal process restarts; pause if `AUTO_TIME`/`ROLE_SMS` fails until recovered or expired.
   - **Freshness Check (`Protocol.checkWindow`):** Keep `seq > high` + `cutoff` replay protection and `expiry > c.wall` for timed grants; skip the `±120s` `issued` wall-clock rejection on `type = 3` (Always-On) and relax timed grant acceptance to the server's `30 min` mailbox window TTL so delayed cold-syncs never discard and `ack`-delete valid grants.
2. **Protocol Support for Long Windows & Always-On (`Protocol.kt`, `ReceiverWindows.kt`, `ReceiverModels.kt`):**
   - Keep **187-byte sealed control envelope** (`74`-byte inner payload) so `backend/supabase/migrations/202612070003_transfer.sql` and `handler.mjs` blob-size invariants (`187` bytes) require zero risky schema changes:
     - `type = 1`: Timed window open (`expiry - issued` in `1 .. 86_400_000` ms, supporting `5m`, `15m`, `1h`, `24h`).
     - `type = 2`: Signed close (`expiry == issued`).
     - `type = 3`: **Always-On (Forever)** grant (`expiry == MAX_TIME - 1`; valid continuously until closed by `type = 2` or `control` `close`/`peer_revoked`).
   - Raise `ConsentStateModel` session bounds so `5m`, `15m`, `1h`, `24h` windows and `Always On` can be opened cleanly without hitting a 30-minute hard ceiling.
3. **Transit Message TTL & Zero-Drop Incoming SMS Pipeline (`Outbox.kt`, `RelaySenderRuntime.kt`, `backend/`):**
   - Increase `MessageBuilder` default transit lifetime from `5m` to **`15m`** (matching `MAX_MSG_LIFETIME_MS`) and bump Supabase `mailbox` `kind = 'msg'` retention/fetch TTL from `15m` to **`60m`** (`202612120001_invite_and_deploy_fixes.sql`), plus `sent_ids` dedupe retention from `2h` to `3h` so dedupe always outlives transit TTL.
   - When `SmsReceiver` receives an SMS (`SMS_DELIVER`) in Sender mode with forwarding ON:
     - If an active Timed Window or Always-On grant is already persisted locally, `Outbox.capture()` seals and queues the message immediately in milliseconds (`WorkManager` expedited flush + direct background send).
     - If no active grant is currently cached locally, use up to `7,000 ms` inside `goAsync()` to sync `/v2/mailbox/list` + `/fetch` and enqueue `RelaySenderFlushWorker.enqueueExpedited` so slow cold-syncs don't fail at 3s.
     - Once **Always On** is received once, `type = 3` persists across restarts and reboots—needing zero network round-trip to check window status before sealing and sending any incoming SMS.
4. **Reliable Multi-SMS Delivery & Foreground Sync:**
   - Replace `OneShotOtpModel` with Keystore-encrypted `RelayedFeedModel` (persisted via `AndroidStateStore` / Keystore AES-GCM, up to `50` items, `24h` per-message TTL, wiped on Clear All, window close, or Always-On turn-off).
   - `WindowForegroundService` runs whenever any Timed Window **or** Always-On mode is active, polling every `15s` while a Timed Window is open and every `60s` (alongside instant FCM wakes and `WorkManager` retry) in Always-On mode so delayed FCM never drops an SMS.

### 5.5 Backend & Database Updates (`backend/`)
- **Invite Expiry & Transit TTL (`handler.mjs` + migration `202612120001_invite_and_deploy_fixes.sql`):**
  - Update `create-invite` Zod schema in `handler.mjs` to allow `ttl_minutes` from `1` up to `525600` (1 year) or `0` (non-expiring / `9999-12-31T23:59:59Z`), with default `10080` (7 days).
  - Increase `mailbox` `kind = 'msg'` retention/fetch TTL from `15 minutes` to `60 minutes` and `sent_ids` dedupe retention from `2 hours` to `3 hours` so delayed FCM never drops messages while dedupe still outlives all blob TTLs.
  - Fix `.github/workflows/deploy-instance.yml:134` column bug (`relay_private.admins (user_id)` → `relay_private.admins (id)`).
- **Admin Integration Diagnostic Field (Optional read-only metadata in `/v2/admin/registry`):**
  - Include `fcm_configured: boolean` and `has_push_token: boolean` per installation (never exposing tokens!) in `/v2/admin/registry` so the Admin Panel Integration Checker can verify **without guessing** whether Firebase Cloud Messaging secrets (`FCM_PROJECT_ID`, `FCM_CLIENT_EMAIL`, `FCM_PRIVATE_KEY`) are active on Edge and whether each phone has registered its FCM wake token!

### 5.6 Redesigned 5-Minute Setup Wizard & Admin Panel (`admin/` + `tools/`)
- **Single-Page 5-Minute Guided Onboarding (`admin/`):**
  - Clean, intentional operational design (`impeccable` mode: **Operate** — dark obsidian/slate surface, crisp contrast, monospace IDs, clear visual step indicators):
  - **Guided Setup View (accessible pre-login & from header "Setup Wizard"):**
    1. **Supabase Connection:** Direct clickable links to Supabase project Dashboard (`API Keys`, `Auth → Email Provider`, `Auth → MFA`), inputs for Project URL (`https://<ref>.supabase.co`) and Publishable Key (`sb_publishable_...`), with instant live format + `/health` check.
    2. **Firebase Config:** Direct link to Firebase Console + drag-and-drop `google-services.json` dropzone (extracting `projectId`, `senderId`, `apiKey`, and `in.relaysms.v2` `appId` strictly in browser RAM).
    3. **1-Command Deploy & Admin Provisioning:** Automatically generates the exact copyable command (`node tools/setup_wizard.mjs --ref <ref>`) and explains in 3 bullets what it does (migrations, Edge function, `ADMIN_ORIGIN`, FCM secrets, admin account, `#c=` bookmark link).
    4. **Live Integration Check Panel:** One button runs & visualizes:
       - Edge Reachability (`GET /functions/v1/relay/health` + `ADMIN_ORIGIN` CORS check)
       - Supabase Auth (`POST /auth/v1/token` & `GET /auth/v1/user` reachable)
       - Admin Allowlist & `aal2` MFA (`/v2/admin/registry` 200 OK)
       - Edge FCM Secrets (`fcm_configured: true`) & Device Push Token status (`has_push_token: true`)
  - **Upgraded Admin Control Plane (post-login):**
    - Clear explanation banner: *"Paired devices stay linked forever. Invites only unlock initial device setup."*
    - **Enrollment Invites:** Select Role (`Sender` / `Receiver`), Label, Expiry Preset (`1h`, `24h`, `7 days`, `30 days`, `Never expire`), and display clean one-scan **Setup QR** (`relaysms://setup#c=...`) with copyable link.
    - **Devices & Routes:** Visual pairing status (`Enrolled` → `Push Ready` → `Paired` → `Route Active Forever`), 1-click Approve Route, Close Remote Window, Unpair, Revoke, and Audit Log.
- **All-in-One Local CLI Setup Wizard (`tools/setup_wizard.mjs`):**
  - Interactive single-command setup script (`node tools/setup_wizard.mjs`) that walks the user through:
    1. Checking prerequisites (`node`, `supabase` CLI login).
    2. Prompting once for Supabase Project Ref, DB Password (hidden), Admin Origin (`https://<user>.github.io`), path to `google-services.json` & FCM service-account JSON, and Admin Email + Password (hidden).
    3. Executing `supabase link`, `supabase db push`, setting `ADMIN_ORIGIN` + `FCM_*` secrets, deploying `relay` Edge function (`--no-verify-jwt`), creating + allowlisting admin in `relay_private.admins`, verifying live `/health`, and printing the ready-to-open `#c=` setup URL.

---

## 6. Verification & Testing Plan

- **Backend & SQL:** `npm test` (`tests/*.test.mjs` with PGlite covering new invite TTLs, `fcm_configured` / `has_push_token` flags without token leaks, and existing security/rate-limit invariants).
- **Admin Panel & CLI Tools:** `npm --prefix admin run typecheck`, `npm --prefix admin run build`, `npm --prefix admin test` (including `setup_wizard.mjs` arg/config tests and Integration Checker UI/API tests), plus live browser verification via `/browser`.
- **Core & Android:**
  - `core/jvm-core` unit tests covering persistent active grants across `Protocol` restarts/reboots, `type = 3` Always-On grants, `24h` timed grants, and multi-SMS `RelayedFeedModel`.
  - Android Gradle build (`assembleDebug` / `assembleRelease` / `lint` when JDK 21 is present, plus CI `ci.yml` / `release.yml` updated for the unified `:relay` app module and `tools/check_merged_manifests.py`).
- **Docs & Decision Log:** Update `README.md`, `docs/SELF_HOST_GUIDE.md`, `docs/OWNER_CHECKLIST.md`, `docs/THREAT_MODEL.md`, and `docs/DECISIONS.md` (recording unified app trade-off and Always-On mode cleanly).
