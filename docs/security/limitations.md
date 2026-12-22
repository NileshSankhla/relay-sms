# Known limitations

Relay SMS is a pre-release. Core protocol and backend behavior are tested in CI. Multi-device validation across physical phones, carriers, and Android vendors is still underway.

## Security and privacy

- End-to-end encryption starts after a carrier SMS reaches the sender phone. It does not protect against carrier, SIM-swap, SS7, or pre-device interception.
- Supabase and Firebase cannot read message content, but they can observe IP addresses, timing, route identifiers, and payload sizes. They can delay or drop traffic.
- A compromised or unlocked phone can expose local SMS or messages visible in the receiving feed. Screen-capture protection cannot stop a second camera.
- An active receiver window shares all new incoming SMS allowed by sender settings, not only verification codes. Always-on mode continues until closed, paused, unpaired, or revoked.
- State integrity checks cannot detect every possible full-device snapshot restore on every OEM filesystem.

## Android and delivery

- The app requires Android 14 or later. Background delivery can be delayed by Doze mode, OEM battery controls, lost network access, or disabled notifications.
- Sender phones must disable RCS so carrier messages arrive as SMS. RCS messages are not relayed.
- SMS text is relayed; MMS attachments are not.
- A receiver feed item may be lost if a process stops between committing replay state and writing the encrypted feed. Requesting a new verification code is the recovery path.
- iOS is not supported.

## Hosting

- Self-hosters maintain their Supabase and Firebase projects, credentials, backups, billing, and availability.
- Some free service tiers pause inactive projects or impose usage limits. Delivery then stops until the service is available again.
- The current pre-release has not been validated on every Android vendor, carrier, dual-SIM configuration, or third-party Supabase setup.

Review the [threat model](threat-model.md) and complete [physical device validation](../operations/device-validation.md) before relying on the app.
