# ADR 0004: Make continuous consent an explicit mode

## Context

Some users need delivery beyond a short timed window, but continuous forwarding exposes all new SMS while active.

## Decision

Provide an always-on consent mode as a separate, explicit receiver action. The receiver can pause or close it, and the grant remains subject to route state, device integrity checks, and sender forwarding settings.

## Consequences

Users can choose continuous delivery when needed. Every new eligible SMS may be shared until consent is closed or the route is revoked, so timed windows remain the recommended starting point.

## Status

Accepted.
