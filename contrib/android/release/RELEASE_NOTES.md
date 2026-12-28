# MoPDroid Server 0.1.0 Beta

**Prerelease · ARM64 · Android 11+ · December 27, 2026**

The signed APK is the file tested on a RedMagic 11 Pro. It includes the initial
world database and works offline with compatible locally supplied game files.

For the server and game client on the same device, we recommend **12 GB of RAM or more**. An 8 GB device may work, but we haven’t validated it.

- Package `org.loa.companion.preview25`, version 0.1.0-beta (2), 199,437,033 bytes.
- SHA-256 `b2fe8e131fea392cb661e0e4201489053018093984185e079db1ce3afb0bdc9f`.
- [Installation instructions](USER_GUIDE.md), [character migration](CHARACTER_MIGRATION.md) and [build record](../../../release/README.md).

## What it does

- Login server, world server, playerbots and database for client build 18414 on one
  Android device, without root and without a computer
- Makes the server's game data on the device from your own client folder, or takes
  data that was already generated
- Continues interrupted generation, checks every file and publishes only complete data
- Your own accounts, with administrator rights only if you mark an account for it
- Play on the same device, or with others in the local network after you allow it
- Backups, restore, and moving accounts and characters to another device
- Import and export of a single character as a file
- Server files that can be edited and keep what you wrote byte for byte

## Beta improvements

- Damaged or incomplete client folders are refused and the archive is named. Before,
  a missing update archive could lead to older data without a word.
- After switching to the local network the list of checks names the ports as local
  network ports.
- An old error in the editor for the server files disappears when it is opened again.
- Choosing a backup from another device does not depend any more on a way to measure
  the free space that Android refuses.
- **Character Management**: a character from a `.pdump` file comes into one of your
  accounts, after a preview that lists what will not come along. A character of this
  server can be saved as a file and imported again, here or on another device. See
  section 8 of the [user guide](USER_GUIDE.md).
- If Android ends the app while you choose a folder or a file, your choice is used for
  what it was asked for, or you are told to tap the button again.
- Name, version and icon. See the [packaged and supplemental notices](../../../LICENSES/README.md).

## Tested on the RedMagic 11 Pro

The signed beta uses MariaDB 11.8.10 with bundled wolfSSL 5.9.4. The
database stays on the app's private socket. The in-place update kept the
existing realm and game data. Five supervised restarts reached all seven
readiness checks with 50 active playerbots. Allow time for the realm list
to refresh during startup. It can briefly show the realm as offline.

Character export, duplicate-name rejection, reimport and login were checked
against the phone's server. The owner also imported a real EmuCoach character,
logged in and tested export on the earlier build. The four extraction tools
match the previously tested versions. The full extraction was not repeated.
See the [evidence by build](../../../release/README.md#what-was-tested).

A larger range of hardware and locales, extended multiplayer sessions and
cross-device restore on this build still need wider testing.

## Known limits

- Android or the manufacturer can end the app in the background. It then starts the
  server again, but players lose their connection.
- After a change of the device's network address you have to choose the address again.
- The app cannot tell you beforehand whether a file deep inside an archive is damaged;
  it notices when it gets there and stops.
- itIT, ptBR and ptPT are not supported.
- A `.pdump` file does not contain everything. Counters of quest objectives, daily and
  weekly quests and battle pets are missing in it. Files of servers with other tables
  are refused.
- An exported backup is not encrypted and contains account data and passwords. Keep it
  private, see section 7 of the [user guide](USER_GUIDE.md).

## Files

SHA-256 of the files of a release are in `SHA256SUMS` next to them. The source is part
of the release, see [Notice](NOTICE.md).
