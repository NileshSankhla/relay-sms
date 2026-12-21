# ADR 0006: Use one Android app for messaging and relay roles

## Context

Sender phones need a complete default SMS app, while receiver phones should not activate sender behavior. A custom SMS/MMS client would require maintaining extensive carrier and device behavior.

## Decision

Build one app from Fossify Messages 1.10.3. The app supports sender, receiver, and combined roles at runtime. Relay behavior stays in separate shared protocol and Android runtime modules.

## Consequences

The project keeps a mature local SMS/MMS experience and adds Relay controls. The single package declares telephony permissions, although receiver-only mode does not request the SMS role or run sender forwarding. Upstream updates require focused review of the changed Fossify files and the relay integration.

## Status

Accepted.
