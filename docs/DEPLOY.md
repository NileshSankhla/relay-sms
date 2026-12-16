# Relay SMS v2 Deployment Reference

Use fresh projects for v2. Once ready to retire any earlier prototype instance permanently, delete the old Supabase and Firebase projects in their respective provider consoles. Apply the v2 migrations only to a new empty project. The source has no legacy retirement migration. Project deletion is an owner action.

## Admin authentication

Configure an asymmetric signing key (ES256 or RS256) in Supabase Auth. The handler verifies the tenant issuer, authenticated audience, expiration, subject, authenticated role and `aal2`. It retrieves verification keys from the tenant's `/auth/v1/.well-known/jwks.json` endpoint. Provision only the intended admin UUID in the private allowlist and disable public sign-up. Use a short admin session lifetime and inactivity timeout where supported, together with a short access-token lifetime. Access-token expiry and refreshable session lifetime are separate settings.

NOT VERIFIED against every arbitrary third-party Supabase tier or custom auth proxy: verify published JWKS, rotation, actual MFA and session settings, gateway routing, and background cleanup on your own staging project using `tools/hosted_verify.mjs`. See [Supabase signing keys](https://supabase.com/docs/guides/auth/signing-keys) and [session settings](https://supabase.com/docs/guides/auth/sessions).

## Wake notifications (FCM)

The Edge function reads three optional settings: `FCM_PROJECT_ID`, `FCM_CLIENT_EMAIL` and `FCM_PRIVATE_KEY` (a Firebase service account with permission to send Firebase messages; keep it in the Edge Function secret store, never in this repository). The wake is a data-only, high-priority message with the fixed field `w=1`: no ids, no sender, no text. Without these settings the relay still works, but receivers see messages only when they next open and sync (or poll inside an open window). Stale push tokens returning permanent FCM errors (`404 UNREGISTERED`, `403 SENDER_ID_MISMATCH`, or `400 INVALID_ARGUMENT` naming `message.token`) are removed via `relay_drop_push_token`.

## Applying the migrations

Apply `backend/supabase/migrations/202612070001_controls.sql`, `202612070003_transfer.sql`, `202612090001_drop_stale_push_token.sql`, `202612120001_invite_and_deploy_fixes.sql`, and, on projects with `pg_cron` enabled, `202612070002_schedule_cleanup.sql` (0003 and 202612120001 replace cleanup before 0002's minute schedule relies on it).

## Self-hosting via GitHub Actions

Self-hosters can deploy directly from their own fork using `.github/workflows/deploy-instance.yml` (or locally with the Supabase CLI):
1. Create a fresh Supabase project (disable public sign-ups; enable TOTP MFA; verify legacy anon/service_role keys are disabled).
2. Create a fresh Firebase project with Cloud Messaging enabled, register the unified `in.relaysms.v2` Android app, and optionally generate a service account JSON key for FCM wake alerts.
3. Supply `SUPABASE_ACCESS_TOKEN`, `SUPABASE_PROJECT_REF`, `SUPABASE_DB_PASSWORD`, and `FCM_SERVICE_ACCOUNT_JSON` as Actions secrets on the fork, then trigger `Deploy Instance` (`workflow_dispatch`) with `admin_origin` and `admin_email`.
4. Create the corresponding Auth user in Supabase Auth Dashboard, open the Admin Panel URL (GitHub Pages or `tools/start_admin.mjs`), enroll TOTP MFA, paste/load your public instance config, and generate Setup QRs / links for both phones.
