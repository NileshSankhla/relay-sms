# Getting started

This guide outlines the first setup. For the full service configuration, follow [Self-hosting](self-hosting.md). Relay SMS requires Android 14 or later.

1. Create a Supabase project and a Firebase project for your family or group. You control both projects and their billing.
2. Publish the repository's static admin panel on GitHub Pages, then use its setup wizard to connect your public project configuration. Keep all database passwords and service account credentials in the setup flow; never add them to this repository.
3. Use the wizard to prepare the relay and issue a setup QR for each phone. Install the same Android app on every phone and choose sender, receiver, or both during enrollment.
4. Pair the phones in person, compare the displayed safety codes, approve the route in the admin panel, and open a receiving window on the receiver phone.

The receiver decides when messages may be shared. Start with a short timed window. The sender's existing inbox is not uploaded.

Before relying on the service, read the [known limitations](security/limitations.md) and verify the behavior on the phones you plan to use.
