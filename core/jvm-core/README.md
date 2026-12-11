# Relay SMS Stage 3c JVM Verification, Consent & Transfer Core

This module builds atop Stage 2c (`df34cfb`) and Stage 3b (`97b0dd5`), completing the end-to-end phone-side message pipeline on the JVM:

> captured SMS -> signed/sealed blob -> persistent retry outbox -> relay -> verified & delivered to one-shot `PlaintextSink` -> ack

The module targets **JVM 21** and abstracts all libsodium operations behind `Crypto` (`lazysodium-java:5.2.0` is isolated to `testImplementation`; Stage 4 Android supplies `lazysodium-android:5.2.0` and targets `minSdk 34`). Android API 33/34-only helpers (`java.util.HexFormat`, `InputStream.readNBytes`) have been stripped from `jvm-core`.

## Verification

From the repository root, run `jvm-core/verify-offline.sh` with a populated Gradle cache:

```sh
JAVA_HOME=/path/to/jdk21+ GRADLE_BIN=/path/to/gradle-9.8.2 bash jvm-core/verify-offline.sh
```

The script constructs an isolated temporary offline Maven repository from `~/.gradle/caches/modules-2/files-2.1` (or `GRADLE_ARTIFACTS`) and executes `gradle --no-daemon --offline -p jvm-core clean test`.

## Implemented in Stage 3c

- **Crypto SPI & API-34 cleanup (`O5`)**: `Crypto` interface isolates Ed25519 signing, X25519 sealed boxes, and BLAKE2b-256 hashing (`LazysodiumCrypto` in tests only). Replaced `HexFormat` and `InputStream.readNBytes` with pure-Kotlin hex helpers and bounded chunk reads (`readBoundedBytes`).
- **Sender pipeline (`C4`)**:
  - `MessageBuilder`: checks `!isFailed`, `Protocol.observe()`, active open grant, UTF-8 code-point boundary truncation (`flags` bit 0 = body truncated, bit 1 = address truncated), rejects lone surrogates, signs `relaysms/v2/msg\0 || P`, seals `0x02 || crypto_box_seal(P || sig)`, zeroes sensitive buffers in `finally`. Message lifetime defaults to `DEFAULT_MSG_LIFETIME_MS` (5 min, range `2..15` min) independent of grant expiry.
  - `Outbox`: stores ONLY sealed blobs + metadata (`bootId`, `expiresAt`, `attempts`, `nextRetryElapsed`) in `StateStore`; retries same `blob` and `client_msg_id` until `expires_at`; backs off on HTTP `429` or transient I/O errors without setting `Protocol.failed`; survives natural grant expiry; enforces `OUTBOX_CAP_PER_RECEIVER = 50` (refuses to build at cap, counts drops locally in `OutboxStatus`); immediately purges unsent entries on signed close, control close, `peer_revoked`, `unpair`, SMS role loss, clock jump, and `boot_id` change (even across restart).
- **Receiver pipeline (`C5`)**: `Protocol.receiveMessage(blob, PlaintextSink)` verifies in strict `PROTOCOL.md` order, commits `seen/$msg` atomically before invoking the one-shot `PlaintextSink`, and zeroes `ReceivedMessage.address`/`body` in `finally`. `ReceiverPipeline.sync` processes & acknowledges R14 controls first, fetches & delivers messages once, leaves local/store failures unacked, and keeps relay network errors transient.
- **Open items closed (`O1`–`O5`)**:
  - `O1`: `Protocol.verify` preserves active windows across pre-signature/unrelated rejections (`junk`, wrong-recipient, unknown peer, bad signature, `old_seq`); only `clock_or_role`, `clock_jump`, reboot, role loss, valid closes/revocations, or storage/key failures clear them.
  - `O2`: `Protocol.checkAck` accepts acks matching any unexpired, unclosed grant of that `(sender, pair)` in the ledger (replay check intact).
  - `O3`: `Protocol.isFailed` accessor exposes permanent instance fail-closed state (`storage_or_key`); fresh process/instance restart recovers closed; relay HTTP/I/O errors stay transient.
  - `O4`: Snapshot rollback limitations documented in `docs/PROTOCOL.md`.
- **Relay transport & fake parity (`C7`, `C7a`)**: Added `SignalKind.MSG`, per-kind blob bounds (`218..8474` msg, `187` window/ack), 15-min `msg` TTL, `revoke`/`unpair`/`closeWindow` in `MemoryRelay`, and shared [fixtures/relay-conformance.json](../fixtures/relay-conformance.json) exercised against both `MemoryRelay` and the SQL/handler suite.
