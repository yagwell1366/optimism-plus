# Security policy

The main branch is the current development target. No older binary release has a promised support window.

## Report privately

On GitHub, use **Security → Advisories → Report a vulnerability** if the repository has enabled [private reporting](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing-information-about-vulnerabilities/privately-reporting-a-security-vulnerability). If unavailable, ask a maintainer for a private channel without posting technical details. Never put an exploit, credential or personal record in a public issue or pull request.

Include the revision, Android version, provider type, affected component, impact and the smallest reproduction using synthetic data. Omit real keys, recording files, conversation text, memory databases, private endpoints and raw logs. Send only redacted diagnostics.

If a key was exposed, revoke or rotate it at the provider first. Removing it from the app or a commit cannot invalidate copies.

## Maintainer response

Confirm receipt privately. Reproduce with a disposable workspace, assess affected versions, prepare a regression test and coordinate a fix and advisory with the reporter. Keep sensitive details private until a fix or mitigation is available.

Review changes to endpoint handling, key reuse, permissions, attachment validation, model downloads, background actions and JNI boundaries carefully. Run untrusted changes without signing credentials or real provider keys. See [data handling](docs/operations.md).
