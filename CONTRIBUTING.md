# Contributing

Bug fixes, documentation, accessibility improvements, translations, and tests are welcome. For a question or product idea, start a [Discussion](https://github.com/NileshSankhla/relay-sms/discussions). Use [Issues](https://github.com/NileshSankhla/relay-sms/issues) for reproducible bugs.

## Development setup

Follow [docs/development.md](docs/development.md), install the prerequisites, and run make setup. Use make test for all checks or the relevant make target while working.

## Proposing a change

1. Open or link an issue for substantial work and describe the user impact.
2. Create a branch named with a clear prefix, such as feat/, fix/, docs/, or chore/.
3. Use Conventional Commit prefixes: feat, fix, docs, chore, build, ci, test, and refactor.
4. Keep pull requests focused and explain behavior changes, migration impact, and testing.

## Pull request checklist

- Run the relevant tests and record the results.
- Update user documentation and CHANGELOG.md when behavior changes.
- Add or update tests for behavior changes.
- Confirm no keys, tokens, phone numbers, SMS content, addresses, or project identifiers are included.
- Keep Android package identity and signing behavior stable unless a maintainer has explicitly approved a product change.

## Security-sensitive areas

Changes to cryptography, protocol framing, pairing, consent controls, Android Keystore behavior, database migrations, row-level security, or authentication need maintainer review. Preserve existing cryptographic and database invariants and describe the threat impact in the pull request.

There is no Developer Certificate of Origin requirement.
