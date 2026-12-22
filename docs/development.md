# Development

## Prerequisites

- JDK 21 and the committed Gradle wrapper.
- Android SDK components used by CI: Android platforms 36 and 37.2, plus build tools 36.0.0.
- Node.js 22 and npm.
- Python 3 for manifest and protocol verification.
- PostgreSQL 16 client tools for the database-backed CI suite.
- ShellCheck and actionlint for the optional lint target.

## Clone and set up

Clone the repository, enter its root, then run make setup. This installs the root and admin Node dependencies and configures the local pre-commit hook. The hook runs gitleaks; install gitleaks before committing.

## Run checks

- make test-core runs JVM protocol tests.
- make test-android runs Android unit tests, debug and release builds, and Android lint.
- make test-backend runs backend tests, including migration and relay handler coverage.
- make test-admin typechecks, builds, and tests the static admin panel.
- make test runs all four groups.
- make lint runs source, shell, workflow, and Markdown checks.
- make build-apk creates a debug APK.

The admin panel can be built with make admin-build. To serve it locally over HTTPS, run node scripts/dev/start_admin.mjs.

## Project layout

The Android app is under apps/relay. Shared Kotlin code is under core/. Supabase functions and migrations are under backend/supabase/, with tests under backend/tests/. The TypeScript admin panel is under admin/. The wire specification and protocol fixtures are under protocol/. Developer and CI scripts are grouped under scripts/.

## Code style

Keep Fossify source and its copyright headers intact. Keep Relay Kotlin changes consistent with nearby code. Admin TypeScript uses ESLint and Prettier, and CI checks shell scripts and workflows. Do not add credentials, SMS content, addresses, or instance identifiers to fixtures or logs.

## Adding a database migration

Add a new, timestamped SQL file under backend/supabase/migrations/. Do not edit a migration that may already have been applied. Keep access policies and functions explicit, update the PostgreSQL test coverage, and run make test-backend. Have a maintainer review security-sensitive SQL.

## Updating protocol vectors

Change the protocol specification and source tests first. Review every deterministic fixture change. The vector generator can replace randomized synthetic seals with python3 scripts/ci/reference_vectors.py --generate; then run python3 scripts/ci/reference_vectors.py and make test-core. Never put real keys, phone numbers, or message text in vectors.
