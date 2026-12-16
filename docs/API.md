# Relay SMS v2 HTTP API

This API targets fresh v2 projects and covers all sixteen active relay operations (device enrollment, push registration, bilateral confirmation, mailbox send/list/fetch/ack, R14 control records and control-ack, and admin inventory/approval/revocation). The signed wire format is specified in [PROTOCOL.md](PROTOCOL.md). Mailbox send and fetch transport opaque `02 || sealed` blobs; the relay never parses, stores keys for, or decrypts message content.

## Envelope, errors and authorization

Paths are relative to the function mount (e.g., `/relay`). Health uses `GET /health` without a body. Admin endpoints accept exact-origin `OPTIONS` CORS preflight (`Access-Control-Allow-Methods: POST`, `Access-Control-Allow-Headers: Authorization, Content-Type`, status `204`). All other operations use `POST` with an `application/json` UTF-8 object and reject unknown fields (`strictObject`). The maximum streamed request length is **17500 bytes** for `/v2/mailbox/send` and **4096 bytes** for all other `POST` operations, including JSON overhead. Responses use `application/json`, `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, and `Vary: Origin`. URL query strings are rejected (`400`). Every error body has strictly `{"error":"request_failed"}`.

| Status | Meaning |
| --- | --- |
| 200 | Operation succeeded, including an idempotent retry or idempotent acknowledgement |
| 204 | Exact-origin admin CORS preflight (`OPTIONS` on `/v2/admin/*`) |
| 400 / 413 / 415 | Invalid query, UTF-8 encoding, or schema / oversized body / wrong media type |
| 401 | Missing/non-canonical/revoked device credential, or missing/invalid/expired admin JWT |
| 403 | Disallowed `Origin`, missing `aal2` MFA or admin allowlist membership, invalid invite, inactive route, wrong peer role/direction, or incompatible pairing |
| 404 / 405 | Unknown path, or a fetch of a blob that is absent, foreign, expired, from a revoked source, or not on an active route (indistinguishable) / wrong HTTP method |
| 429 | Applicable fixed-minute allowance exhausted, or recipient mailbox queue at 200-row cap |
| 503 | Failed dependency or unexpected RPC response shape |

A device bearer is exactly 43 canonical base64url characters without padding, encoding 32 raw random credential bytes. Its SHA-256 digest is the database lookup key. Admin calls require a verified asymmetric (`ES256`/`RS256`) tenant JWT with `aud = "authenticated"`, `role = "authenticated"`, `aal = "aal2"`, and an allowlisted `sub` UUID. Browser `Origin` is only permitted on `/v2/admin/*` and must exactly match the configured `ADMIN_ORIGIN`. `GET /health` bypasses the database and budgets. Enrollment requires a valid invite and no bearer.

## Types

ID and FP are 32 lowercase hex characters. HASH and INVITE are 64 lowercase hex characters. Time is a nonnegative integer in Unix milliseconds. Role is sender or receiver. Label is 1–32 Unicode code points without control characters or unpaired surrogates. All example objects describe field names and types. OK denotes `{"ok":true}`.

| Record | Fields |
| --- | --- |
| Confirmation | nonce_hash HASH, self_fp FP, peer_fp FP |
| Installation | id ID, role Role, label Label, revoked boolean, has_push_token boolean |
| Route | sender ID, receiver ID, active boolean, sender_confirmation and receiver_confirmation each a Confirmation or null |
| Blob metadata | id ID, from ID, kind msg, window or ack |
| Control | id ID, type close or peer_revoked, peer ID, issued_at_ms Time |

## Operations

| Method and path | Request | Success response and scope |
| --- | --- | --- |
| GET /health | No body | OK. Public, no database or budget call. |
| POST /v2/admin/create-invite | role, label, optional ttl_minutes integer 0 or 1–525600 (default 10080; 0 = non-expiring) | {invite: INVITE}. Admin only. Returns the secret once. The database receives only its digest. |
| POST /v2/enroll | invite INVITE, credential_hash HASH | {id: ID}. A random 16-byte installation ID. The invite supplies the role and label. Invalid, consumed, expired and conflicting redemptions share a generic failure. |
| POST /v2/push-token | token string, 1–2048 printable non-space ASCII characters | OK. Replaces the active device's own wake token. Registration only. |
| POST /v2/pair/confirm | peer_id ID plus all three Confirmation fields | OK. Both devices must be active and have opposite roles. Exact retries are permitted. Unpairing is required to replace an existing confirmation. |
| POST /v2/admin/approve-route | sender ID, receiver ID, nonce_hash HASH, sender_fp FP, receiver_fp FP | OK. Both directional confirmations must agree with each other and this exact admin-reviewed transcript. Approving an already approved matching route is idempotent. |
| POST /v2/admin/registry | {} | {fcm_configured: boolean, installations: Installation[], routes: Route[]}. Fingerprints are display metadata. |
| POST /v2/mailbox/list | `{}` | `{blobs: BlobMetadata[], control: Control[]}`. Own unexpired rows only (`msg` 60m, `window`/`ack` 30m, `control` 24h), ordered oldest-first by timestamp then ID. Blob metadata requires correct kind direction, non-revoked source, and active route. Control delivery works after a route is disabled. No payload or token is returned. |
| POST /v2/mailbox/ack | `{id: ID}` | OK. Deletes only a blob addressed to the caller. Repeated, absent and foreign IDs return the same response. |
| POST /v2/mailbox/control-ack | `{ids: ID[]}` (0–50 IDs) | OK. Deletes only controls addressed to the caller matching `control[].id`. Repeated, duplicate, absent and foreign IDs are indistinguishable. Devices must apply effects durably before acknowledging. |
| POST /v2/admin/close-window | `{sender: ID, receiver: ID}` | OK. Issues a `close` control (`id`, `type="close"`, `peer`, `issued_at_ms`) to each end of an active route. An absent or inactive target is a no-op. |
| POST /v2/admin/revoke-installation | `{id: ID}` | OK. Retires the credential and push token, removes mailbox rows and confirmations, deactivates routes, emits `peer_revoked` controls to counterparts, and records the admin audit row atomically. |
| POST /v2/admin/unpair | `{sender: ID, receiver: ID}` | OK. Clears pending or approved confirmation state, disables the route, removes affected queued blobs and emits `peer_revoked` controls to both ends. |
| POST /v2/admin/audit-list | `{}` | `{entries: [{action: string, at_ms: Time}, …]}`. Latest 100, newest first. |
| POST /v2/mailbox/send | `{to: ID, kind: "msg"\|"window"\|"ack", client_msg_id: ID, blob: hex}` | OK (`{"ok":true}`; internal wake token is never returned to the caller). Hex wire length: `msg` 218–8474 bytes (436–16948 hex), `window`/`ack` 187 bytes (374 hex), first byte `02`. Direction: `msg` and `ack` go sender→receiver, `window` goes receiver→sender on an active route between non-revoked peers. Duplicate `client_msg_id` within 3h is an idempotent no-op without re-waking (even after ack). HTTP `429` if recipient has 200 queued rows or device send budget spent. When FCM HTTP v1 permanently rejects the target's wake token (`404` with detail `errorCode: "UNREGISTERED"`, `403` with `errorCode: "SENDER_ID_MISMATCH"`, or `400 INVALID_ARGUMENT` with a `BadRequest` `fieldViolations` entry for `message.token`), the Edge handler calls `public.relay_drop_push_token(stale_token)` (`service_role` only, migration `202612090001_drop_stale_push_token.sql`) best-effort without failing `/v2/mailbox/send` or logging tokens; bare `404 NOT_FOUND`, non-`message.token` `400 INVALID_ARGUMENT`, and transient errors keep the token, increment `fcmKeptErrorCounts`, and log strictly the error code only. |
| POST /v2/mailbox/fetch | `{id: ID}` | `{id, from, kind, blob}` (`hex` lowercase, matching the send ceilings). Only addressee, before TTL (`msg` 60m, `window`/`ack` 30m), on an active route from a non-revoked source. Does not delete; call `/v2/mailbox/ack` after durable local commit. |

## Budgets

Credential lookup precedes device budgeting. Failed lookups use only authfail (120/minute per trusted IP, or one fallback counter). Each active device has 60/minute per operation (send 60, fetch 120). Each allowlisted MFA admin has 60/minute per operation, increased to 240/minute separately for revoke, close and unpair. Enrollment has separate allowances (30/minute globally and 10/minute per trusted IP when available). These classes share no counters. A budget-store error fails the request closed. The shipped adapter provides no trusted ingress address and ignores caller-supplied forwarding headers.
