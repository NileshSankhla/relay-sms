# ADR 0002: Pair devices in person

## Context

An attacker who substitutes a device during enrollment could redirect messages or impersonate a paired phone.

## Decision

Phones exchange pairing QR codes directly and display the same short safety code for both people to compare. The administrator then approves the exact pending route.

## Consequences

Pairing has a clear human check and a separate administrative approval step. Users need physical access to both phones during pairing. A compromised admin account can still approve an unwanted route.

## Status

Accepted.
