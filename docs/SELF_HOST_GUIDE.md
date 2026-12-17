# Self-Hosting Guide (5-Minute Setup)

Follow this guide to deploy your private Supabase + Firebase backend and connect the universal `Relay SMS` release APK (`in.relaysms.v2`) without modifying or recompiling Android source code.

> **Current Verification Verdict:** Release and daily-use verdict remains **NO-GO** until your real-phone synthetic SMS test passes (see [`OWNER_CHECKLIST.md`](OWNER_CHECKLIST.md) and [`LIMITATIONS.md`](../LIMITATIONS.md)). Keep your Actions secrets, DB password, and Firebase service-account JSON private—never commit them.

---

## Step 1 — Create Your Supabase Project

1. Create a **new empty Supabase project** on https://supabase.com (closest region to your phones) and note your 20-char project ref (`https://supabase.com/dashboard/project/<ref>`).
2. Under **Authentication -> Sign In / Providers -> Email**:
   - Disable **Enable Sign Ups** (public sign-ups MUST be OFF).
3. Under **Authentication -> Multi-Factor Authentication**:
   - Enable **TOTP (App Authenticator)**.
4. Under **Settings -> API Keys**:
   - Confirm modern **`Publishable`** (`sb_publishable_...`) and **`Secret`** (`sb_secret_...`) keys are active, and **disable Legacy `anon` and `service_role` JWT API keys**.
5. Confirm `pg_cron` is enabled if available on your tier (migrations deploy cleanly even if `pg_cron` is unavailable).

---

## Step 2 — Create Your Firebase Project (FCM Push Wakes)

1. Open https://console.firebase.google.com and create a **new Firebase project** with Cloud Messaging enabled.
2. Add **one Android app** with package name **`in.relaysms.v2`**.
3. Download **`google-services.json`** locally (only to extract public options into the CLI wizard or browser Setup Wizard RAM — **never commit `google-services.json`**).
4. Open **Project Settings -> Service Accounts -> Generate new private key**, saving the JSON outside git (`~/.secrets/fcm-sa.json`, `chmod 600`).

---

## Step 3 — Deploy Backend & Bootstrap Admin (Choose CLI Wizard or GitHub Actions)

### Option A: One-Command Local CLI Wizard (Recommended)

1. Publish the static Admin Panel once (either enable **Settings -> Pages -> Source: GitHub Actions** on your fork for `https://<your-username>.github.io/relay-sms/admin/`, or serve locally with `node tools/start_admin.mjs`).
2. Ensure Node.js 20+ and the Supabase CLI are logged in (`supabase login` or `npx --yes supabase login`).
3. Run from the repository root:
   ```bash
   node tools/setup_wizard.mjs --ref <20-char-ref> --origin https://<your-username>.github.io --allow-unlisted
   ```
   (You can omit `--ref` / `--origin` to be prompted interactively; enter passwords only at hidden TTY prompts—never pass passwords on the command line.)
4. The wizard automatically:
   - Links your Supabase project and pushes all migrations in `backend/supabase/migrations/` (including `60m` message TTL, `3h` dedupe, non-expiring / `1..525600` min invites, and push-readiness metadata).
   - Reads `google-services.json` (public config) and your FCM service-account JSON (`0600` temporary env-file scrubbed in `finally`).
   - Sets `ADMIN_ORIGIN`, `FCM_PROJECT_ID`, `FCM_CLIENT_EMAIL`, and `FCM_PRIVATE_KEY` secrets and deploys the `relay` Edge function (`--no-verify-jwt --use-api`).
   - Creates and allowlists your single admin user in `relay_private.admins (id)`.
   - Probes `/functions/v1/relay/health` with your `ADMIN_ORIGIN` and prints a ready-to-open **`https://<origin>/relay-sms/admin/#c=...`** link (containing public config only).

### Option B: GitHub Actions (`Deploy Instance`)

1. Fork `NileshSankhla/relay-sms` and enable **Settings -> Pages -> Source: GitHub Actions** so `pages.yml` publishes `https://<your-username>.github.io/relay-sms/admin/`.
2. Add **Repository Actions Secrets** (`Settings -> Secrets and variables -> Actions`):
   - `SUPABASE_ACCESS_TOKEN`, `SUPABASE_PROJECT_REF`, `SUPABASE_DB_PASSWORD`, and `FCM_SERVICE_ACCOUNT_JSON`.
3. Create your single admin user in Supabase Dashboard (**Authentication -> Users -> Auto Confirm User: true**).
4. Run **Actions -> Deploy Instance -> Run workflow** with `admin_origin: https://<your-username>.github.io`, `admin_email`, and `dry_run: false`.

---

## Step 4 — Admin Panel 5-Minute Wizard, TOTP MFA & Live Integration Check

1. Open the **`#c=...`** URL printed by `tools/setup_wizard.mjs` (or open your Admin Panel URL and click **Setup Wizard** to paste your Supabase URL / Publishable Key and drag-and-drop `google-services.json` in browser RAM). The `#c=` URL fragment clears automatically on load.
2. Click **Proceed to Admin Sign In**, enter your admin email + password (**Continue to MFA**), scan the TOTP QR into an authenticator app, and verify the 6-digit code (**Verify & Enable TOTP**) to reach `aal2`.
3. Click **Run Integration Check** (inside the Setup Wizard or Control Plane header) and confirm all checks pass:
   - **Edge Reachability & `ADMIN_ORIGIN` CORS** (`PASS`)
   - **Supabase Auth Connectivity & Public Signups OFF** (`PASS`)
   - **Admin Allowlist & `aal2` MFA** (`PASS`)
   - **Edge FCM Wake Secrets** (`PASS` — `fcm_configured: true`)

---

## Step 5 — Install the Unified APK & Onboard Both Phones

> **Reminder:** Paired devices stay linked forever. Invites only unlock initial device setup.

1. Download the single signed APK (`relaysms-*.apk`) and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/NileshSankhla/relay-sms/releases), verify `sha256sum -c SHA256SUMS.txt`, and install that **same APK** on every phone.
2. Verify a strong biometric (`Class 3` fingerprint / face unlock) is enrolled on any phone that will act as **Receiver** (or **Both**).
3. On any phone that will act as **Sender** (or **Both**), turn **OFF** RCS chats in Google Messages (`Profile -> Messages settings -> RCS chats -> Turn on RCS chats: OFF`).
4. In the Admin Panel (**Enrollment Invites**):
   - Select **Receiver**, **Sender**, or **Both (Sender + Receiver)**, pick a label and expiry preset (`1h`, `24h`, `7d` default, `30d`, or `Never expire`), and click **Issue Invite** (compound **Both** invites mint distinct Sender and Receiver tokens inside one Setup QR / `relaysms://setup#c=...` link).
   - On each phone, open **Relay SMS -> three-dot menu -> Relay SMS**, tap **Scan Setup QR** (or paste `relaysms://setup#c=...` -> **Apply Link**), verify **Device Name**, toggle **I have turned off RCS / Chat features in Google Messages** and tap **Set Default SMS** (`ROLE_SMS`) if Sender/Both, and tap **Finish Setup** (confirming `BIOMETRIC_STRONG` if Receiver/Both).
   - To upgrade a single-role phone later without resetting, open **Relay SMS -> three-dot menu -> Add second role** and scan an invite for the missing role.
5. Click **Clear Invite** in the Admin Panel once devices appear (wait for **Push Ready** badges under **Devices**, or re-run **Run Integration Check**).

---

## Step 6 — Pair in Person, Approve Route & Forward

1. **Bilateral QR Pairing (in person):**
   - Open **Relay SMS -> three-dot menu -> Relay SMS -> three-dot menu -> Pair / Manage devices** (or tap **Pair Device**). Phones enrolled as **Both** choose **Pair to Receive from Sender** or **Pair to Send to Receiver** at the top (a device can never pair a slot with itself).
   - Sender taps **Show Sender Pairing QR**.
   - Receiver taps **Scan Sender QR**, scans Sender's QR, then Sender taps **Scan Receiver Reply QR** and scans Receiver's reply QR.
   - Read the 6-word + digit safety codes aloud together and tap **Confirm Codes Match** on both phones.
2. **Approve Route:** In the Admin Panel (**Pairs & Routes**), verify matching fingerprints and nonce hash, then click **Approve Route** (status becomes **Route Active Forever**).
3. **Enable Forwarding & Battery Exclusion:**
   - On Sender, open **Relay SMS -> three-dot menu -> Relay SMS -> SMS Relay Sending**, accept the privacy disclosure (while a window or Always On is active, **every** incoming carrier SMS newer than activation is forwarded—existing inbox history is never sent), and if paired with multiple receivers, toggle individual **Send to &lt;Receiver&gt;** switches as desired.
   - Set Android **Settings -> Apps -> Relay SMS -> Battery -> Unrestricted** on all phones (exclude from Samsung Sleeping / Deep sleeping apps).
4. **Timed Windows or Always On (Receiver / Both phone):**
   - Under **SMS Relay Receiving**, select senders under **From phones** (when paired with 2+ senders), pick **5 min**, **15 min**, **1 hr**, **24 hr**, or **Always On**, and toggle **Relay Receiving** on -> confirm with **`BIOMETRIC_STRONG`**.
   - Incoming texts appear in **Received Messages** strictly below the controls (up to `50` encrypted items, `24h` expiry, 1-tap OTP copy marked `EXTRA_IS_SENSITIVE`). Because relayed texts never enter Android Telephony or `SmsReceiver`, even **Both**-mode cross-sharing has zero forwarding loops.
   - Toggle **Relay Receiving** off anytime (closes local grants and clears the receiver feed immediately without a biometric prompt; for a single active sender, an optional biometric prompt lets you send an immediate signed close). When all windows expire or close, the feed auto-clears cleanly.

## Rolling Back Anytime (Sender Phone)

Open **Android Settings -> Apps -> Default apps -> SMS app** and switch back to Google Messages or your carrier SMS app. Every SMS received while using Relay SMS remains stored in Android's standard Telephony database.
