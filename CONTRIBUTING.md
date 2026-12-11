# Contributing to Relay SMS

Relay SMS is free software licensed under **GNU GPL-3.0-or-later** (see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE)). Every contribution must preserve user consent, hardware-key separation, receiver no-SMS isolation, and zero-secret hygiene.

## Repository Layout

- `core/jvm-core/` — Pure Kotlin protocol, crypto interfaces, state machine, message builder, outbox, and `InstanceConfig` parser (`:jvm-core`).
- `core/android-core/` — Android Keystore `KeyWrapper`, dual-HWM encrypted `AndroidStateStore`, `AndroidInstanceConfigStore`, `AndroidClock`, `ReceiverRuntime` (`:android-core`).
- `apps/sender/` — Default SMS/MMS app (forked from Fossify Messages `v1.10.3`) + narrow forwarding hook (`:sender`).
- `apps/receiver/` — Minimalist Compose receiver app with zero SMS permissions (`:receiver`).
- `backend/supabase/` — PostgreSQL 16 migrations (forced RLS, `SECURITY DEFINER` RPCs) and Deno Edge Function (`relay`).
- `admin/` — Zero-dependency static TypeScript Admin Panel (`aal2` MFA, memory-only session, setup QR/link generator).
- `tools/` & `fixtures/` — Cryptographic vector checks (`reference_vectors.py`), relay conformance (`relay-conformance.json`), manifest isolation (`check_merged_manifests.py`), and hosted staging verification harnesses.

## Local Setup

1. Install prerequisites:
   - JDK 21, Gradle 9.8.2, Android SDK (API 34–37)
   - Node.js 22+, Python 3 with `libsodium`
   - [`gitleaks`](https://github.com/gitleaks/gitleaks) (`v8.24.2+`)
2. Enable the repository pre-commit secret scan hook:
   ```sh
   git config core.hooksPath .githooks
   ```
3. Run verification checks before opening a PR:
   ```sh
   gradle --dependency-verification=strict :jvm-core:test
   npm test
   npm --prefix admin ci && npm --prefix admin test && npm --prefix admin run typecheck && npm --prefix admin run build
   gradle --dependency-verification=strict :sender:assembleDebug :sender:assembleRelease :receiver:assembleRelease
   python3 tools/check_merged_manifests.py
   python3 tools/reference_vectors.py
   gitleaks dir --redact=100 .
   ```

## Hard Rules for Pull Requests

1. **No secrets or real data:** Never commit `.jks`, `keystore.properties`, `google-services.json`, `tools/staging-allowlist.json`, personal emails, Supabase refs, Firebase IDs, real phone numbers, SMS text, or OTPs.
2. **Keep the upstream Fossify diff small:** Changes to upstream `org.fossify.*` files in `apps/sender/` must remain minimal, auditable, and strictly isolated from Telephony storage/notifications.
3. **Zero SMS permissions on Receiver:** `tools/check_merged_manifests.py` fails CI if `apps/receiver` gains any SMS permission or component.
4. **Conventional Commits:** Prefix commit messages with `feat(...)`, `fix(...)`, `build(...)`, `docs(...)`, `ci(...)`, `test(...)`, or `security(...)`.
