# Relay SMS

Consent-first, self-hosted, end-to-end sealed SMS relay for Android 14+ (`API 34+`).

> **Current Verification Verdict: NO-GO for unattended daily use or production deployment.**  
> Relay SMS v2 passes unit, cryptographic vector, PostgreSQL concurrency/isolation, Android R8 build/runtime-Firebase, and static admin panel tests, but **physical multi-device cellular & OEM background testing remains incomplete**. Read [`LIMITATIONS.md`](LIMITATIONS.md), [`THREAT_MODEL.md`](THREAT_MODEL.md), and [`docs/PUBLISHING.md`](docs/PUBLISHING.md) before relying on it.

---

## Responsible Use & Consent Guarantee

Relay SMS is built explicitly for consenting family or self-owned devices to share verification codes and SMS during intentionally opened windows—never covert surveillance:

1. **One Standalone App (`in.relaysms.v2`):** Install the same `Relay SMS` APK (`apps/relay/`, built directly on `FossifyOrg/Messages` `1.10.3` using `SimpleActivity` XML + ViewBinding, Room, and EventBus) on every phone. The main screen works immediately as a clean SMS/MMS app; open the **three-dot menu -> Relay SMS** (`RelaySectionActivity`) and scan an Admin Setup QR (or paste a `relaysms://setup#c=...` link) for **Sender**, **Receiver**, or **Both (Sender + Receiver)** mode—or upgrade a single-role phone later via **Add second role**. Upstream sideloading checks, `PurchaseThankYouItem`, and unused Commons screens (`AboutActivity`, `DonationActivity`, `FAQActivity`, `ContributorsActivity`, `LicenseActivity`) are stripped, and the **About** menu opens a custom GPL-3.0 `RelayAboutActivity`.
2. **Bilateral In-Person Pairing & Cross-Sharing:** Sender and receiver slots exchange QR codes face-to-face (`Pair / Manage devices`), compare identical 6-word + digit safety codes, pin public keys locally, and wait for explicit admin route approval. Phones enrolled as **Both** can cross-share bidirectionally across two or more devices while never pairing a slot with itself and with **zero forwarding loops** (received relayed SMS stay inside the Keystore-encrypted feed and never re-enter `SmsReceiver` or Telephony). Once approved, paired devices stay linked permanently across restarts and reboots until explicitly unpaired or revoked.
3. **Receiver-Gated Timed Windows, Always-On & Auto-Clearing Feed:** Receiver unlocks its `BIOMETRIC_STRONG` AndroidKeystore signing key to open **Timed Consent Windows** (`5m`, `15m`, `1h`, `24h`) or **Always On** continuous forwarding for one or more paired senders. A persistent `remoteMessaging` foreground indicator stays visible while any window or Always On is active, with one-tap **Relay Receiving** switch-off (clears local grants and the receiver feed immediately without requiring a biometric prompt). The Keystore-encrypted **Received Messages** feed (`FLAG_SECURE`, up to 50 items / 24h) is shown only while a window is open and **auto-clears** when all windows expire, close locally, or sync finds zero open windows.
4. **Sender Ownership & Per-Receiver Toggles:** Sender mode provides full Fossify Messages SMS/MMS functionality (conversations, threads, compose/reply, search, dual-SIM, archive/recycle bin, scheduled messages, blocked keywords/numbers). Inside **Relay SMS -> SMS Relay Sending**, toggling forwarding on shows an explicit consent disclosure; when paired with multiple receivers, individual **Send to &lt;Receiver&gt;** toggles let you pause or enable forwarding per receiver independently. Every incoming carrier SMS newer than activation is forwarded to enabled receivers with active grants without hidden content filtering.

---

## How It Works

```mermaid
flowchart LR
    SMS["Incoming Carrier SMS<br/>(Default SMS App + Local Telephony DB)"] --> Hook["Sender Relay Hook<br/>(Watermark, SIM Scope, Persisted Grant / 7s Cold Sync)"]
    Hook -- "Valid receiver-signed grant (Timed or Always On)" --> Seal["Ed25519 Sign +<br/>X25519 crypto_box_seal"]
    Seal -- "Sealed Blob Only (0x02 || box)" --> Relay["Self-Hosted Supabase<br/>Edge + Forced-RLS Postgres"]
    Relay -- "Opaque Push Wake { w: '1' }" --> FCM["Firebase Cloud Messaging"]
    FCM -. "Wakes Receiver Sync" .-> Sync["Receiver Verify +<br/>Inclusive Grant Ledger Check"]
    Relay -- "Fetch Ciphertext + Controls" --> Sync
    Sync -- "Keystore AES-GCM Feed<br/>(FLAG_SECURE, up to 50 items / 24h)" --> UI["Receiver Feed & OTP Copy"]
    Admin["5-Minute Guided Admin Panel<br/>(aal2 MFA, RAM Session)"] -. "Invites, Route Approval,<br/>Revoke / Close Controls" .-> Relay
```

1. **No keys on the server:** Supabase stores only device credential digests, route confirmations, and short-lived sealed blobs (`60m` messages / `30m` window and ack signals, `3h` dedupe retention). FCM carries only `{ w: "1" }`.
2. **No instance secrets in release APKs:** The unified APK initializes Supabase, relay URLs, and `FirebaseApp` (`FirebaseOptions`) dynamically at first run via an Admin Panel **Setup QR** (`relaysms://setup#c=...`).

---

## 5-Minute Quick Start

1. **Create Supabase + Firebase projects:** Create an empty Supabase project (Email Sign-ups **OFF**, TOTP MFA **ON**) and a Firebase project with one Android app (`in.relaysms.v2`), downloading `google-services.json` and a service-account JSON key (`~/.secrets/fcm-sa.json`).
2. **Run the all-in-one CLI wizard (or GitHub Actions):** From the repo root, run `node tools/setup_wizard.mjs` (or follow the guided **Setup Wizard** in your Admin Panel) to link Supabase, push migrations, upload `ADMIN_ORIGIN` + `FCM_*` Edge secrets, deploy `relay`, create & allowlist your admin account, probe `/health`, and print your `#c=` Admin Panel link. See [`docs/SELF_HOST_GUIDE.md`](docs/SELF_HOST_GUIDE.md).
3. **Verify & enroll phones:** Open the `#c=` link, sign in with TOTP (`aal2`), run the **Live Integration Check**, issue **Sender**, **Receiver**, or **Both** Setup QRs (invites only unlock initial onboarding—devices stay paired forever), turn **OFF** RCS chats in Google Messages on Sender phones, install `relaysms-*.apk` on each phone, open **⋮ -> Relay SMS** to enroll, pair in person (`Pair / Manage devices`), approve the route, and open a Timed Window or **Always On**.

---

## Screenshots & Demo (Owner To Fill After Stage 7)

| Screen | Placeholder |
| --- | --- |
| Receiver — Relayed Feed & Consent Windows | `<!-- OWNER: add redacted screenshot docs/images/receiver-consent.png after Stage 7 physical test -->` |
| Sender — Fossify Messages Inbox & Relay SMS Section | `<!-- OWNER: add redacted screenshot docs/images/sender-forwarding.png after Stage 7 physical test -->` |
| Admin Panel — 5-Minute Setup Wizard, Diagnostics & Routes | `<!-- OWNER: add redacted screenshot docs/images/admin-panel.png after Stage 7 physical test -->` |

---

## Security Model Summary

- **Cryptography:** `Ed25519` signatures with domain separators (`relaysms/v2/msg\0`, `relaysms/v2/window\0`, `relaysms/v2/ack\0`), `BLAKE2b-256` (`relaysms/v2/fp\0`) peer fingerprints, `X25519` `crypto_box_seal` (verified across Kotlin `lazysodium` and independent Python `libsodium` vectors in [`fixtures/wire-v2.json`](fixtures/wire-v2.json)).
- **Hardware Keystore:** Receiver signing key uses `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)` (requiring a fresh `BIOMETRIC_STRONG` fingerprint prompt on every window open, extend, Always-On enable, and signed close; local close needs none; permanently invalidated on new biometrics); decryption box key, sender keys, and the receiver's 50-item feed wrap under hardware-backed AES-GCM (`noBackupFilesDir`) with dual-HWM monotonic state integrity.
- **Role-Isolated Runtime Behavior:** In Receiver-only mode, `RelaySectionActivity`, `RelayPairActivity`, and `RelayQrScannerActivity` enforce `FLAG_SECURE`, notifications stay generic (`"Relayed SMS ready"`), copied codes use `EXTRA_IS_SENSITIVE`, `MainActivity` skips prompting for `ROLE_SMS` and hides the compose FAB, and `RelaySmsHook` never activates (`AppMode.includesSender()` gate). In `Both` mode, `FLAG_SECURE` stays active on Relay UI screens and relayed messages never enter `SmsReceiver` or Android Telephony, preventing forwarding loops.
- **Relay Hardening:** Forced RLS on all `relay_private.*` tables, `SECURITY DEFINER` RPCs, `200`-row cap per recipient, `60m` message TTL (`30m` window/ack), `3h` dedupe retention, per-actor isolated rate limits, and `ADMIN_ORIGIN` strict CORS.

---

## Architecture & Docs Map

- [`docs/SELF_HOST_GUIDE.md`](docs/SELF_HOST_GUIDE.md) — 5-minute step-by-step self-hosting & phone setup guide
- [`docs/OWNER_CHECKLIST.md`](docs/OWNER_CHECKLIST.md) — End-to-end owner verification checklist for physical hardware
- [`THREAT_MODEL.md`](THREAT_MODEL.md) — Assets, trust boundaries, controls, and residual risks
- [`LIMITATIONS.md`](LIMITATIONS.md) — Honest security boundaries, RCS/OEM constraints, and unverified hardware scope
- [`docs/PROTOCOL.md`](docs/PROTOCOL.md) & [`docs/API.md`](docs/API.md) — Wire format, state machine, and relay HTTP contract
- [`docs/DECISIONS.md`](docs/DECISIONS.md) — Architectural and policy decisions (`D1`–`D11`)
- [`SECURITY.md`](SECURITY.md) — Private vulnerability reporting guidelines

---

## FAQ

- **Do I install different apps on each phone?** No. Install the same `Relay SMS` APK (`in.relaysms.v2`) on every phone, open the **three-dot menu -> Relay SMS**, and scan an Admin Setup QR for **Sender**, **Receiver**, or **Both (Sender + Receiver)**. Receiver-only mode never prompts for `ROLE_SMS` or SMS permissions.
- **Why must I disable RCS chats on the Sender?** Android only delivers cellular SMS/MMS to `ROLE_SMS`. Encrypted RCS chats in Google Messages bypass Telephony; disabling RCS ensures verification messages fall back to standard SMS.
- **Will my existing inbox get sent when I enable forwarding?** No. Enabling forwarding sets an enablement watermark timestamp (`receivedAtMs > enabledWatermarkMs`), and older messages never leave the phone.
- **Do invites expire paired devices?** No. Enrollment invites (configurable `1h`, `24h`, `7d` default, `30d`, up to `525600` min, or `Never expire`) only unlock initial device onboarding. Once paired and route-approved, devices stay linked forever until unpaired or revoked.
- **How do I revert my Sender phone back to Google Messages?** Open **Android Settings -> Apps -> Default apps -> SMS app** and select Google Messages (or your carrier app). All local SMS remain in Android's standard Telephony database.

---

## Roadmap

- **Current (`v0.9.0-rc.x`):** Unified `Relay SMS` APK (`apps/relay`, `FossifyOrg/Messages` `1.10.3` / `875091379bae363284cd7db02a1d5a361c11486c` base) with multi-role (`Sender` / `Receiver` / `Both`), per-receiver forwarding toggles, auto-clearing Keystore-encrypted 50-item feed, 5-minute guided Admin Panel + Live Integration Check, and `tools/setup_wizard.mjs`.
- **Next (`v0.9.x`):** Stage 6 independent adversarial audit + Stage 7 physical-phone verification suite + screenshot updates.
- **Planned (`v1.0.0`):** Automatic OTA release update check in `RelayAboutActivity`, Hindi UI strings refinement, and public release after all Stage 7 gates pass.

---

## License & Attribution

Relay SMS v2 is licensed under **GNU GPL-3.0-or-later** ([`LICENSE`](LICENSE)).  
The unified app (`apps/relay/`) is derived from [`FossifyOrg/Messages`](https://github.com/FossifyOrg/Messages) (`1.10.3`, commit `875091379bae363284cd7db02a1d5a361c11486c`, GPL-3.0-or-later) with [`org.fossify:commons`](https://github.com/FossifyOrg/Commons) (`7.1.3`) and [`org.fossify:mmslib`](https://github.com/FossifyOrg/mmslib) (`1.0.1`, Apache-2.0), with upstream sideloading checks, `PurchaseThankYouItem`, and unused Commons screens (`AboutActivity`, `DonationActivity`, `FAQActivity`, `ContributorsActivity`, `LicenseActivity`) removed. See [`NOTICE`](NOTICE) and [`docs/DEPENDENCIES.md`](docs/DEPENDENCIES.md).
