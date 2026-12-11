# Security Policy

> **Pre-Release Status Notice:** Relay SMS v2 is currently in pre-release testing (`NO-GO` for unattended daily use or public production trust until physical-device testing and Stage 6 adversarial review pass).

## Reporting a Vulnerability

**Do not open a public GitHub issue for security vulnerabilities.**

Please report security issues privately using GitHub Security Advisories:
- https://github.com/NileshSankhla/relay-sms/security/advisories/new

Include as much technical detail as possible to reproduce the issue safely (affected component, threat/protocol invariant impacted, minimal synthetic proof-of-concept). **Never** attach real SMS contents, OTPs, personal phone numbers, `.jks` keystores, Supabase service-role secrets, or Firebase service-account JSON.

## Supported Versions

| Version | Status | Notes |
| --- | --- | --- |
| `v0.9.x-rc` (`main`) | Active development (pre-release) | Runtime instance config, receiver & sender apps, Supabase relay, universal Admin Panel |
| Legacy `v1` | Retired / Quarantined (`NO-GO`) | Never use or deploy any v1 schema, code, or keys |

## Security Design Invariants

- **End-to-end sealing:** Sender seals SMS payloads directly for the pinned receiver's X25519 key (`crypto_box_seal`) after Ed25519 signing (`relaysms/v2/msg\0`). The Supabase relay never holds decryption keys.
- **Explicit receiver consent:** Only the receiver signs timed window grants (`<= 15` minutes each, `<= 30` minutes continuous session) using hardware-backed AndroidKeystore keys requiring `BIOMETRIC_STRONG`.
- **Strict APK separation:** `apps/receiver` (`in.relaysms.v2.receiver`) holds zero SMS permissions or SMS components, verified automatically by `tools/check_merged_manifests.py`.
- **Zero-secret repository:** Users self-host their own Supabase + Firebase instances and inject public instance configuration + one-time invites at first run via Admin Panel Setup QR/links.
