# Relay SMS v2 Threat Model

Relay SMS v2 protects incoming SMS verification codes in transit over the public internet using bilateral human-verified identity pinning, end-to-end cryptographic sealing (`Ed25519` + X25519 `crypto_box_seal`), hardware Keystore separation, receiver-signed timed consent windows, and strict separation of Sender (`ROLE_SMS`) and Receiver (zero SMS permissions) APKs.

## 1. Assets & Actors

- **Protected Assets:** SMS plaintext bodies and sender addresses, device 32-byte bearer credentials (`SHA-256` digested on relay), pinned peer Ed25519 signing / X25519 box keys, local monotonic grant/replay ledger, one-shot receiver clipboard/screen state, and Supabase admin TOTP sessions.
- **Actors:**
  - **Sender Owner:** Holds `apps/sender` as default SMS app; controls global forwarding toggle, enablement watermark, and SIM scope.
  - **Receiver Owner:** Holds `apps/receiver`; controls time-limited consent windows (5/10/15 min, max 30 min session) gated by `BIOMETRIC_STRONG`.
  - **Instance Admin:** Single owner account (`auth.users` allowlisted in `relay_private.admins`, enforcing TOTP `aal2` MFA) managing invites, route approvals, and device revocation via the zero-dependency static Admin Panel.
  - **Untrusted Network / Relay Operator / Cloud Provider / Stranger:** Can observe ciphertext metadata or attempt abuse if public source code is deployed without proper controls.

## 2. Trust Boundaries

| Boundary | What Crosses It | Control & Residual Risk |
| --- | --- | --- |
| **OS Telephony -> Sender Hook** | Assembled SMS body, sender address, SIM `subId`, wall timestamp | Hook executes strictly *after* Telephony, local DB, and normal notification storage; fails closed inside `SafeHookRunner` so relay downtime never drops ordinary SMS. Requires an uncompromised sender OS. |
| **Admin -> Phone Setup (First Run)** | Public `InstanceConfig` (`relayUrl`, `supabaseUrl`, `supabasePublishableKey`, public Firebase options) + 64-hex single-use invite | Delivered via Setup QR (`V17-M..V25-M`) or `relaysms://setup#c=...` link. Never contains service-role keys or signing secrets. Phones validate strict `https://` URLs and expected `role`. |
| **In-Person Bilateral QR Pairing** | Device IDs, HTTPS relay origin, Ed25519 + X25519 public keys, labels, pairing nonce (`blake2b("relaysms/v2/fp\0" \|\| sign_pk \|\| box_pk)[0:16]`) | Both people confirm identical 6-word + digit safety fingerprints face-to-face before `confirmMatch()`, then Admin approves the route in Panel (`pair/confirm` transcripts must match). |
| **Phones <-> Supabase Edge (`relay`)** | HTTPS TLS (`usesCleartextTraffic=false`), 43-char `base64url` bearer token, `0x02 \|\| crypto_box_seal(...)` blobs (`218..8474` msg, `187` window/ack) | **Certificate Pinning Decision (Q1 / `docs/DECISIONS.md`):** System trust store without leaf/CA pins to avoid CA rotation lockouts. **Residual exposure:** Network observers and Supabase Edge see traffic timing, source IPs, pair routing IDs, and message sizes, and can delay/drop requests. |
| **Relay <-> FCM HTTP v1** | Device push token + fixed `{ w: "1" }` data-only high-priority wake | Relay never shares SMS bodies, addresses, grant IDs, or sender IDs with Google FCM. Push tokens causing permanent rejections (`404 UNREGISTERED`, `403 SENDER_ID_MISMATCH`, `400 INVALID_ARGUMENT` on `message.token`) are evicted cleanly. |
| **Receiver Keystore & UI** | Wrapped identity keys, sealed local state, transient decrypted OTP | Receiver Ed25519 signing key uses `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)`, requiring a `BIOMETRIC_STRONG` fingerprint prompt via `BiometricPrompt.CryptoObject` on every window open, extend, and signed close (local ledger close requires no key or prompt; permanently invalidated on new biometric enrollment). Box decryption key unlocks without user auth inside an open window. Screen sets `FLAG_SECURE`, notifications stay generic, clipboard marks `EXTRA_IS_SENSITIVE`, and plaintext wipes after 45s viewed or `min(expires_at, +10m)` unviewed. |
| **Admin Panel Browser <-> Supabase Auth & Relay** | Email/password + TOTP (`aal2`), `ADMIN_ORIGIN`-scoped CORS calls | Auth tokens, TOTP enrollment secrets, and invites exist strictly in RAM Map (`AdminSessionStore`, 10-min idle lock). Only non-secret public instance config is optionally saved in `localStorage` (`instance_store.ts`); URL fragments are stripped immediately via `history.replaceState`. |
| **Shared `github.io` Pages Origin Isolation** | Admin Panel origin (`https://<username>.github.io`) against browser Same-Origin Policy & `ADMIN_ORIGIN` CORS | Browser origins depend solely on `(scheme, host, port)` — **not path**. Any other GitHub Pages site or branch preview on `<username>.github.io` shares the same origin, can access `localStorage`, inherits `ADMIN_ORIGIN` CORS allowlisting, and could interact across open tabs/windows or register broad Service Workers. **Recommendation:** Bind a dedicated custom domain (e.g. `https://admin.yourdomain.example`) or separate static host and set `ADMIN_ORIGIN` exclusively to that origin. |

## 3. Consent & Anti-Abuse Invariants

1. **Consent Authority:** Only the receiver signs `"relaysms/v2/window\0"` grants. Sender refuses to build blobs without an unclosed, unexpired grant for a pinned receiver while holding `ROLE_SMS` with automatic network time enabled and zero clock jump (`> 2000ms` tolerance) or reboot (`bootId` mismatch clears outbox + closes held windows).
2. **Inclusive Grant Check:** Receiver accepts messages strictly when `issued_at <= created_at <= min(expires_at, closed_at)` against its local durable ledger (`120s` replay freshness window never widens consent).
3. **Relay Isolation & Rate Budgets:** Relay holds forced RLS on all `relay_private.*` tables (`anon` and `authenticated` direct queries denied), atomic revocation, `sent_ids` 2h deduplication, `200`-row per-recipient queue cap, and isolated budgets preventing unauthenticated noise from starving admin revocation.
4. **Unsigned Controls (`close`, `peer_revoked`):** Admin revocation/close emits unsigned JSON controls (`16`-byte ID, acked via `control-ack`). Controls can revoke keys or close windows (`fail-closed`), never open windows or forge plaintext.
5. **At-Most-Once Receiver Sink:** Replay protection commits *before* invoking the one-shot UI sink; a crash during rendering drops that single code rather than allowing replay.

## 4. Shared `github.io` Origin Guidance

When publishing the universal Admin Panel on GitHub Pages (`https://<username>.github.io/relay-sms/admin/`), the Relay Edge function validates `ADMIN_ORIGIN` using `new URL(ADMIN_ORIGIN).origin` (`https://<username>.github.io`), because browsers only send scheme + host in the `Origin` header. Any other repository published from the same GitHub account under `https://<username>.github.io/<other-repo>/` shares that exact same browser origin:
- It can read/overwrite `localStorage` (`instance_store.ts`, though Relay SMS excludes secrets/tokens from `localStorage` and memory-isolates sessions/TOTP/invites).
- It passes `Origin` CORS checks against the Relay Edge function if it sends requests from that account's origin.
- Any XSS or compromised script in a sibling Pages project on the same `<username>.github.io` host runs under the same origin and could abuse an active browser tab or Service Worker.

**Mitigation & Recommendation:** Attach a **dedicated custom domain** (e.g., via GitHub Pages Custom Domain + HTTPS + `ADMIN_ORIGIN=https://<custom-domain>` or Cloudflare Pages / Vercel single-app subdomain) so the Admin Panel never shares a browser origin with other static repositories. While testing on `<username>.github.io`, keep `relay-sms` as the only Pages site on that account or use `node tools/start_admin.mjs` locally (`https://127.0.0.1:4173`).
