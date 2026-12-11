## Summary
- <!-- Concise description of change and component (`core/`, `backend/`, `apps/sender/`, `apps/receiver/`, `admin/`, `docs/`) -->

## Verification
- [ ] `:jvm-core:test` passed (`gradle :jvm-core:test`)
- [ ] Backend Node suite passed (`npm test`)
- [ ] Admin tests, typecheck, and SRI/CSP build passed (`npm --prefix admin test && npm --prefix admin run typecheck && npm --prefix admin run build`)
- [ ] Merged release manifest isolation passed (`python3 tools/check_merged_manifests.py`)
- [ ] No private identifiers, real phone numbers, OTPs, keystores, or secrets added (`gitleaks` clean)

## Consent & Security Checklist
- [ ] Receiver APK retains zero SMS permissions or SMS components
- [ ] Sender APK preserves normal Telephony/SMS persistence even if the relay fails
- [ ] No SMS content, addresses, bearer tokens, or private keys are logged or persisted
