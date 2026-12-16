# Relay SMS

Consent-first, self-hosted, end-to-end sealed SMS relay for Android 14+ (`API 34+`).

> **Current Verification Verdict: NO-GO for unattended daily use or production deployment.**  
> Relay SMS v2 passes unit, cryptographic vector, PostgreSQL concurrency/isolation, Android R8 build/runtime-Firebase, and static admin panel tests, but **physical multi-device cellular & OEM background testing remains incomplete**. Read [`LIMITATIONS.md`](LIMITATIONS.md), [`THREAT_MODEL.md`](THREAT_MODEL.md), and [`docs/PUBLISHING.md`](docs/PUBLISHING.md) before relying on it.

---

## Responsible Use & Consent Guarantee

Relay SMS is built explicitly for consenting family or self-owned devices to share verification codes and SMS during intentionally opened windows—never covert surveillance:

1. **One Standalone App (`in.relaysms.v2`):** Install the same pure-Compose Material 3 `Relay SMS` APK (`apps/relay/`) on both phones and select **Sender Mode** or **Receiver Mode** at first run (zero Fossify `commons` dependencies or sideloading popups).
2. **Bilateral In-Person Pairing:** Sender and receiver exchange QR codes face-to-face, compare identical 6-word + digit safety codes, pin public keys locally, and wait for explicit admin route approval. Once approved, paired devices stay linked permanently across restarts and reboots until explicitly unpaired or revoked.
3. **Receiver-Gated Timed Windows & Always-On Mode:** Receiver unlocks its `BIOMETRIC_STRONG` AndroidKeystore signing key to open **Timed Consent Windows** (`5m`, `15m`, `1h`, `24h`) or toggle **Always On (Forever)** continuous forwarding. A persistent `remoteMessaging` foreground indicator stays visible while any window or Always On is active, with one-tap **Close / Pause Now** (no biometric required).
4. **Sender Ownership & Clarity:** Sender mode acts as a full Material 3 Default SMS (`ROLE_SMS`) client (conversations, thread view, compose/reply, search, dual-SIM, local MMS). While **Enable SMS Relay Forwarding** is toggled on and a receiver grant is active, every incoming SMS newer than activation is forwarded without hidden filtering—accompanied by an explicit consent disclosure and live **Relay Status Bar**.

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
3. **Verify & enroll both phones:** Open the `#c=` link, sign in with TOTP (`aal2`), run the **Live Integration Check**, issue Receiver and Sender **Setup QRs** (invites only unlock initial onboarding—devices stay paired forever), turn **OFF** RCS chats in Google Messages on the Sender, install `relaysms-*.apk` on both phones, pair in person, approve the route, and open a Timed Window or **Always On**.

---

## Screenshots & Demo (Owner To Fill After Stage 7)

| Screen | Placeholder |
| --- | --- |
| Receiver — Relayed Feed & Consent Windows | `<!-- OWNER: add redacted screenshot docs/images/receiver-consent.png after Stage 7 physical test -->` |
| Sender — Default SMS Inbox & Relay Status Bar | `<!-- OWNER: add redacted screenshot docs/images/sender-forwarding.png after Stage 7 physical test -->` |
| Admin Panel — 5-Minute Setup Wizard, Diagnostics & Routes | `<!-- OWNER: add redacted screenshot docs/images/admin-panel.png after Stage 7 physical test -->` |

---

## Security Model Summary

- **Cryptography:** `Ed25519` signatures with domain separators (`relaysms/v2/msg\0`, `relaysms/v2/window\0`, `relaysms/v2/ack\0`), `BLAKE2b-256` (`relaysms/v2/fp\0`) peer fingerprints, `X25519` `crypto_box_seal` (verified across Kotlin `lazysodium` and independent Python `libsodium` vectors in [`fixtures/wire-v2.json`](fixtures/wire-v2.json)).
- **Hardware Keystore:** Receiver signing key uses `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)` (requiring a fresh `BIOMETRIC_STRONG` fingerprint prompt on every window open, extend, Always-On enable, and signed close; local close needs none; permanently invalidated on new biometrics); decryption box key, sender keys, and the receiver's 50-item feed wrap under hardware-backed AES-GCM (`noBackupFilesDir`) with dual-HWM monotonic state integrity.
- **Role-Isolated Runtime Behavior:** In Receiver mode, `MainActivity` sets `FLAG_SECURE`, notifications stay generic (`"Relayed SMS ready"`), copied codes use `EXTRA_IS_SENSITIVE`, SMS permissions and `ROLE_SMS` are never requested, and `RelaySmsHook` never activates.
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

- **Do I install different apps on each phone?** No. Install the same `Relay SMS` APK (`in.relaysms.v2`) on both phones and choose **Sender** or **Receiver** at first launch (or scan the role-specific Admin Setup QR). Receiver mode never requests SMS permissions or `ROLE_SMS`.
- **Why must I disable RCS chats on the Sender?** Android only delivers cellular SMS/MMS to `ROLE_SMS`. Encrypted RCS chats in Google Messages bypass Telephony; disabling RCS ensures verification messages fall back to standard SMS.
- **Will my existing inbox get sent when I enable forwarding?** No. Enabling forwarding sets an enablement watermark timestamp (`receivedAtMs > enabledWatermarkMs`), and older messages never leave the phone.
- **Do invites expire paired devices?** No. Enrollment invites (configurable `1h`, `24h`, `7d` default, `30d`, up to `525600` min, or `Never expire`) only unlock initial device onboarding. Once paired and route-approved, devices stay linked forever until unpaired or revoked.
- **How do I revert my Sender phone back to Google Messages?** Open **Android Settings -> Apps -> Default apps -> SMS app** and select Google Messages (or your carrier app). All local SMS remain in Android's standard Telephony database.

---

## Roadmap

- **Current (`v0.9.0-rc.x`):** Unified standalone Compose APK (`apps/relay`), persistent Timed + Always-On grants, Keystore-encrypted 50-item feed, 5-minute guided Admin Panel + Live Integration Check, and `tools/setup_wizard.mjs`.
- **Next (`v0.9.x`):** Stage 6 independent adversarial audit + Stage 7 physical-phone verification suite + screenshot updates.
- **Planned (`v1.0.0`):** Hindi UI strings localization (`values-hi`) and public release after all Stage 7 gates pass.

---

## License & Attribution

Relay SMS v2 is licensed under **GNU GPL-3.0-or-later** ([`LICENSE`](LICENSE)).  
The unified app (`apps/relay/`) uses pure Kotlin & Jetpack Compose with [`org.fossify:mmslib`](https://github.com/FossifyOrg/mmslib) (Apache-2.0) strictly for local Sender-mode Android MMS PDU transport (zero `org.fossify:commons` or Fossify UI code). See [`NOTICE`](NOTICE) and [`docs/DEPENDENCIES.md`](docs/DEPENDENCIES.md).
