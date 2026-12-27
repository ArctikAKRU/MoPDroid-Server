# Changelog

## v0.1.0 Beta • private draft, December 27, 2026

This is the first MoPDroid Server beta. Earlier test builds used the WoWee Server name.

- Run MariaDB, authentication, world simulation and playerbots locally on Android ARM64.
- Generate or import build 18414 data, resume interrupted processing and initialize the database offline.
- Start and stop the server from the dashboard. Check seven readiness conditions, resource use and service health.
- Create accounts with optional GM privileges, configure bots, edit server configuration and opt into LAN play.
- Back up the realm or move a single compatible character using the Android file picker.
- Improve archive checks, storage queries, picker recovery, extraction feedback and configuration diagnostics.

Since the previous accepted build `a697de9`, Character Management has passed
owner testing on a RedMagic 11 Pro. The authenticated private draft contains the
same signed `acd43ad` APK used for that test. The release preparation changes
extend documentation and source traceability without changing the APK.

[Full notes and limitations](contrib/android/release/RELEASE_NOTES.md) ·
[Physical and host evidence](release/README.md)
