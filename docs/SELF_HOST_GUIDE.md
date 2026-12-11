# Self-Hosting Guide

Follow this end-to-end guide to run your own private Supabase + Firebase backend and connect the official Relay SMS release APKs without modifying or recompiling APK source code.

> **Pre-Release Reminder:** Keep repository visibility private / test carefully with synthetic SMS first. Review [`LIMITATIONS.md`](../LIMITATIONS.md) before daily use.

---

## Step 1 — Create Your Supabase Project

1. Create a **new empty Supabase project** on https://supabase.com (closest region to your phones).
2. Under **Authentication -> Sign In / Providers -> Email**:
   - Disable **Enable Sign Ups** (public sign-ups MUST be OFF).
3. Under **Authentication -> Multi-Factor Authentication**:
   - Enable **TOTP (App Authenticator)**.
4. Under **Settings -> API Keys**:
   - Ensure you are using the modern **`Publishable`** (`sb_publishable_...`) and **`Secret`** (`sb_secret_...`) keys, and **Disable Legacy `anon` and `service_role` JWT API keys**.
5. Under **SQL Editor / Extensions**, confirm `pg_cron` is available (if disabled on your tier, migrations `0001`/`0003`/`202612090001` still deploy cleanly without the minute cleanup schedule).

---

## Step 2 — Create Your Firebase Project (FCM Push Wakes)

1. Open https://console.firebase.google.com and create a **new Firebase project** with Cloud Messaging enabled.
2. Add **two Android apps** inside that single Firebase project:
   - Receiver package name: `in.relaysms.v2.receiver`
   - Sender package name: `in.relaysms.v2.sender`
3. Note these **public** client values (download `google-services.json` locally just to copy or load them into the Admin Panel in browser RAM — **never commit `google-services.json`**):
   - Project ID, Project Number (Sender ID), Web/Android API Key, Sender App ID, Receiver App ID.
4. Open **Project Settings -> Service Accounts -> Generate new private key**, saving the JSON outside git (`~/.secrets/fcm-sa.json`, `chmod 600`).

---

## Step 3 — Fork & Deploy via GitHub Actions

1. Fork `NileshSankhla/relay-sms` on GitHub.
2. In your fork's **Settings -> Pages**, set Source to **GitHub Actions** so `pages.yml` publishes your docs + universal Admin Panel at `https://<your-username>.github.io/relay-sms/admin/`.
3. Add these **Repository Actions Secrets** under **Settings -> Secrets and variables -> Actions**:
   - `SUPABASE_ACCESS_TOKEN`: Your Supabase personal access token.
   - `SUPABASE_PROJECT_REF`: Your 20-char project reference ID.
   - `SUPABASE_DB_PASSWORD`: Your Supabase database password.
   - `FCM_SERVICE_ACCOUNT_JSON`: Contents of your Firebase service-account JSON file.
4. Run **Actions -> Deploy Instance -> Run workflow**:
   - `admin_origin`: `https://<your-username>.github.io` (origin only, no path)
   - `admin_email`: Email address of your single admin account
   - `dry_run`: `false`
5. In the Supabase Dashboard under **Authentication -> Users**, create that one user manually with a strong password (`Auto Confirm User: true`), then re-run **Deploy Instance** once (or insert the UUID into `relay_private.admins`) so your UUID is allowlisted.

> Alternative: Run locally from your workstation using the Supabase CLI and `node tools/bootstrap_admin.mjs --ref <your-ref>`.

---

## Step 4 — First Admin Sign-In & TOTP MFA

1. Open your universal Admin Panel (`https://<your-username>.github.io/relay-sms/admin/`, or serve locally with `node tools/start_admin.mjs --ref <your-ref>`).
2. Expand **Instance Configuration**, enter your **Supabase URL**, **Publishable Key**, and click **Load from `google-services.json` (local RAM only)** (or type the public Firebase fields), then click **Save Public Config Locally**.
3. Sign in with your admin email & password, scan the generated TOTP QR into an authenticator app (e.g. Aegis / Bitwarden / Google Authenticator), verify the 6-digit code to upgrade your session to **`aal2`**.

---

## Step 5 — Install APKs & Enroll Both Phones

1. Download signed release APKs (`relaysms-sender-*.apk` and `relaysms-receiver-*.apk`) from GitHub Releases and verify their SHA-256 digests against `SHA256SUMS.txt`.
2. Verify strong biometrics (Class 3 fingerprint/face) are enrolled on the **Receiver** phone.
3. On the Sender phone, **turn OFF RCS chats in Google Messages** first (`Messages settings -> RCS chats -> OFF`).
4. In the Admin Panel:
   - Issue a **`receiver`** invite -> Display its **Setup QR** -> Open **Relay SMS Receiver**, tap **Scan Setup QR** (or paste the `relaysms://setup#c=...` setup link), name the phone, confirm with biometric prompt.
   - Issue a **`sender`** invite -> Display its **Setup QR** -> Open **Relay SMS Sender**, walk through the Setup Wizard (RCS confirmation -> Default SMS role -> **Scan Setup QR** in Step 4).
5. Clear both invites from the Admin Panel once both devices enroll.

---

## Step 6 — Pair in Person, Approve Route, & Use

1. Bring both phones together:
   - Receiver opens **Pair -> Scan Sender QR**; Sender opens **Menu -> Pair Receiver -> Start Bilateral QR Pairing**.
   - Scan Sender's QR with Receiver -> Scan Receiver's reply QR with Sender -> **Compare the 6-word & digit safety codes aloud** and confirm on both screens.
2. In the Admin Panel, inspect **Pairs & Routes**, confirm fingerprints match, and click **Approve Route**.
3. Enable forwarding on the Sender (`Menu -> Relay Forwarding -> Enable SMS forwarding`), acknowledge the clear privacy notice (all incoming texts while a window is open are forwarded; existing inbox history is never sent), and keep both apps on **Unrestricted** battery mode.
4. Whenever you need an OTP on the Receiver phone, unlock with biometric on **Consent -> Open 5 / 10 / 15 min Window**. Close anytime with **CLOSE WINDOW NOW**.

## Rolling Back Anytime (Sender Phone)

Open **Android Settings -> Apps -> Default apps -> SMS app** and switch back to Google Messages or your carrier SMS app. Every SMS received while using Relay SMS remains stored in Android's standard Telephony database.
