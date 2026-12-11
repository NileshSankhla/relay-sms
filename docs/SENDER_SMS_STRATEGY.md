# Sender SMS App Strategy (Stage 4b Deliverable K5 — For Owner Decision Before Stage 4c)

## 1. Context & Constraints

Under the Relay SMS v2 Master Spec (decisions `D7`, `D10`, `M5`), the **Sender** (`in.relaysms.v2.sender`, deployed to enrolled sender devices) must be able to hold Android's default SMS role (`ROLE_SMS`) and handle everyday telephony reliably: SMS/MMS persistence in Android's system Telephony database, message notifications, conversation compose/reply, and standard MMS. Meanwhile, quarantined v1 code must **never** be reused, all forwarding security logic remains in `:jvm-core` and `:android-core`, and `:receiver` (`in.relaysms.v2.receiver`) stays a separate APK with **zero** SMS permissions or components (`K3`).

## 2. Options Compared

| Option | Persistence, MMS, Compose & Notifications | Diff Size & Auditability | Security & Failure Modes | Verdict |
| --- | --- | --- | --- | --- |
| **A. Pinned Fork of Upstream Fossify Messages + Narrow Hook (Recommended)** | Full, mature SMS/MMS persistence, MMS WAP/APN handling, notifications, threads, compose & reply out of the box. | **Very small, localized patch set**: one narrow hook in incoming SMS handling + Application/WorkManager wiring to `:android-core` + Pairing/Status screens + brand/ID swap. | Easy to diff against upstream pinned tag; relay logic stays isolated behind `MessageBuilder` / `Outbox` / `AndroidClockAndRole`. Relay failure never disrupts local SMS saving/notification. | **Recommended** |
| **B. Minimal Custom Default SMS App Built From Scratch** | Must implement `SmsDeliverReceiver`, `WapPushDeliverReceiver`, `HeadlessSmsSendService`, `SmsProvider`/`MmsProvider` writes, multipart PDUs, dual-SIM subId routing, MMS downloading, notifications, and compose UI from zero. | Entire app is custom (~5k–15k+ LOC of error-prone Telephony/carrier/MMS UI & PDU logic). | High probability of silently dropping family SMS/MMS edge cases (dual-SIM carrier handling, OTP shortcodes, carrier MMS, Android 14+ foreground/broadcast rules). | **Not Recommended** |
| **C. Non-Default `RECEIVE_SMS` / `NotificationListenerService` Sidecar** | Cannot hold `ROLE_SMS`. | Small, but breaks core security/product invariants. | Fails `D10` (`RoleObserver` role-loss contract), bypasses system Telephony role visibility, fragile under Samsung One UI battery optimization, and notification reading over-exposes unrelated apps. | **Rejected** |

## 3. Recommended Architecture (Clean Fossify Fork — Zero v1 Reuse)

1. Start from a clean, **pinned commit** of upstream `FossifyOrg/Messages` (verified commit hash + checksum/signed tag recorded in `docs/DEPENDENCIES.md` before Stage 4c begins). **Zero** files or git commits from quarantined v1 are carried over.
2. Add `:jvm-core` and `:android-core` as cleanly bounded library dependencies of the `:sender` application module.
3. Insert **one narrow receive-path hook** inside Fossify's incoming-SMS handler (`SmsReceiver`) *after* normal Telephony persistence or alongside notification dispatch:
   - Reads only the received `(address, body)` in memory at that instant; passes to `MessageBuilder.build(...)` + `Outbox.flush(...)` only when `Protocol` holds an unclosed, unexpired, clock-valid, role-valid window grant.
   - Failure or relay downtime never blocks writing the SMS to `content://sms` or displaying the normal notification.
4. Add only minimal Relay v2 screens inside `:sender`: enrollment/status indicator, bilateral QR pairing screen, window-active status banner, and diagnostic fail-closed state view.

## 4. License, Diff Size & Maintenance Implications

- **License (GPL-3.0-or-later)**: Upstream Fossify Messages is licensed under `GPL-3.0-or-later`. Because `:sender` links `:jvm-core` and `:android-core` into the same Android APK, **any distributed `:sender` APK (even side-loaded onto family phones or released on GitHub) triggers copyleft distribution duties**: this repository must retain `LICENSE` (`GPL-3.0`), include a `NOTICE` attributing FossifyOrg with an exact changelog, and publish complete corresponding source code and build instructions for `:sender`, `:android-core`, and `:jvm-core`. Note that the standalone `:receiver` APK and `supabase/` relay Edge functions do not compile against Fossify code and remain cleanly separable under their own compatible license headers.
- **Diff Size & Review**: Target a **< 15-file patch footprint** against upstream Fossify (`SmsReceiver` hook, `AndroidManifest.xml` merge rules, Gradle module dependency wiring, Relay status/pairing Activities, strings/app IDs). Security reviewers inspect `git diff <pinned-upstream-commit>..HEAD` cleanly without auditing an entire SMS client from scratch.
- **Merging Upstream Updates**: Keep a read-only `upstream` remote pointing at `FossifyOrg/Messages`. When pulling upstream security/bugfixes, rebase or merge our isolated patch commits onto the new **pinned upstream commit**, audit the full diff against upstream, verify `tools/check_merged_manifests.py` + R8 + synthetic SMS tests pass, and update the pinned commit hash in `docs/DEPENDENCIES.md`.

## 5. RCS / Google Messages Impact & Rollback Plan

- **What Breaks With RCS / Google Messages**: Android grants `ROLE_SMS` to only one app at a time. While `:sender` is the default SMS app on sender phones, **RCS chats ("Google Jibe") do not work** through Fossify Messages (Fossify supports standard SMS/MMS only). Worse, if RCS remains toggled **ON** in Google Messages before switching `ROLE_SMS`, remote senders still using Google Messages may continue routing messages via RCS (stored only in Google Messages' cloud queue/app, invisible to Telephony and `:sender`). **Mandatory onboarding step**: disable **"RCS chats"** in Google Messages settings (or deregister phone number from Jibe) on sender devices *before* switching default SMS app so contacts fall back cleanly to carrier SMS/MMS.
- **Lossless Rollback Plan**: Standard SMS and MMS received or sent by Fossify Messages are persisted directly into Android's shared system **Telephony ContentProvider** (`content://sms`, `content://mms`, `content://mms-sms`), not inside a closed proprietary app database. To revert to Google Messages or Samsung Messages at any time:
  1. Open **Settings → Apps → Choose default apps → SMS app** and select Google Messages / Samsung Messages.
  2. Loss of `ROLE_SMS` immediately closes active Relay v2 windows (`Protocol.observe` -> `close windows`, deletes unsent `:sender` outbox entries via `Outbox` rule `Q2b`).
  3. All normal SMS/MMS history received while `:sender` was active remains immediately visible in the restored default SMS app; users may optionally re-enable RCS chats afterwards.
  4. Note: any local Relay v2 logs/state in `noBackupFilesDir` only track relay pairing/grants/sealed blobs (never plaintext SMS history) and can be cleared safely on uninstall.

## 6. Stage 4b Decision Status (D2 Plan Only)

- **Decision K5 / D2 (Approved — Plan Only for Stage 4c)**: Owner approved **Option A** (clean pinned-commit fork of upstream `FossifyOrg/Messages` under GPL-3.0 + narrow `SmsReceiver` hook + mandatory "disable RCS chats first" onboarding step) as the design plan for Stage 4c. No Fossify fork source code is added in Stage 4b.
