# MoPDroid Server

**v0.1.0 Beta · Android ARM64 · Private release candidate**

Run a local Mists of Pandaria 5.4.8 realm on an Android phone or tablet. The
application includes the native login and world servers, MariaDB, playerbots,
the initial world database and the tools that turn your own build 18414 client
files into server data. After you have the APK and the client files, setup
works offline without root, Termux, a workstation or a separate SQL download.

[Install and play](contrib/android/release/USER_GUIDE.md) ·
[Move a character](contrib/android/release/CHARACTER_MIGRATION.md) ·
[Known limitations](contrib/android/release/RELEASE_NOTES.md#known-limits) ·
[Release checks](release/README.md)

## Before you start

| Requirement | Recommendation |
|---|---|
| Device | Android 11 or later with a 64-bit ARM operating system |
| Memory | 8 GB recommended, with room for the game client if it runs on the same device |
| Space | Allow about 30 GB free for generation in addition to the client folder. Finished game data takes about 6.5 GB. Check the estimate in the app. |
| Game files | Your own complete build 18414 folder containing `Data`, or compatible extracted server data |
| Client | A compatible 5.4.8 build 18414 client on this device or your trusted LAN |

1. Verify the APK checksum, install it and allow notifications. Review the
   battery settings prompt before a long import or extraction.
2. Choose **Generate from MoP 5.4.8 folder** or **Import existing server data**.
   Keep the phone charged and cool. The app verifies its copy and initializes
   the private database automatically.
3. Tap **Start server**, wait for all seven checks and create a game account.
   The default connection is local to the phone. To move a character into the
   account, stop the server first.

## Tested on Android

On a RedMagic 11 Pro the owner imported a real character from an EmuCoach MoP
dump, logged in with it and successfully exported a character on this build.
Earlier sessions on this phone demonstrated full extraction, database setup and
gameplay. Allow roughly 3½ hours for extraction on similar hardware. An earlier
overnight run with 50 bots configured settled near 2.3 GB and 34 °C with active
cooling. See [test conditions](release/README.md#what-was-tested) for which
results belong to each build and why timing varies.

The extractor recognizes enUS, enGB, deDE, esES, esMX, frFR, koKR, ruRU, zhCN
and zhTW. Only enUS and enGB installations have been examined on real media.
The app does not include the original game client, archives or extracted client data.

## Release and development

- [Changelog](CHANGELOG.md) and [release notes](contrib/android/release/RELEASE_NOTES.md)
- [Source verification](release/README.md#source-traceability) and [building and relinking](contrib/android/release/BUILDING.md)
- [Third-party notices and source index](LICENSES/README.md), [credits](contrib/android/release/NOTICE.md) and [project license](COPYING.md)

MoPDroid Server builds on [LoA-Pandaria-Playerbots](https://github.com/1LineAtaTime/LoA-Pandaria-Playerbots)
and [Legends of Azeroth Pandaria](https://github.com/Legends-of-Azeroth/Legends-of-Azeroth-Pandaria-5.4.8).
Their work and that of TrinityCore, MaNGOS, Project SkyFire and other contributors
are credited in [THANKS](THANKS.md) and the [upstream README](UPSTREAM-README.md).

MoPDroid Server is independent of Blizzard Entertainment and has no affiliation
with or endorsement from it. World of Warcraft and Mists of Pandaria are
trademarks of Blizzard Entertainment, Inc.
