# Threat model

## Scope

This model covers message transfer between enrolled Android phones through one self-hosted relay and Firebase Cloud Messaging. It describes design goals and residual risks; it is not a certification or a claim that every device has been tested.

## Assets

- SMS contents and verification codes.
- Device signing and encryption keys.
- Pairing records, consent windows, route controls, and push tokens.
- Administrative credentials and setup links.

## Trust boundaries

| Boundary | Data crossing it | Protection and remaining exposure |
| --- | --- | --- |
| Sender to relay | Signed, sealed message and routing metadata | The relay cannot decrypt content; it can observe source, destination, timing, and size and can delay or drop delivery. |
| Relay to Firebase | Generic push wake-up and device token | The push carries no message content; Firebase can observe delivery metadata. |
| Relay to receiver | Opaque message and controls | The receiver verifies signatures, route state, and its local consent ledger before decrypting. |
| Admin browser to relay | Authenticated setup and route controls | The admin session is protected by multi-factor authentication and origin checks; a compromised admin account can alter routes and enrollment. |
| Phone to local storage | Keys, protocol state, and received feed | Android Keystore and authenticated encryption protect local files; a compromised or unlocked operating system can expose them. |

## Threats addressed

- A relay or database reader should not learn SMS plaintext.
- A sender should not invent a receiver consent window; the receiver signs window controls.
- A network attacker should not forge a valid signed message or control record.
- Replayed messages and stale controls are bounded by local protocol state and server retention.
- Push notifications do not reveal message content.

Phones pair in person by exchanging QR codes and comparing a short safety code. An administrator separately approves the route. A receiving window requires strong biometric authentication, and the receiver can close it locally.

## Threats outside the guarantee

A compromised operating system, malware with access to SMS, a person holding an unlocked phone, a malicious paired receiver, a compromised administrator account, carrier interception before the sender receives an SMS, or denial of service can defeat confidentiality or availability. Relay and push providers can observe metadata. See [known limitations](limitations.md).
