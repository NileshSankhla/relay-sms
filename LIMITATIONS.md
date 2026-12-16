# Limitations & Honest Risk Disclosure

Relay SMS v2 reduces reliance on the relay server and enforces receiver-signed consent grants, but **it cannot defend against every threat or platform behavior**. Read these limitations carefully before relying on it.

## 1. Threats Out of Scope (Not Protected Against)

- **Compromised operating system or physical unlocked phone:** If malware, spyware, or an unauthorized user has root access or unlocked access to the sender phone, they already have direct access to Android's SMS database and notifications. Likewise, anyone holding an unlocked receiver phone during an active Timed Window or **Always On** session—or looking over the shoulder—can view up to `50` recent messages stored in `RelayedFeedStore` (`24h` auto-expiry), though `FLAG_SECURE` blocks screenshots/screen recording and **Close / Pause Now** or **Clear All** wipes the feed immediately.
- **Continuous exposure in Always-On mode:** When **Always On (Forever)** is toggled on in Receiver mode and Sender forwarding is enabled, **every** incoming SMS (not just verification codes) is forwarded continuously across restarts and reboots without re-prompting biometrics until explicitly closed, paused, unpaired, or revoked. Use Timed Windows (`5m`, `15m`, `1h`, `24h`) whenever continuous background forwarding is not needed.
- **Unified APK manifest permissions (`D7`):** Because `in.relaysms.v2` ships as one APK supporting Sender `ROLE_SMS` mode, `AndroidManifest.xml` declares SMS/Telephony permissions (`READ_SMS`, `WRITE_SMS`, `SEND_SMS`, `RECEIVE_SMS`, etc.). In Receiver mode, the app never requests runtime SMS permissions or `ROLE_SMS`, and `RelaySmsHook` short-circuits immediately (`mode != SENDER`), trading strict compile-time manifest permission isolation (`D7`) for single-app simplicity.
- **Network / metadata observation:** Per [`docs/DECISIONS.md`](docs/DECISIONS.md) (Certificate Pinning `D3`), apps rely on Android's system trust store (`usesCleartextTraffic="false"`) without hardcoded leaf/CA pins so CA rotations never lock out phones. A passive or active network observer, relay operator, or Firebase sees IP/timing metadata and blob sizes, and can delay or drop packets.
- **Carrier, SS7, or SIM-swap attacks:** End-to-end sealing starts *after* a standard cellular SMS reaches the sender phone's Telephony provider.
- **Insider / paired receiver misuse inside an active grant:** While a window or Always On is active and forwarding is enabled on the sender, **every** incoming SMS newer than activation is forwarded to the paired receiver without content filtering. A malicious or compromised receiver could photograph displayed messages with another camera.
- **Keystore rollback edge cases on uncooperative OEM filesystems:** Encrypted state and feed files use hardware-bound keys, integrity checksums, and monotonic counters, which detect corrupt files or naive copies when counters survive, but a full backup/filesystem snapshot restore outside Android Keystore revocation bounds may not be detectable on every device without remote attestation.

## 2. Platform & Operational Constraints

- **RCS (Rich Communication Services) bypasses SMS apps:** Google Messages handles RCS chats over data/Jibe rather than standard SMS Telephony. Any sender phone *must* disable RCS chats in Google Messages (`Settings -> RCS chats -> OFF`), otherwise incoming RCS codes/messages will arrive in Google Messages instead of Relay SMS.
- **OEM aggressive battery optimization (Samsung, Xiaomi, etc.):** Doze mode or OEM "Deep Sleeping Apps" restrictions can delay FCM wakes, `goAsync()` cold syncs, or WorkManager retries on both phones. Keep `Relay SMS` excluded from battery restrictions (`Unrestricted` battery usage) on physical phones. While a receiver grant is active, `WindowForegroundService` (`remoteMessaging`) mitigates push delays by polling every **15 seconds** during Timed Windows and every **60 seconds** in Always-On mode.
- **MMS attachment media is local-only:** Sender mode downloads and stores local MMS/group messages in Android Telephony via `org.fossify:mmslib` so daily messaging works, but relay forwarding remains text-SMS-only (MMS attachments are not relayed).
- **Supabase free-tier inactivity pause:** Supabase pauses inactive free-tier projects after ~7 consecutive days without database/API activity. If a self-hosted project pauses, enrollment, sync, and window messages will fail (`5xx`/network error) until unpaused in the Supabase Dashboard (or kept active via a periodic health ping / paid tier).
- **Single-use delivery ("at-most-once" feed commit):** Receiver commits replay state (`seen/<msg>`) before invoking `RelayedFeedModel.accept(...)`. A crash between replay commit and encrypted feed persistence drops that single message by design (the user simply requests a new code).
- **Admin session timeouts & self-hosting setup:** Admin sessions require email + password + TOTP (`aal2`), keep credentials in browser RAM only, and lock after 10 minutes of inactivity.

## 3. Current Verification Status (Not Yet Verified on Physical Hardware)

Until Stage 7 real-phone testing completes on target devices, the following remain **NOT VERIFIED** on physical phones and keep the deployment verdict at **NO-GO**:
- End-to-end physical-device cellular SMS capture -> sealed upload -> FCM wake -> physical receiver display under carrier cellular latency, Always-On process restarts/reboots, and lock-screen states.
- OEM-specific background execution limits, dual-SIM real carrier slot routing, local MMS reception/send on physical carriers, and physical rollback from Relay SMS Sender back to OEM/Google Messages.
- Live cold-start process-death restoration on physical devices.
- Fresh-eyes Stage 6 adversarial audit of the complete integrated repository.
