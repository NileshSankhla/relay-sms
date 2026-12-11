# Limitations & Honest Risk Disclosure

Relay SMS v2 reduces reliance on the relay server and enforces time-limited receiver consent, but **it cannot defend against every threat or platform behavior**. Read these limitations carefully before relying on it.

## 1. Threats Out of Scope (Not Protected Against)

- **Compromised operating system or physical unlocked phone:** If malware, spyware, or an unauthorized user has root access or unlocked access to the sender phone, they already have direct access to Android's SMS database and notifications. Likewise, anyone holding an unlocked receiver phone during an open window—or looking over the shoulder—can read the screen (though `FLAG_SECURE` blocks screenshots/screen recording and codes auto-clear after 45s viewed / 10m unviewed).
- **Network / metadata observation:** Per [`docs/DECISIONS.md`](docs/DECISIONS.md) (Certificate Pinning Q1), apps rely on Android's system trust store (`usesCleartextTraffic="false"`) without hardcoded leaf/CA pins so CA rotations never lock out phones. A passive or active network observer, relay operator, or Firebase sees IP/timing metadata and blob sizes, and can delay or drop packets.
- **Carrier, SS7, or SIM-swap attacks:** End-to-end sealing starts *after* a standard cellular SMS reaches the sender phone's Telephony provider.
- **Insider / paired receiver misuse inside an open window:** While a window is open and forwarding is enabled on the sender, **every** incoming SMS (not just OTPs) is forwarded to the paired receiver without content filtering. A malicious or compromised receiver could copy a displayed code with another camera.
- **Keystore rollback edge cases on uncooperative OEM filesystems:** Encrypted state uses hardware-bound keys, integrity checksums, and monotonic counters, which detect corrupt files or naive copies when counters survive, but a full backup/filesystem snapshot restore outside Android Keystore revocation bounds may not be detectable on every device without remote attestation.

## 2. Platform & Operational Constraints

- **RCS (Rich Communication Services) bypasses SMS apps:** Google Messages handles RCS chats over data/Jibe rather than standard SMS Telephony. Any sender phone *must* disable RCS chats in Google Messages (`Settings -> RCS chats -> OFF`), otherwise incoming RCS codes/messages will arrive in Google Messages instead of Relay SMS.
- **OEM aggressive battery optimization (Samsung, Xiaomi, etc.):** Doze mode or OEM "Deep Sleeping Apps" restrictions can delay FCM wakes or WorkManager retries on both phones. Keep both Relay SMS apps excluded from battery restrictions (`Unrestricted` battery usage) on physical phones. During an open window on the receiver, `WindowForegroundService` (`remoteMessaging`) mitigates push delays by polling every 15 seconds.
- **Supabase free-tier inactivity pause:** Supabase pauses inactive free-tier projects after ~7 consecutive days without database/API activity. If a self-hosted project pauses, enrollment, sync, and window messages will fail (`5xx`/network error) until unpaused in the Supabase Dashboard (or kept active via a periodic health ping / paid tier).
- **Single-use delivery ("at-most-once" OTP sink):** Receiver commits replay state before passing the decrypted OTP to the UI one-shot sink. A process crash between replay commit and screen render drops that OTP by design (the user simply requests a new code).
- **Admin session timeouts & self-hosting setup:** Admin sessions require email + password + TOTP (`aal2`), keep credentials in browser RAM only, and lock after 10 minutes of inactivity.

## 3. Current Verification Status (Not Yet Verified on Physical Hardware)

Until Stage 7 real-phone testing completes on target devices, the following remain **NOT VERIFIED** on physical phones and keep the deployment verdict at **NO-GO**:
- End-to-end physical-device cellular SMS capture -> sealed upload -> FCM wake -> physical receiver display under carrier cellular latency and lock-screen states.
- OEM-specific background execution limits, dual-SIM real carrier slot routing, and physical rollback from Relay SMS Sender back to OEM/Google Messages.
- Live cold-start process-death restoration (`FIX-3`) on physical devices.
- Fresh-eyes Stage 6 adversarial audit of the complete integrated repository.
