# Checklist Before Making the Repository Public

The repository is intentionally **PRIVATE** until every gate below is verified by the repository owner. **Do not switch visibility to Public until every box is checked.**

## 1. Real Physical-Device Verification (Stage 7)

- [ ] Install the signed unified release APK (`apps/relay`, `in.relaysms.v2`) on real sender and receiver devices; on Sender, disable Google Messages RCS chats, switch default SMS app cleanly, and verify ordinary SMS/MMS reception, compose, and notifications remain rock solid.
- [ ] On Receiver device, verify `AppMode.RECEIVER` requests zero SMS permissions and complete `BIOMETRIC_STRONG` enrollment using the Admin Panel's Setup QR / link.
- [ ] Complete in-person bilateral QR pairing, fingerprint word/digit verification, and admin route approval.
- [ ] Verify end-to-end synthetic OTP delivery inside an open timed window and Always On across reboot/process death (including screen locked + background FCM wake), `RelayedFeedStore` (`50`-item / `24h` Keystore-encrypted feed, generic `VISIBILITY_SECRET` alert, `EXTRA_IS_SENSITIVE` clipboard copy), and immediate pause/feed clear after **Close / Pause Now** or expiry.
- [ ] Verify default SMS rollback (switching sender phone back to OEM/Google Messages retains every SMS intact).
- [ ] Check OEM battery settings ("Unrestricted") and confirm physical device stability over multiple sleep cycles.

## 2. Fresh-Eyes Security Review (Stage 6)

- [ ] Independent fresh-context review of replay resistance, relay-injection defense, state rollback handling, clock jump / role loss edge cases, queue cap (50 sender / 200 relay), revoked-peer propagation, malicious QR handling, and log-leak resistance.
- [ ] Confirm all findings from the fresh review are fixed and re-tested.

## 3. Repository & Cloud Cleanliness Audit

- [ ] Rewrite every commit author and committer identity to the GitHub noreply address by running `./tools/rewrite_authors.sh` locally, force-pushing `main` and updated tags, and confirming future commits use `225133032+NileshSankhla@users.noreply.github.com`.
- [ ] Confirm `gitleaks git --redact=100 --log-opts="--all"` exits with `0` findings across the entire rewritten git history.
- [ ] Confirm zero personal phone numbers, OTPs, personal emails, Supabase refs, Firebase IDs, or real user IDs exist anywhere in source, fixtures, docs, issues, commit metadata, or workflow logs.
- [ ] Confirm GitHub Branch Protection (`main`), Private Vulnerability Reporting, Secret Scanning, and Push Protection are enabled.
- [ ] Confirm production Supabase project has legacy `anon` & `service_role` keys disabled, sign-ups OFF, TOTP MFA enforced for admin, `ADMIN_ORIGIN` set strictly to the GitHub Pages origin, and release keystore backed up securely offline.

## 4. Flip Visibility

Once every item above passes, update [`README.md`](../README.md) & `REPORT.md` verdicts, switch repository visibility to **Public** under **Settings -> General -> Danger Zone -> Change repository visibility**, enable **Code security** controls (Private vulnerability reporting, Code scanning, Secret scanning, Push protection) if not automatically enabled, verify `CI` and `Security` pass cleanly on Public, and tag a non-pre-release `v1.0.0` (which automatically activates Sigstore build provenance attestations in `.github/workflows/release.yml`).
