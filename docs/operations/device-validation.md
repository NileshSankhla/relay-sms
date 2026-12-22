# Physical device validation

CI cannot reproduce carrier behavior or every Android vendor's background restrictions. Use synthetic messages and consenting test devices for this checklist.

- Install the same signed release app on Android 14+ sender and receiver phones.
- Confirm ordinary SMS reception and local storage still work on the sender.
- Disable RCS on sender phones and check the default SMS role.
- Pair both phones in person, compare the safety codes, and approve the route.
- Open a short receiver window with strong biometric authentication.
- Send two synthetic SMS messages and confirm both arrive in the encrypted receiver feed.
- Confirm no SMS content appears in push notifications or public logs.
- Close the window and verify the receiver feed clears and new messages remain local.
- Check behavior after process restart, screen lock, network interruption, and battery restrictions.
- Confirm that revoking or unpairing a phone stops future delivery.
- Switch the sender back to the prior SMS app and confirm local messages remain available.

Record phone model, Android version, role, and results. Redact all logs before sharing. Never include SMS content, phone numbers, keys, tokens, setup links, or service identifiers in a report.
