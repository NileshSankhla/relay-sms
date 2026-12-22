<p align="center">
  <img src="docs/assets/relay-wordmark.svg" alt="Relay SMS" width="480">
</p>

<p align="center">
  <a href="https://github.com/NileshSankhla/relay-sms/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/NileshSankhla/relay-sms/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://github.com/NileshSankhla/relay-sms/actions/workflows/security.yml"><img alt="Security checks" src="https://github.com/NileshSankhla/relay-sms/actions/workflows/security.yml/badge.svg"></a>
  <a href="https://github.com/NileshSankhla/relay-sms/releases"><img alt="Latest release" src="https://img.shields.io/github/v/release/NileshSankhla/relay-sms?include_prereleases"></a>
  <a href="LICENSE"><img alt="GPL-3.0-or-later" src="https://img.shields.io/badge/license-GPL--3.0--or--later-blue.svg"></a>
  <img alt="Android 14 and later" src="https://img.shields.io/badge/Android-14%2B-green.svg">
  <a href="CONTRIBUTING.md"><img alt="Pull requests welcome" src="https://img.shields.io/badge/PRs-welcome-brightgreen.svg"></a>
</p>

Relay SMS is a consent-first, self-hosted, end-to-end encrypted SMS relay for sharing verification codes with family during short, explicitly opened windows.

## Why Relay SMS

- Keep the relay and its data under your own hosting account.
- Require the receiving person to approve each sharing window on their phone.
- Encrypt message content on the sender phone so the relay cannot read it.
- Use one Android app for ordinary texting and optional relay roles.

## How it works

![A sender phone seals a message, a self-hosted relay queues it, Firebase Cloud Messaging wakes the receiver, and the receiver phone decrypts it](docs/assets/flow.svg)

## Features

| Area | What it provides |
| --- | --- |
| Consent | Receiver-approved timed windows and an optional always-on mode |
| Pairing | In-person QR pairing with matching safety codes and route approval |
| Privacy | End-to-end encrypted text messages and generic push notifications |
| Android | SMS and MMS app with sender, receiver, or combined roles |
| Hosting | A static admin panel, Supabase relay, and Firebase push delivery |

## Quick start

1. Review the [five-minute getting started guide](docs/getting-started.md).
2. Set up your own Supabase and Firebase projects using the [self-hosting guide](docs/self-hosting.md).
3. Install the same Android app on the phones and enroll their roles.
4. Pair the phones in person, approve the route, and open a receiving window.

## Security at a glance

- Message contents are sealed on the sending phone and opened only by a paired receiver.
- The receiver controls when sharing is allowed and uses strong biometrics to open a window.
- The relay stores encrypted payloads and routing data; it can still observe traffic metadata.
- Firebase messages are generic wake-up signals and contain no SMS text.
- Received content is stored in an encrypted local feed and expires automatically.

Read the [threat model](docs/security/threat-model.md) and [known limitations](docs/security/limitations.md) before use.

## Responsible use and consent

Use Relay SMS only with people who understand and agree to the sharing. A receiver chooses when to open a window and can close it at any time. Sender message history is not uploaded; forwarding applies to new incoming messages while sharing is enabled. Do not use the app for covert monitoring or on a device whose owner has not agreed.

## Project status

Relay SMS is a pre-release. Core protocol and backend behavior are tested in CI; validation across multiple physical phones and Android vendors is still underway. See the [known limitations](docs/security/limitations.md) for current device and network constraints.

## Documentation

Start at the [documentation index](docs/README.md) for setup, architecture, security, development, operations, and frequently asked questions.

## Contributing

Bug reports, documentation improvements, and code contributions are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) and run the relevant checks with Make.

## License and acknowledgements

Relay SMS is distributed under [GPL-3.0-or-later](LICENSE). The Android app builds on [Fossify Messages](https://github.com/FossifyOrg/Messages) and uses the Fossify attribution recorded in [NOTICE](NOTICE). The project also uses libsodium through Lazysodium, AndroidX, ZXing, WorkManager, Supabase, and Firebase Cloud Messaging; see [dependencies](docs/dependencies.md).
