# Owner Setup & Real-Phone Test Checklist

Short end-to-end checklist for real hardware (`v0.9.0-rc.2` or newer). Release and daily-use verdict stays **NO-GO** until Steps 1–16 pass with synthetic SMS on your actual phones.

1. **Bootstrap first admin** (from repo root; run `npx --yes supabase --version` once first if `supabase` is not on your shell `PATH`):
   ```bash
   node tools/bootstrap_admin.mjs --ref <20-char-supabase-project-ref> --allow-unlisted
   ```
   Enter admin email and hidden password (>= 12 chars) when prompted. Wait for `Admin ready: sub=...`.
2. **Open the setup link:** Open your saved URL from `~/Desktop/relaysms-admin-setup-link.txt` (`https://nileshsankhla.github.io/relay-sms/admin/#c=...`). Confirm **Instance target loaded** appears (the URL fragment clears automatically).
3. **Sign in with TOTP:** Enter email + password -> **Continue to MFA** -> scan the TOTP QR into an authenticator app -> verify the 6-digit code (**Verify & Enable TOTP**) to reach `aal2`.
4. **Issue invites:** Under **Enrollment Invites**, issue one **`receiver`** invite and one **`sender`** invite (**Device Label** 1–32 chars -> **Issue Invite**). Leave each **Phone Setup QR & Link** ready to scan.
5. **Install APKs:** Download `relaysms-sender-v0.9.0-rc.2.apk`, `relaysms-receiver-v0.9.0-rc.2.apk`, and `SHA256SUMS.txt` from <https://github.com/NileshSankhla/relay-sms/releases/tag/v0.9.0-rc.2>, verify `sha256sum -c SHA256SUMS.txt` (cert SHA-256 `b038b972f202c56beead539ae9c218ee4ba94b31fa9dfa6bb688678bf8b615ea`), confirm strong biometric (`Class 3` fingerprint) is enrolled on the receiver phone, and install Receiver on the receiver phone and Sender on sender phone(s).
6. **Turn RCS off (Sender phone):** Open **Google Messages -> profile icon -> Messages settings -> RCS chats -> Turn on RCS chats: OFF**.
7. **Set Default SMS role (Sender phone):** Open **Relay SMS** -> walk setup wizard -> check RCS off confirmation -> tap **Set Relay SMS as Default SMS App** (`Default SMS Role: HELD`), and allow Notifications and Dual-SIM Info.
8. **Scan Setup QR & enroll:**
   - Receiver: tap **Scan Setup QR** (or paste `relaysms://setup#c=...`), enter phone name, tap **Enroll & Create Keys**, approve the `BIOMETRIC_STRONG` prompt.
   - Sender (Wizard Step 4): tap **Scan Setup QR** (or paste `relaysms://setup#c=...`), confirm phone name, tap **Enroll Sender Phone**, verify relay health check passes.
   - Click **Clear Invite** in Admin Panel once both devices enroll.
9. **Pair in person:**
   - Receiver: **Pair -> Scan Sender QR**.
   - Sender: **Menu -> Pair Receiver -> Start Bilateral QR Pairing**.
   - Scan Sender QR with Receiver -> scan Receiver's reply QR on Sender (**2. Scan Receiver's Reply QR**) -> read the 6-word + digit safety code aloud together -> tap **Fingerprints Match — Confirm** on both phones.
10. **Approve route:** In Admin Panel **Pairs & Routes**, confirm fingerprints and nonce hash match, then click **Approve Route**.
11. **Enable forwarding (Sender phone):** Open **Menu -> Relay Forwarding -> Enable SMS forwarding** and choose SIM scope. Read and confirm the privacy notice:
    > **Notice:** While a paired receiver opens a window, **every incoming text message on the sender phone — including personal, bank, and family texts — appears on the receiver phone**. Existing messages already in your inbox are never forwarded, and you can switch forwarding off anytime.
12. **Battery Unrestricted (both phones):** Open Android **Settings -> Apps -> App info -> Battery -> Unrestricted** for both **Relay SMS** and **Relay SMS Receiver** (on Samsung One UI, also exclude both from Sleeping / Deep sleeping apps).
13. **Open a 5-minute window (Receiver phone):** Open **Consent** -> pick sender -> tap **5 min** -> approve the **`BIOMETRIC_STRONG`** fingerprint prompt (`setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)` prompts on every window open, extend, and signed close). Confirm persistent **Consent window open** notification appears.
14. **Test with synthetic SMS:** From another phone, send a synthetic SMS (e.g. `Relay test code 482910`) to the sender phone; verify the generic alert arrives on Receiver (**Code** tab shows sender, time, code; auto-clears after `45s` viewed or `min(expires_at, +10m)` unviewed).
15. **Close window:** Tap **CLOSE WINDOW NOW** on Receiver (closes local ledger immediately without requiring a biometric prompt; you can confirm or cancel the optional signed close notice to the sender). Send another test SMS and verify it stays local on Sender and does **not** appear on Receiver.
16. **Roll back default SMS:** Open **Android Settings -> Apps -> Default apps -> SMS app**, switch back to Google/Samsung Messages, and verify all SMS received during the test appear in your normal inbox.
