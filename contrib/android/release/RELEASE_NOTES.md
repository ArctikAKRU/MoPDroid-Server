# MoPDroid Server 0.1.0 Beta

The first version under this name. Earlier test builds were called WoWee Server.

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

## New since the last test build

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
- Name, version and icon. License notices for every library in the app.

## Not proven yet

- The complete way from a client folder to a running server with **this** version on a
  real device. Earlier test builds did it.
- Client folders other than the enUS and enGB ones that were examined
- Devices other than the few used for testing
- Moving a backup from one real device to another with this version
- Several players at the same time over a long time
- Character Management on a real device, and an imported character in the real game
  client. On a workstation characters were imported, played by a scripted client and
  compared after a restart; one of them came from another server.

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
