# Changelog

All notable changes to Relay SMS v2 are documented in this file.

The format uses Conventional Commits (`feat`, `fix`, `build`, `security`, `docs`, `ci`) and pre-release tags until physical-device verification completes.

## [0.9.0-rc.1] — Pre-Release Public Repository Candidate

### Added
- **Runtime Instance Configuration (`Part A`):** Removed build-time `DEFAULT_RELAY_URL`, `com.google.gms.google-services`, and `google-services.json` requirements so each self-hosted user supplies public Supabase + Firebase parameters via Admin Setup QR, setup link (`relaysms://setup#c=...`), or manual fields at first run.
- **Universal Static Admin Panel (`admin/`):** Memory-only `aal2` TOTP admin dashboard supporting URL fragment bootstrap, non-secret local preference storage for public instance settings, `google-services.json` browser RAM importer, and per-invite Setup QR (Versions 1..25 EC-M) + setup link generator.
- **Curated Multi-Module Repository Layout (`Part B`):** Organized into `core/jvm-core`, `core/android-core`, `apps/sender`, `apps/receiver`, `backend/supabase`, `admin/`, `tools/`, `fixtures/`, `docs/`, and `.github/`, with all personal identifiers and staging refs scrubbed.
- **GitHub Actions CI/CD (`Part C`):** Added SHA-pinned workflows for CI tests & APK builds (`ci.yml`), CodeQL/Gitleaks/dependency-review (`security.yml`), signed tagged releases with CycloneDX SBOM & build provenance (`release.yml`), GitHub Pages product docs + Admin Panel (`pages.yml`), and forked self-host Supabase deployment (`deploy-instance.yml`).
- **Complete Self-Host & Security Docs (`Part D`):** Added `README.md`, `docs/SELF_HOST_GUIDE.md`, `docs/DECISIONS.md`, `docs/RELEASING.md`, `docs/PUBLISHING.md`, `THREAT_MODEL.md`, `LIMITATIONS.md`, `SECURITY.md`, `CONTRIBUTING.md`, and `CODE_OF_CONDUCT.md`.

### Pre-Existing Baseline Included
- **Receiver (`apps/receiver`):** `BIOMETRIC_STRONG` AndroidKeystore Option B wrapping (auth-gated signing key + non-auth box key), bilateral QR pairing, 5/10/15-min window grants capped at 30 min continuous session, `remoteMessaging` foreground indicator + 15s polling, data-only FCM wake, `FLAG_SECURE`, 45s viewed / 10m unviewed self-clearing OTP display, zero SMS permissions.
- **Sender (`apps/sender`):** Minimal fork of `FossifyOrg/Messages` `v1.10.3` (`60f3557be0cb5d8dfe472f2434a224236eb6620a`, GNU GPL-3.0-or-later) with incoming-SMS hook strictly after Telephony persistence, forwarding toggle + watermark + SIM scope, mandatory RCS-off onboarding checklist, and workManager retry outbox.
- **Relay (`backend/supabase`):** Forced RLS, `SECURITY DEFINER` RPCs (`relay_access_control`, `relay_transfer`, `relay_drop_push_token`), isolated failure/admin/device rate budgets, 200-row queue cap, 2h dedupe, permanent-error-only FCM token eviction, and strict `ADMIN_ORIGIN` CORS.
