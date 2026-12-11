# Stage 1c — rulings register

R1–R13 supersede the original review questions. “Resolved” records the owner’s normative decision. It does not mean that an application or hosted relay has passed acceptance. The residual implications below are explicit and do not override the rulings.

| ID | Status | Ruling and resulting contract |
| --- | --- | --- |
| C01 | Resolved — R1/R13 | Both devices use automatic network time. Compare signed creation time to exact inclusive receiver-clock edges; the 120-second replay allowance does not extend consent. Two clock readings cannot establish physical simultaneity. |
| C02 | Resolved — R2/R13 | The message names the exact 16-byte grant after its message ID. Require the recorded pair and interval. Keep records at least 20 minutes past the later of close and expiry. Unknown or lost records reject. |
| C03 | Resolved — R3 | Signed close uses equal timestamps, skips future expiry, and affects a pair only above its sequence high-water mark. Unsigned close immediately shuts the pair and establishes a local processing-time cutoff for subsequent opens. |
| C04 | Resolved — R4/R11 | The three device blob kinds use version byte 02 followed by a seal. The relay returns unsigned control records separately in the list response. Treat kind as untrusted. Require verified family, type and domain for signed objects. Unsigned control can only reduce exposure. |
| C05 | Resolved — R5 | No wire session ID or sender session tracking. Sender enforces each individual grant span. Receiver enforces the 30-minute cap and reauthenticates for a new session. |
| C06 | Resolved — R6 | The device generates raw credential bytes and registers only their digest. Canonical 43-character unpadded base64url is for later device bearers. Enrollment returns only the relay-generated installation ID. Admin uses a Supabase Auth session. |
| C07 | Resolved — R6/R7/R12 | Installation IDs are 32 lowercase hex characters. All binary JSON fields are lowercase hex. QR schema, decoded-byte ceilings, 200-row recipient cap and enrollment/health budget rules are fixed. |
| C08 | Resolved — R2 | A’s header with B’s signature rejects. B’s authentic message under B’s own recorded grant accepts. Both are golden cases. |
| C09 | Resolved — R8 | Two permitted truncation flags, UTF-8 code-point boundaries, strict lengths, no trailing bytes, bounded positive lifetime, time values below 2^53 and positive bounded open spans. |
| C10 | Resolved — R9 | Revocation guarantees require honest server enforcement. Endpoint protection requires uncompromised devices. Offline receipt of notices is asynchronous. |
| C11 | Resolved — R9 | No message text, device credentials, private keys or sealed blobs in logs or DB exports. FCM tokens are allowed at rest, never logged, deleted on revoke. Enforce local expiry at view/resume; background purge is best effort. |
| C12 | Resolved — R10 | Compare deterministic fields/signatures directly. Open committed randomized ciphertext to verify it; fresh encryptions may differ. |

## Consequences requiring explicit attention

1. **Capacity resolved by R12.** Address and body may reach their maxima together. The 8474-byte message fits. The 8475-byte fixture fails at admission. Window and ack ceilings remain 187 bytes.
2. **R3 clock ordering.** “Earlier” is a strict comparison. An equal timestamp does not fail this cutoff alone. A receiver clock ahead of the sender can timestamp a previously issued open at or after the sender’s later close-processing time. Automatic time does not make the wall-clock cutoff a causal ordering proof; the receiver still performs R1’s named-grant check.
3. **Control delivery resolved by R11.** Only admin endpoints and revocation generate list controls. They expire after 24 h and are deleted on acknowledgement. The receiver can apply a close or remove trust and purge peer history without the relay holding a box key. The record identifies the peer and the action. A future API specification must define the control acknowledgement request encoding.
4. **Consent evidence supplied by R13.** Seven signed and sealed ledger cases distinguish the two accepted inclusive endpoints from three one-millisecond violations, another sender’s grant and a dropped record for the correct pair.
