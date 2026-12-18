# Purple Prompt maintainer workflow

Track bugs and feature work in GitHub Issues. Check for an existing issue before opening one, link the implementation to it and keep private setup details out of public reports.

When working for the project maintainer, test, commit and push each finished feature. Record user-visible changes under **Unreleased** in [CHANGELOG.md](CHANGELOG.md). Replace “No changes yet.” in the affected section. If a feature spans both components, describe each component’s part in its own section.

Include at least one screenshot of the implemented feature in every feature handoff. For animations and transitions, also include a short video showing the change in motion. Capture the actual app with safe demo data, verify the media, and attach it directly in the reply.

Keep release work in this repository. Prepare the English X package for each finished feature in the separate T3 Talk Demo project, where the campaign guidelines and assets belong. Leave posting to the maintainer unless they explicitly ask you to publish.

For each release, use the same two headings in the changelog and GitHub release notes.

- **Android app (APK)** covers changes on the phone, including direct connections to T3 Code.
- **Server (Linux kit)** covers changes to the voice service and installer.

State which updates users need. For a component unchanged since the previous release, write “No changes. No update needed.” Include minimum compatible versions and update order when relevant. Then restore both headings with “No changes yet.” under **Unreleased**.

Review the changes since the latest release after each push. When enough finished features have accumulated to justify an update, publish a new version using the [signing and packaging instructions](docs/voice-service.md#sign-an-apk). Include the signed Android APK, Linux kit and checksums.

After publishing a stable release for the maintainer, update the maintainer’s existing Purple Prompt installation on the release host as part of the same task. Verify the published checksums, keep a rollback copy, and use the Linux kit to upgrade in place between calls. Preserve settings, pairings and project history. If the private download serves a customized APK, rebuild it from the same tag with the existing server address and signing identity. Keep it separate from the public artifacts.

Run `./install.sh --check`, confirm the running version and compare the HTTPS download with the intended signed APK. Report separately whether the phone itself was updated. Skip components already at the target version.
