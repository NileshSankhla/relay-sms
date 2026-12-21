# ADR 0001: Seal message payloads on the sender

## Context

Relay SMS needs a server to route messages between phones, but the server and push provider should not receive readable SMS content.

## Decision

The sender signs each protocol message and seals its content to the paired receiver using the libsodium public-key cryptography supported by the protocol. Push notifications contain only a generic wake-up signal.

## Consequences

The relay can route, queue, and expire opaque payloads without decrypting them. Devices must protect their keys and validate message signatures. Providers still observe delivery metadata and can deny service.

## Status

Accepted.
