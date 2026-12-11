# Self-Hosting Guide

Follow this end-to-end guide to run your own private Supabase + Firebase backend and connect the official Relay SMS release APKs without modifying or recompiling APK source code.

> **Current Verification Verdict:** Release and daily-use verdict remains **NO-GO** until your real-phone synthetic SMS test passes (see [`OWNER_CHECKLIST.md`](OWNER_CHECKLIST.md) and [`LIMITATIONS.md`](../LIMITATIONS.md)). Keep your fork's Actions secrets, DB password, and Firebase service-account JSON private—never commit them.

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

> Alternative: Run locally from your workstation after installing migrations/Edge function (`node tools/bootstrap_admin.mjs --ref <your-20-char-ref> --allow-unlisted`). Note: run `npx --yes supabase --version` once if `supabase` is not already installed on your `PATH`.

---

## Step 4 — First Admin Sign-In & TOTP MFA

1. Open your universal Admin Panel (`https://<your-username>.github.io/relay-sms/admin/#c=...` setup link, or open `https://<your-username>.github.io/relay-sms/admin/` / local `node tools/start_admin.mjs --ref <your-ref>`).
2. If not pre-populated by a setup link, expand **Instance Configuration (Public only)**, enter **Supabase Project URL** (`https://<ref>.supabase.co`), **Supabase Publishable Key** (`sb_publishable_...`), and click **Load from `google-services.json` (local RAM only)** (or enter public Firebase fields), then click **Save Public Config Locally**.
3. Sign in with your admin email & password (**Continue to MFA**), scan the generated TOTP QR into an authenticator app, and enter the 6-digit code (**Verify & Enable TOTP**) to upgrade your session to **`aal2`**.

---

## Step 5 — Install APKs & Enroll Both Phones

1. Download signed release APKs (`relaysms-sender-*.apk` and `relaysms-receiver-*.apk`) and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/NileshSankhla/relay-sms/releases) and verify digests (`sha256sum -c SHA256SUMS.txt`).
2. Verify a strong biometric (`Class 3` fingerprint) is enrolled on the **Receiver** phone.
3. On the Sender phone, **turn OFF RCS chats in Google Messages** first (`Profile -> Messages settings -> RCS chats -> Turn on RCS chats: OFF`).
4. In the Admin Panel (**Enrollment Invites**):
   - Issue a **`receiver`** invite -> Display its **Phone Setup QR & Link** -> Open **Relay SMS Receiver**, tap **Scan Setup QR** (or paste `relaysms://setup#c=...`), name the phone, tap **Enroll & Create Keys**, and confirm with biometric prompt.
   - Issue a **`sender`** invite -> Display its **Phone Setup QR & Link** -> Open **Relay SMS Sender**, walk through the Setup Wizard (RCS confirmation -> **Set Relay SMS as Default SMS App** + Notifications/Dual-SIM -> **Scan Setup QR** in Step 4 -> **Enroll Sender Phone**).
5. Click **Clear Invite** in Admin Panel once both devices enroll.

---

## Step 6 — Pair in Person, Approve Route, & Use

1. Bring both phones together:
   - Receiver opens **Pair -> Scan Sender QR**; Sender opens **Menu -> Pair Receiver -> Start Bilateral QR Pairing**.
   - Scan Sender's QR with Receiver -> tap **2. Scan Receiver's Reply QR** on Sender -> **Compare the 6-word & digit safety codes aloud** and tap **Fingerprints Match — Confirm** on both phones.
2. In the Admin Panel (**Pairs & Routes**), confirm fingerprints and nonce match and click **Approve Route**.
3. On Sender, open **Menu -> Relay Forwarding -> Enable SMS forwarding** and set SIM scope. Acknowledge the privacy notice: while a window is open, **every incoming text message on the sender phone — including personal, bank, and family texts — appears on the receiver phone** (existing inbox history is never sent, and you can switch forwarding off anytime).
4. Set Android **Settings -> Apps -> App info -> Battery -> Unrestricted** on both apps (disable OEM Sleeping apps on Samsung One UI).
5. Whenever you need an OTP on Receiver, open **Consent** -> pick sender -> tap **5 min** / **10 min** / **15 min** -> authenticate with **`BIOMETRIC_STRONG`** (a fingerprint prompt runs on every window open, extend, and signed close). Tap **CLOSE WINDOW NOW** anytime (closes the local ledger immediately with no prompt required).

## Rolling Back Anytime (Sender Phone)

Open **Android Settings -> Apps -> Default apps -> SMS app** and switch back to Google Messages or your carrier SMS app. Every SMS received while using Relay SMS remains stored in Android's standard Telephony database.
