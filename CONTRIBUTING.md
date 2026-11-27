# Contributing

Use the [OVPN GitHub workflow](https://github.com/agentram/ovpn/blob/main/docs/github-workflow.md) for issues, pull requests, reviews, and handoffs.

Use Issues for reproducible bugs and feature requests. Use the private reporting
process in [SECURITY.md](SECURITY.md) for security problems.

1. Install the prerequisites and prepare the source as described in [README](README.md).
2. Run the affected checks in [release and validation](docs/release.md).
3. Add regression coverage for behavior changes. Update user-facing docs for
   new workflows or configuration.
4. Update `VERSION`, `CHANGELOG.md`, and the README version for a new release.

Keep build outputs, signing input, private server inventory, access links,
and real user data outside Git. Use disposable fixtures in tests and screenshots.
