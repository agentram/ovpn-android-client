# Contributing

Use the [XrayKeeper GitHub workflow](https://github.com/agentram/xraykeeper/blob/main/docs/github-workflow.md) for Issues, pull requests and reviews. Read the [architecture](docs/architecture.md) before you change code.

Use Issues for reproducible bugs and feature requests. Use the private reporting
process in [SECURITY.md](SECURITY.md) for security problems.

1. Install the prerequisites and prepare the source as described in [build from source](docs/build.md).
2. Open the PR as a draft, then run `scripts/check_local.sh --post-status`
   as described in [checks, packages and signing](docs/release.md). It posts a
   `local/android` commit status on the tested PR head. Mark the PR ready right
   before merge so CI runs once.
3. Add regression coverage for behavior changes. Update user-facing docs for
   new workflows or configuration.
4. Update `VERSION`, `CHANGELOG.md`, and the README version for a new release.

Keep build outputs, signing input, private server inventory, access links,
and real user data outside Git. Use disposable fixtures in tests and screenshots.
