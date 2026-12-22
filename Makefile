.DEFAULT_GOAL := help
.PHONY: help setup test test-core test-android test-backend test-admin lint build-apk admin-build docs-check clean

help:
	@printf '%s\n' \
	  'help          Show available targets' \
	  'setup         Install Node dependencies and enable the local pre-commit hook' \
	  'test          Run core, Android, backend, and admin checks' \
	  'test-core     Run JVM core tests' \
	  'test-android  Run Android unit tests, builds, and lint' \
	  'test-backend  Run backend and PostgreSQL tests' \
	  'test-admin    Typecheck, build, and test the admin panel' \
	  'lint          Run TypeScript, shell, workflow, and Markdown lint checks' \
	  'build-apk     Build the Android debug APK' \
	  'admin-build   Build the static admin panel' \
	  'docs-check    Check local links and documentation files' \
	  'clean         Remove generated build outputs'

setup:
	npm ci --ignore-scripts --no-audit --no-fund
	npm --prefix admin ci --ignore-scripts --no-audit --no-fund
	git config core.hooksPath .githooks

test: test-core test-android test-backend test-admin

test-core:
	./gradlew --no-daemon --dependency-verification=strict --console=plain :jvm-core:test

test-android:
	./gradlew --no-daemon --dependency-verification=strict --max-workers=2 --console=plain :android-core:testDebugUnitTest :relay:testDebugUnitTest :relay:assembleDebug :relay:assembleRelease :relay:lintDebug :relay:lintRelease

test-backend:
	npm test

test-admin:
	npm --prefix admin run typecheck
	npm --prefix admin run build
	npm --prefix admin test

lint:
	npm --prefix admin run lint
	shellcheck scripts/*/*.sh
	actionlint .github/workflows/*.yml
	npx --no-install markdownlint-cli2 '**/*.md' '#node_modules' '#admin/node_modules'

build-apk:
	./gradlew --no-daemon --dependency-verification=strict --console=plain :relay:assembleDebug

admin-build:
	npm --prefix admin run build

docs-check:
	python3 scripts/ci/check_docs.py

clean:
	./gradlew --no-daemon clean
	rm -rf admin/dist _site
