# Fossify Messages upstream

Relay SMS is based on Fossify Messages 1.10.3 and keeps its GPL-3.0-or-later license and copyright notices. See the root [NOTICE](../../NOTICE) for attribution.

## Areas changed

- App identity, menu entries, setup flow, and the Relay section.
- Pairing QR screens, role selection, consent controls, and the Relay About screen.
- Sender forwarding hooks and background workers.
- Receiver synchronization, notification, and encrypted feed integration.
- Manifest components, permissions, deep links, resources, and release checks.
- Gradle wiring for the shared protocol and Android runtime modules.

Fossify translations and upstream-owned source packages remain intact. Relay code is kept in its own package tree.

## Updating the upstream base

1. Review the target Fossify Messages release and its source changes.
2. Bring upstream changes into the app while retaining the Relay integration areas listed above.
3. Review the full diff, especially message reception, AndroidManifest configuration, and exported components.
4. Run the Android unit tests, debug and release builds, and merged manifest validation.
5. Update this file and NOTICE when the upstream version or attribution changes.
