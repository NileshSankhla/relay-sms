<p align="center">
  <img src="docs/assets/relay-wordmark.svg" alt="Relay SMS" width="520">
</p>

<p align="center">
  <strong>Consent-first, self-hosted, end-to-end encrypted SMS relay for Android.</strong><br>
  Share verification codes with family during explicitly opened, receiver-approved windows.
</p>

<p align="center">
  <a href="https://github.com/NileshSankhla/relay-sms/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/NileshSankhla/relay-sms/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://github.com/NileshSankhla/relay-sms/actions/workflows/security.yml"><img alt="Security" src="https://github.com/NileshSankhla/relay-sms/actions/workflows/security.yml/badge.svg"></a>
  <a href="https://github.com/NileshSankhla/relay-sms/actions/workflows/pages.yml"><img alt="Pages" src="https://github.com/NileshSankhla/relay-sms/actions/workflows/pages.yml/badge.svg"></a>
  <a href="https://github.com/NileshSankhla/relay-sms/releases"><img alt="Latest release" src="https://img.shields.io/github/v/release/NileshSankhla/relay-sms?include_prereleases"></a>
  <a href="LICENSE"><img alt="GPL-3.0-or-later" src="https://img.shields.io/badge/license-GPL--3.0--or--later-0b6f55.svg"></a>
  <img alt="Android 14+" src="https://img.shields.io/badge/Android-14%2B-172420.svg">
</p>

<p align="center">
  <a href="https://nileshsankhla.github.io/relay-sms/">Website</a> ·
  <a href="https://nileshsankhla.github.io/relay-sms/admin/">Admin Panel</a> ·
  <a href="docs/getting-started.md">Getting Started</a> ·
  <a href="docs/architecture.md">Architecture</a> ·
  <a href="docs/security/threat-model.md">Threat Model</a> ·
  <a href="https://github.com/NileshSankhla/relay-sms/releases">Releases</a>
</p>

## Why Relay SMS

- **You own the infrastructure:** run the blind relay and database inside your own Supabase and Firebase projects.
- **Explicit receiver consent:** the receiving phone must open each timed (or always-on) sharing window with strong biometrics.
- **End-to-end encrypted payloads:** message contents are sealed on the sender phone so neither the relay nor push services can read them.
- **Zero-knowledge admin console:** static, zero-dependency TypeScript panel with memory-only `aal2` TOTP sessions, strict CSP, and SHA-384 SRI.
- **One unified Android app:** ordinary SMS/MMS texting plus optional Sender, Receiver, or combined roles.

## How it works

![A sender phone seals a message, a self-hosted relay queues it, Firebase Cloud Messaging wakes the receiver, and the receiver phone decrypts it](docs/assets/flow.svg)

## Admin control plane

The static web console in [`admin/`](admin/) runs with zero runtime dependencies, strict `default-src 'none'` CSP, self-hosted fonts, and a 10-minute RAM-only session lock.

| Control Plane Overview | Invite & Setup QR Studio |
| :---: | :---: |
| ![Relay SMS Admin Panel Control Plane Overview](docs/assets/screenshots/admin-overview-dark.png) | ![Relay SMS Admin Panel Invite and Setup QR Studio](docs/assets/screenshots/admin-invites-qr.png) |

| Pairs & Fingerprint Matrix | Guided 4-Step Setup Wizard |
| :---: | :---: |
| ![Relay SMS Admin Panel Routes Fingerprint Verification Matrix](docs/assets/screenshots/admin-routes-matrix.png) | ![Relay SMS Admin Panel Setup Wizard](docs/assets/screenshots/admin-setup-wizard.png) |

<sub>*Screenshots show synthetic preview data only; no real phone numbers, SMS content, keys, or project identifiers.*</sub>

## Features

| Area | What it provides |
| --- | --- |
| Consent | Receiver-approved timed windows and optional always-on mode |
| Pairing | In-person QR pairing with matching safety fingerprints and route approval |
| Privacy | End-to-end encrypted messages and generic wake-up push notifications |
| Android | Unified SMS/MMS app with sender, receiver, or combined roles |
| Admin panel | Memory-only `aal2` TOTP control plane, Invite QR Studio, and 5-point self-check |
| Hosting | Static Pages-ready admin UI, Supabase Edge Function, and FCM v1 wake delivery |

## Repository layout

| Path | Contents |
| --- | --- |
| [`apps/relay/`](apps/relay/) | Unified Android application (Kotlin, Jetpack Compose, Fossify Messages base) |
| [`core/`](core/) | Shared JVM and Android protocol, framing, and cryptographic core |
| [`protocol/`](protocol/) | Wire protocol specification and cross-platform conformance vectors |
| [`backend/`](backend/) | Supabase SQL migrations, RLS policies, Edge Function, and Postgres tests |
| [`admin/`](admin/) | Zero-dependency static TypeScript admin panel (dark/light, self-hosted fonts) |
| [`scripts/`](scripts/) | Setup wizard, local HTTPS admin launcher, CI verifiers, and E2E helpers |
| [`docs/`](docs/) | Guides, architecture records (ADRs), threat model, landing site, and brand kit |

## Quick start

### Set up your instance

1. Follow the [five-minute getting started guide](docs/getting-started.md).
2. Provision your own Supabase and Firebase projects with the [self-hosting guide](docs/self-hosting.md).
3. Install the signed APK from [Releases](https://github.com/NileshSankhla/relay-sms/releases) and enroll device roles using Setup QRs from the Admin Panel.
4. Pair phones in person, verify matching fingerprints in the Admin Panel, approve the route, and open a consent window.

### Run and test locally

```bash
make setup          # Install root and admin dependencies + pre-commit hook
make test-admin     # Typecheck, build, and test the admin panel
make test-backend   # Run backend and Postgres tests
make test-core      # Run JVM protocol core tests
make docs-check     # Verify local Markdown and HTML links
```

To serve the Admin Panel locally over HTTPS with strict CSP:

```bash
node scripts/dev/start_admin.mjs
```

## Security at a glance

- Message contents are sealed on the sending phone and opened only by a paired receiver.
- Receivers control when sharing windows open and protect opening actions with strong biometrics.
- The relay queues encrypted blobs and routing metadata; it can observe traffic metadata, never plaintext SMS.
- Firebase Cloud Messaging carries generic wake-up signals containing no SMS text.
- Received codes live in an encrypted local feed and expire automatically.
- Releases ship with signed APKs, `SHA256SUMS.txt`, and CycloneDX SBOMs (`sbom.cdx.json`).

Read the [threat model](docs/security/threat-model.md) and [known limitations](docs/security/limitations.md) before deployment. Report vulnerabilities privately via [SECURITY.md](SECURITY.md).

## Responsible use and consent

Use Relay SMS only with people who understand and explicitly agree to the sharing. A receiver decides when to open a window and can close it or unpair at any time. Sender message history is not uploaded; forwarding applies strictly to new incoming messages while sharing is enabled. Do not use Relay SMS for covert monitoring or on a device without the owner's consent.

## Project status

Relay SMS is currently in pre-release (`v0.10.0-rc.2`). Protocol, database concurrency, admin CSP/SRI, Android builds, and security scans run continuously in CI. Physical validation across additional Android vendors and OS versions is ongoing — see [device validation](docs/operations/device-validation.md) and [known limitations](docs/security/limitations.md).

## Documentation

Start at the [documentation index](docs/README.md) for setup, architecture, protocol specs, security, development, operations, and frequently asked questions.

## Contributing

Bug reports, documentation, accessibility improvements, and code contributions are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md), or ask setup questions in [GitHub Discussions](https://github.com/NileshSankhla/relay-sms/discussions).

## License and acknowledgements

Relay SMS is licensed under [GPL-3.0-or-later](LICENSE). The Android app builds on [Fossify Messages](https://github.com/FossifyOrg/Messages) with attribution recorded in [NOTICE](NOTICE). It also uses libsodium via Lazysodium, AndroidX, ZXing, WorkManager, Supabase, and Firebase Cloud Messaging — see [dependencies](docs/dependencies.md).
