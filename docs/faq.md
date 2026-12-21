# FAQ

## Is Relay SMS legal?

Rules vary by country and use. Ask each person for clear consent and check the laws that apply to you. This project is not legal advice.

## Does the app read all my SMS?

The sender app handles SMS locally as the default SMS app. It forwards new incoming messages only while forwarding is enabled and a receiver consent window is active. It does not upload the existing inbox.

## What if I lose a phone?

Revoke the lost phone in the admin panel and unpair affected routes. Keys are held by the phone and cannot be restored from the relay. Enroll and pair a replacement phone.

## What does it cost?

The software is free and open source. Supabase, Firebase, hosting, and network use may have provider charges or limits.

## Is iOS supported?

No. Relay SMS currently supports Android 14 and later.

## Does it support RCS?

No. RCS chats bypass the Android SMS provider used by the sender app. Turn RCS off on sender phones so messages arrive as ordinary SMS.

## Does it forward only verification codes?

No. New incoming SMS may be forwarded while sharing is active. Use timed windows and close them when sharing is no longer needed.

## Do both phones need to be paired in person?

Yes. The phones exchange pairing QR codes and compare a safety code in person. An administrator then approves the route.

## Does a receiver-only phone need SMS permissions?

The app uses one package for all roles, so the Android package declares telephony permissions. Receiver-only mode does not request the default SMS role and does not run the sender path.

## Does delivery work without internet?

No. Both phones need network access to reach the self-hosted relay. Push wake-ups may be delayed or unavailable; the receiver can sync when it reconnects.
