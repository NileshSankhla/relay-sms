# Owner Setup & Real-Phone Test Checklist

Short end-to-end checklist for real hardware (`apps/relay` unified APK `in.relaysms.v2`). Release and daily-use verdict stays **NO-GO** until Steps 1–16 pass with synthetic SMS on your actual phones.

1. **Run the all-in-one setup wizard** (from repo root after `supabase login` or `npx --yes supabase login`):
   ```bash
   node tools/setup_wizard.mjs --ref <20-char-supabase-project-ref> --origin https://<your-username>.github.io --allow-unlisted
   ```
   Supply DB password (hidden), `google-services.json`, optional FCM service-account JSON, and admin email + hidden password (>= 12 chars). Confirm `Live Edge /health: OK` and open the printed `#c=...` link.
2. **Verify Supabase Auth dashboard toggles:** Using the dashboard URLs printed by the wizard (or in Setup Wizard Step 1), confirm **Enable Sign Ups = OFF** (`auth/providers`) and **TOTP MFA = ON** (`auth/mfa`), and verify legacy `anon`/`service_role` keys are disabled (`settings/api-keys`).
3. **Sign in with TOTP & run Integration Check:** Open the `#c=` link (fragment clears automatically), enter email + password -> **Continue to MFA** -> scan TOTP QR -> **Verify & Enable TOTP** (`aal2`). Click **Run Integration Check** and verify Edge Health/CORS, Auth, Admin MFA, and FCM Secrets all show **PASS**.
4. **Issue enrollment invites:** Under **Enrollment Invites**, issue one **`receiver`** invite and one **`sender`** invite (pick an expiry preset such as `7 days` or `Never expire`, enter a 1–32 char label -> **Issue Invite**). Remember: invites only unlock initial onboarding—paired devices stay linked forever.
5. **Install the unified APK on both phones:** Download `relaysms-<tag>.apk` and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/NileshSankhla/relay-sms/releases), verify `sha256sum -c SHA256SUMS.txt`, confirm a `Class 3` strong biometric is enrolled on the **Receiver** phone, and install that same `Relay SMS` APK (`in.relaysms.v2`) on **both** phones.
6. **Turn RCS off (Sender phone):** Open **Google Messages -> profile icon -> Messages settings -> RCS chats -> Turn on RCS chats: OFF**.
7. **Onboard Receiver phone:** Open **Relay SMS** -> tap **Scan Admin Setup QR** (or paste `relaysms://setup#c=...`), confirm phone name, tap **Enroll Receiver with Biometric**, approve the `BIOMETRIC_STRONG` prompt, and allow Notifications when asked.
8. **Onboard Sender phone:** Open **Relay SMS** -> tap **Scan Admin Setup QR** (or paste `relaysms://setup#c=...`), confirm phone name, tap **Enroll Sender Phone**. On **Messages** / **Diagnostics**, tap **Set Default SMS** (`ROLE_SMS`), grant Notifications / Phone State / Contacts permissions, and tap **I Turned Off RCS**. Click **Clear Invite** in the Admin Panel and verify both devices show **Push Ready**.
9. **Pair in person:**
   - Sender: **Pair -> Start Bilateral QR Pairing**.
   - Receiver: **Pair -> Scan Sender QR** -> scan Sender's QR.
   - Sender: **2. Scan Receiver's Reply QR** -> scan Receiver's reply QR.
   - Read both 6-word + digit safety codes aloud together and tap **Safety Codes Match — Confirm** on both phones.
10. **Approve route:** In Admin Panel **Pairs & Routes**, confirm matching fingerprints and nonce hash, then click **Approve Route** (status becomes **Route Active Forever**).
11. **Enable forwarding (Sender phone):** Open **Relay -> Enable SMS Relay Forwarding**, choose SIM scope (`All SIMs` or specific slot), and accept the privacy disclosure:
    > **Notice:** While a paired receiver has an active window or Always On enabled, **every incoming SMS on this phone — including personal, bank, and alert texts — is sealed and sent to that receiver**. Existing messages already in your inbox are never forwarded, and you can switch forwarding off anytime.
12. **Battery Unrestricted (both phones):** Open Android **Settings -> Apps -> Relay SMS -> Battery -> Unrestricted** on both phones (on Samsung One UI, also exclude **Relay SMS** from Sleeping / Deep sleeping apps).
13. **Test Timed Window (`5 min`) + multi-SMS feed (Receiver phone):** Open **Windows** -> pick sender -> tap **5 min** -> approve the **`BIOMETRIC_STRONG`** fingerprint prompt. Confirm persistent **Relay consent window open** notification appears and Receiver shows **Sender Acknowledged ✓** (and Sender shows the live **Window Open** banner).
14. **Send two synthetic SMS & verify feed:** From a third phone, send two SMS (`Relay test code 482910` and `Second code 918273`) to the Sender phone; verify both appear on Receiver's **Feed** tab (up to 50 items, 24h auto-expiry, generic `"Relayed SMS ready"` lockscreen alert, 1-tap OTP copy marked `EXTRA_IS_SENSITIVE`).
15. **Test Always On (Forever) across process death/reboot & Close:** Toggle **Always On (Forever)** with `BIOMETRIC_STRONG`, force-stop or reboot Sender/Receiver, send a test SMS, and verify forwarding still succeeds without reopening the app. Then tap **Close / Pause Now** on Receiver (closes local grant and clears feed immediately with zero biometric prompt; optionally send signed close notice) and verify subsequent SMS stay local on Sender.
16. **Roll back default SMS:** Open **Android Settings -> Apps -> Default apps -> SMS app**, switch back to Google/Samsung Messages, and verify all SMS received during the test appear intact in your normal inbox.
