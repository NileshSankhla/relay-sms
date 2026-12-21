# ADR 0003: Receiver-signed consent windows

## Context

The person receiving forwarded messages must control when sharing is allowed, and the relay must not be able to create consent.

## Decision

The receiver signs window grants with a device key protected by strong biometric authentication. Timed windows have bounded durations. The receiver can close local consent without relying on the server.

## Consequences

The sender can verify receiver authorization without trusting the relay to invent grants. New biometric enrollment may invalidate a protected key and require the phones to pair again. Android biometric availability is required to open a window.

## Status

Accepted.
