# T3 Talk maintainer workflow

Track bugs and feature work in GitHub Issues. Check for an existing issue before opening one, link the implementation to it and keep private setup details out of public reports.

When working for the project maintainer, test, commit and push each finished feature. Record user-visible changes under **Unreleased** in [CHANGELOG.md](CHANGELOG.md).

Review the changes since the latest release after each push. When enough finished features have accumulated to justify an update, publish a new version using the [signing and packaging instructions](docs/voice-service.md#sign-an-apk). Include the signed Android APK, Linux kit and checksums.
