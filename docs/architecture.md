# Architecture

Relay SMS has four main parts: the Android app, shared protocol code, a self-hosted Supabase relay, and a static admin panel.

![A sender phone seals an SMS, a self-hosted relay queues it, Firebase Cloud Messaging wakes the receiver, and the receiver phone decrypts it](assets/flow.svg)

## Message flow

The sender app observes new carrier SMS while forwarding is enabled. It signs the message and seals its content for a paired receiver. Supabase checks the sender identity, route, consent state, and size limits before holding the opaque payload. Firebase Cloud Messaging carries a generic wake-up signal. The receiver then fetches the payload and controls, verifies the sender, checks its local consent ledger, decrypts the message, and stores it in an encrypted local feed.

## Components

- Android app: ordinary SMS and MMS handling plus optional sender and receiver roles.
- JVM core: protocol state machines, message construction, and testable relay behavior.
- Android core: Android Keystore integration, background work, pairing, and encrypted feed storage.
- Supabase: authenticated relay APIs, database policies, rate limits, and short-lived queues.
- Firebase Cloud Messaging: push wake-ups only; SMS contents are not sent in push payloads.
- Admin panel: instance setup, account access, pairing approval, and route controls.

## Trust boundaries

Message content stays encrypted between paired phones. Supabase and Firebase are trusted to deliver, queue, or wake devices but do not receive plaintext SMS. They can observe timing, IP addresses, route identifiers, and payload sizes. The Android operating system, device owner, carrier, and anyone with physical access remain outside the end-to-end encryption guarantee.

Pairing and route approval are separate: phones exchange public keys in person and compare a safety code, then an administrator approves the route. The receiver signs consent windows, and a receiver can close a window locally at any time.
