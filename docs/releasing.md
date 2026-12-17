# Release checklist

Use separate decisions for public source and binary distribution. The [checks workflow](../.github/workflows/checks.yml) builds locally in CI and has read-only repository permissions. It does not upload APKs or create releases.

## Publish source

- [ ] Review `git status --short --untracked-files=all`, `git diff --cached --stat` and the staged diff. Check the complete history intended for publication for private data and credentials. Rotate exposed keys before publishing.
- [ ] Run `python3 scripts/check_repo.py` from the repository root. Confirm only original work and documented third-party files are included. Review [MIT](../LICENSE), [component notices](../THIRD_PARTY.md) and screenshots. Check that no generated models, signing material or personal paths are present.
- [ ] Rehearse the [setup](getting-started.md) and [checks](../CONTRIBUTING.md) in a fresh checkout. Test the documented minimum setup where available. Review lint warnings and verify the GitHub-hosted job on the intended commit.
- [ ] Configure a monitored private contact or [enable GitHub private vulnerability reporting](https://docs.github.com/en/code-security/security-advisories/working-with-repository-security-advisories/configuring-private-vulnerability-reporting-for-a-repository). Verify the [security policy](../SECURITY.md) from a reporter's perspective. Enable secret scanning and push protection where available.
- [ ] Protect the main branch and require the checks workflow. Review write permissions. Choose a version, update the [changelog](../CHANGELOG.md) with a date, and document known limitations.
- [ ] Tag the reviewed commit. For a source archive use `git archive --format=zip --prefix=optimism-plus/ -o ../optimism-plus-source.zip HEAD` from a clean checkout. Inspect the archive and publish its SHA-256 digest with the release notes.

## Before offering APKs

**Hold binary publication until redistribution is resolved.** A successful Gradle build only verifies packaging.

- [ ] Resolve the voice dataset, model and native runtime questions in [third-party components](../THIRD_PARTY.md). Keep evidence covering redistribution of the actual selected files. Substitute cleared components when necessary.
- [ ] Record dependency versions and checksums. From `android/` run `bash gradlew :app:dependencies --configuration releaseRuntimeClasspath` and run `cargo metadata --locked --format-version 1` in each crate. Inspect the APK for bundled native libraries and data. Include applicable notices, attribution and corresponding source where required.
- [ ] Set unique `versionCode` and `versionName` values. Verify target SDK and packaging requirements for the chosen distribution channel. This project currently targets API 34.
- [ ] Run [isolated checks](../CONTRIBUTING.md#isolated-device-checks). Test a fresh install and a same-key update with synthetic data. Verify chat, reminders, voice fallback, disabled permissions, both themes, reduced connectivity and surviving restarts on both ABIs.
- [ ] Keep release signing keys outside Git. The current Gradle release build is unsigned. Use your controlled signing process, verify the package and certificate with `apksigner verify --verbose --print-certs` and publish checksums. Never ship the debug key or the probe build.
- [ ] Document a recovery path. Keep the previous signed artifact and test forward fixes with a higher version code. A downgrade may fail or encounter incompatible database changes. Never recommend clearing storage as a routine update step.
