# Relay SMS

Consent-first, self-hosted, end-to-end sealed SMS relay for Android 14+ (`API 34+`).

> **Current Verification Verdict: NO-GO for unattended daily use or production deployment.**  
> Relay SMS v2 passes unit, cryptographic vector, PostgreSQL concurrency/isolation, Android R8 build/runtime-Firebase, and static admin panel tests, but **physical multi-device cellular & OEM background testing remains incomplete**. Read [`LIMITATIONS.md`](LIMITATIONS.md), [`THREAT_MODEL.md`](THREAT_MODEL.md), and [`docs/PUBLISHING.md`](docs/PUBLISHING.md) before relying on it.

---

## Responsible Use & Consent Guarantee

Relay SMS is built explicitly for consenting family or self-owned devices to share verification codes during intentionally opened windows—never covert surveillance:

1. **Bilateral In-Person Pairing:** Sender and receiver exchange QR codes face-to-face, compare identical 6-word + digit safety fingerprints, pin public keys locally, and wait for explicit admin route approval.
2. **Receiver-Gated Consent Windows:** The receiver signs time-limited window grants (5, 10, or 15 minutes; capped at a 30-minute continuous session) unlocked by `BIOMETRIC_STRONG` AndroidKeystore keys. A persistent `remoteMessaging` foreground indicator stays visible while any window is open, with a one-tap **Close Window Now** button.
3. **Sender Ownership & Clarity:** While forwarding is toggled on by the sender phone owner and a window is open, every incoming SMS newer than activation is forwarded without hidden filtering—accompanied by an explicit consent disclosure and persistent active-window banner.
4. **Role & APK Separation:** `apps/receiver` (`in.relaysms.v2.receiver`) holds zero SMS permissions or Telephony components, enforced on every build by `tools/check_merged_manifests.py`.

---

## How It Works

```mermaid
flowchart LR
    SMS["Incoming Carrier SMS<br/>(Telephony DB + Normal Notification)"] --> Hook["Sender Narrow Hook<br/>(Watermark, SIM Scope, Held Grant?)"]
    Hook -- "Valid receiver-signed grant" --> Seal["Ed25519 Sign +<br/>X25519 crypto_box_seal"]
    Seal -- "Sealed Blob Only (0x02 || box)" --> Relay["Self-Hosted Supabase<br/>Edge + Forced-RLS Postgres"]
    Relay -- "Opaque Push Wake { w: '1' }" --> FCM["Firebase Cloud Messaging"]
    FCM -. "Wakes Receiver Sync" .-> Sync["Receiver Verify +<br/>Inclusive Grant Ledger Check"]
    Relay -- "Fetch Ciphertext + Controls" --> Sync
    Sync -- "One-Shot Memory Sink<br/>(FLAG_SECURE, 45s auto-clear)" --> UI["Receiver Code Screen"]
    Admin["Static Admin Panel<br/>(aal2 MFA, RAM Session)"] -. "Invites, Route Approval,<br/>Revoke / Close Controls" .-> Relay
```

1. **No keys on the server:** Supabase stores only device credential digests, route confirmations, and short-lived sealed blobs (`15m` messages / `15m` window/ack signals). FCM carries only `{ w: "1" }`.
2. **No instance secrets in release APKs:** Both apps initialize Supabase, relay URLs, and `FirebaseApp` (`FirebaseOptions`) dynamically at first run via an Admin Panel **Setup QR** (`relaysms://setup#c=...`).

---

## Quick Start (3 Steps)

1. **Deploy your backend:** Create empty Supabase + Firebase projects, configure Actions secrets on your fork, and run the [`Deploy Instance`](.github/workflows/deploy-instance.yml) workflow (see [`docs/SELF_HOST_GUIDE.md`](docs/SELF_HOST_GUIDE.md)).
2. **Open the Admin Panel & issue invites:** Open your GitHub Pages Admin URL (or `node tools/start_admin.mjs`), enable `aal2` TOTP MFA, load your public instance details (or import `google-services.json` locally in RAM), and issue a Receiver and Sender **Setup QR**.
3. **Enroll, Pair & Receive:** Turn OFF RCS in Google Messages on the Sender, install signed APKs from GitHub Releases, scan Setup QRs, pair in person by verifying safety fingerprints, approve the route in the Admin Panel, and open a timed window whenever you need a code.

---

## Screenshots & Demo (Owner To Fill After Stage 7)

| Screen | Placeholder |
| --- | --- |
| Receiver — Setup QR Enrollment & Consent Window | `<!-- OWNER: add redacted screenshot docs/images/receiver-consent.png after Stage 7 physical test -->` |
| Sender — Forwarding Toggle & Active Window Banner | `<!-- OWNER: add redacted screenshot docs/images/sender-forwarding.png after Stage 7 physical test -->` |
| Admin Panel — `aal2` Routes & Invite Setup QR | `<!-- OWNER: add redacted screenshot docs/images/admin-panel.png after Stage 7 physical test -->` |

---

## Security Model Summary

- **Cryptography:** `Ed25519` signatures with domain separators (`relaysms/v2/msg\0`, `relaysms/v2/window\0`, `relaysms/v2/ack\0`), `BLAKE2b-256` (`relaysms/v2/fp\0`) peer fingerprints, `X25519` `crypto_box_seal` (verified across Kotlin `lazysodium` and independent Python `libsodium` vectors in [`fixtures/wire-v2.json`](fixtures/wire-v2.json)).
- **Hardware Keystore:** Receiver signing key uses `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)` (requiring a fresh `BIOMETRIC_STRONG` fingerprint prompt on every window open, extend, and signed close; local close needs none; permanently invalidated on new biometrics); decryption box key and sender keys wrap under hardware-backed AES-GCM (`noBackupFilesDir`) with dual-HWM monotonic state integrity.
- **Zero-History Receiver:** Messages are delivered at-most-once to an in-memory sink with `FLAG_SECURE`, generic lock-screen notifications, `EXTRA_IS_SENSITIVE` clipboard tags, and automatic clearing (`45s` after view, `min(expires_at, +10m)` if unviewed).
- **Relay Hardening:** Forced RLS on all `relay_private.*` tables, `SECURITY DEFINER` RPCs, `200`-row cap per recipient, `2h` dedupe retention, per-actor isolated rate limits, and `ADMIN_ORIGIN` strict CORS.

---

## Architecture & Docs Map

- [`docs/SELF_HOST_GUIDE.md`](docs/SELF_HOST_GUIDE.md) — Step-by-step self-hosting & phone setup guide
- [`THREAT_MODEL.md`](THREAT_MODEL.md) — Assets, trust boundaries, controls, and residual risks
- [`LIMITATIONS.md`](LIMITATIONS.md) — Honest security boundaries, RCS/OEM constraints, and unverified hardware scope
- [`docs/PROTOCOL.md`](docs/PROTOCOL.md) & [`docs/API.md`](docs/API.md) — Wire format, state machine, and relay HTTP contract
- [`docs/DECISIONS.md`](docs/DECISIONS.md) — Architectural and policy decisions
- [`SECURITY.md`](SECURITY.md) — Private vulnerability reporting guidelines

---

## FAQ

- **Why two separate Android apps?** Keeping `in.relaysms.v2.receiver` completely free of `RECEIVE_SMS` / `READ_SMS` permissions guarantees the receiving device cannot become a silent SMS sender/forwarder.
- **Why must I disable RCS chats on the Sender?** Android only delivers cellular SMS/MMS to `ROLE_SMS`. Encrypted RCS chats in Google Messages bypass Telephony; disabling RCS ensures verification messages fall back to SMS.
- **Will my existing inbox get sent when I enable forwarding?** No. Enabling forwarding sets an enablement watermark timestamp (`receivedAtMs > enabledWatermarkMs`), and older messages never leave the phone.
- **What happens if I lose internet or close my browser?** Signed outbox blobs wait until `expires_at` (`5m` default) unless a signed/control close or revocation arrives (which purges queued unsent blobs immediately). Admin sessions live solely in browser RAM and lock after 10 minutes of inactivity.

---

## Roadmap

- **Current (`v0.9.0-rc.1`):** Runtime instance configuration, universal static Admin Panel, signed release CI with CycloneDX SBOM & provenance, dry-run staging deployment.
- **Next (`v0.9.x`):** Stage 6 independent adversarial audit + Stage 7 physical-phone verification suite + screenshot updates.
- **Planned (`v1.0.0`):** Hindi UI strings localization across Sender/Receiver/Admin (`values-hi`), public repository release after all Stage 7 gates pass.

---

## License & Attribution

Relay SMS v2 is licensed under **GNU GPL-3.0-or-later** ([`LICENSE`](LICENSE)).  
The Sender app (`apps/sender/`) forks [`FossifyOrg/Messages`](https://github.com/FossifyOrg/Messages) tag `v1.10.3` (commit `60f3557be0cb5d8dfe472f2434a224236eb6620a`). See [`NOTICE`](NOTICE) for upstream attribution and changelog.
