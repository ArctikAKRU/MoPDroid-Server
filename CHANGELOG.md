# Changelog

## v0.1.0 Beta • December 27, 2026

This is the first MoPDroid Server beta. Earlier test builds used the WoWee Server name.

- Run MariaDB, authentication, world simulation and playerbots locally on Android ARM64.
- Generate or import build 18414 data, resume interrupted processing and initialize the database offline.
- Start and stop the server from the dashboard. Check seven readiness conditions, resource use and service health.
- Create accounts with optional GM privileges, configure bots, edit server configuration and opt into LAN play.
- Back up the realm or move a single compatible character using the Android file picker.
- Improve archive checks, storage queries, picker recovery, extraction feedback and configuration diagnostics.
- Use MariaDB 11.8.10 with its bundled wolfSSL 5.9.4 provider. Version code 2 supports an in-place update signed with the same certificate.

[Release notes](contrib/android/release/RELEASE_NOTES.md) · [Build and test results](release/README.md)
