# Scripts

| Script | What it does | When to use it | How to run it |
| --- | --- | --- | --- |
| dev/bootstrap_admin.mjs | Creates or allowlists an administrator on a configured instance. | Initial self-hosted admin provisioning. | node scripts/dev/bootstrap_admin.mjs --help |
| dev/setup_wizard.mjs | Guides Supabase, Firebase, relay, and admin setup. | First setup of a self-hosted instance. | node scripts/dev/setup_wizard.mjs --help |
| dev/start_admin.mjs | Serves the built admin panel locally over HTTPS. | Local admin panel development. | node scripts/dev/start_admin.mjs |
| ops/hosted_verify.mjs | Checks a configured staging instance. | Maintainer verification against an explicitly approved staging project. | node scripts/ops/hosted_verify.mjs --help |
| ops/staging-allowlist.example.json | Shows the shape of a local staging target allowlist. | Copy to a private local file before hosted checks. | Not executable. |
| e2e/t2_synthetic_sender.mjs | Runs synthetic Android sender and receiver checks. | End-to-end device testing on a configured test instance. | node scripts/e2e/t2_synthetic_sender.mjs --help |
| e2e/verify_k1_biometric_emulator.sh | Exercises biometric enrollment and key invalidation on an emulator. | Android security checks with a configured emulator. | bash scripts/e2e/verify_k1_biometric_emulator.sh |
| ci/check_merged_manifests.py | Checks merged Android release manifest invariants. | CI and Android release verification. | python3 scripts/ci/check_merged_manifests.py |
| ci/reference_vectors.py | Checks public protocol vectors with libsodium. | Protocol changes and CI. | python3 scripts/ci/reference_vectors.py |
| ci/sodium_cli.py | Provides libsodium operations to synthetic device tests. | Used by the end-to-end sender script. | Called by scripts/e2e/t2_synthetic_sender.mjs |
| ci/verify-offline-core.sh | Runs JVM core tests using cached Maven artifacts. | Offline core verification. | bash scripts/ci/verify-offline-core.sh |

Do not place credentials, project identifiers, phone numbers, or SMS content in script arguments, output, or repository files.
