# MoPDroid Server 0.1.0 Beta

**Private draft · ARM64 · Android 11+ · December 27, 2026**

The signed APK is the file tested on a RedMagic 11 Pro. It includes the initial
world database and works offline with compatible locally supplied game files.
Do not redistribute this draft.

- Package `org.loa.companion.preview25`, version 0.1.0-beta (1), 205,290,045 bytes.
- SHA-256 `702094503578a5f237a687953425156c032834635542bd4dd0f93b80c6159026`.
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

## Verified on Android

The owner imported an actual EmuCoach MoP character with the signed `acd43ad`
build, logged in with it and checked it in the game. Character export also
succeeded. The owner accepted Character Management. The same-key update
from `a697de9` retained the installed application and existing setup.

An earlier enUS test completed extraction, validation, database setup and
server startup. Budget about 3½ hours on similar hardware. One earlier
measurement of 3 h 27 min was at 97%, before a staging failure. It is not a
timed successful run. A previous overnight session with 50 bots configured
settled around 2.3 GB and 34 °C with active cooling. See [evidence by
revision](https://github.com/ArctikAKRU/MoPDroid-Server/blob/main/release/README.md#what-was-tested) for device and host results.

## Still unverified on this build

- A full fresh extraction was not repeated on this revision. The four native
  extraction binaries match those used in the successful earlier run.
- Client installations beyond the real enUS and enGB examples, other devices,
  transfer of a complete realm between devices and sustained multiplayer load
  need separate evidence. A single successful migration cannot cover all dumps.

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
