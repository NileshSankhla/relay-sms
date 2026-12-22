# ADR 0005: Let each group operate its own relay

## Context

A shared hosted service would concentrate message routing, account administration, and service availability under one operator.

## Decision

Each family or group deploys its own Supabase relay and Firebase project and publishes its own admin panel.

## Consequences

Groups control their configuration and provider relationship. They are responsible for credentials, updates, availability, backups, and any provider charges. Self-hosting does not hide delivery metadata from those providers.

## Status

Accepted.
