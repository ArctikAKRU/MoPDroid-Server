# MoPDroid Server

A World of Warcraft: Mists of Pandaria 5.4.8 server (build 18414) with playerbots
that runs entirely on an Android phone or tablet. One app contains the login
server, the world server, the database and the tools that prepare the game data.
It needs no root, no Termux and no computer, and after installation no internet.

**Version 0.1.0 Beta.** Expect errors, and keep backups of what you care about.

MoPDroid Server is not affiliated with, endorsed by or connected to Blizzard
Entertainment. World of Warcraft and Mists of Pandaria are trademarks of Blizzard
Entertainment, Inc. This project contains **no game client and no game files**,
and it does not help you to get them. You need your own complete 5.4.8 client
folder.

## What you need

| | |
| --- | --- |
| Device | 64-bit ARM (arm64-v8a), Android 11 or newer |
| Memory | 8 GB recommended |
| Free space | about 30 GB while the game data is generated; the finished data takes about 6.5 GB |
| Game files | your own complete 5.4.8 (18414) client folder with its `Data` folder |
| Game client | a 5.4.8 (18414) client on the same device or in your local network |

Supported client languages: enUS, enGB, deDE, esES, esMX, frFR, koKR, ruRU, zhCN
and zhTW. Real folders have been examined for enUS and enGB only.

## Start here

- [User guide](contrib/android/release/USER_GUIDE.md): installation, game data,
  accounts, local network, backups, moving a character, problems
- [Release notes](contrib/android/release/RELEASE_NOTES.md): what is in this
  version, what is not proven yet, known limits
- [Building](contrib/android/release/BUILDING.md): from the source to a verified APK
- [Notice](contrib/android/release/NOTICE.md): where the code comes from, licenses,
  what was changed

## Where this comes from

MoPDroid Server is built on
[LoA-Pandaria-Playerbots](https://github.com/1LineAtaTime/LoA-Pandaria-Playerbots),
which adds playerbots to the
[Legends of Azeroth Pandaria 5.4.8](https://github.com/Legends-of-Azeroth/Legends-of-Azeroth-Pandaria-5.4.8)
core. That core goes back to TrinityCore, MaNGOS and Project SkyFire. Their work is
the greater part of this repository; see [THANKS](THANKS.md) and the original
[README of the server](UPSTREAM-README.md).

This project adds the Android app, the ARM64 build, the programs that run and
protect the server on a phone, and stricter reading of the game files.

## License

The server code is under the GNU General Public License; the compiled server
programs are GPL-3.0-or-later as a whole. Parts have other licenses. The
[notice](contrib/android/release/NOTICE.md) names them, the texts are in
`contrib/android/licenses`, `contrib/android/arm64/licenses` and
`contrib/android/mariadb/licenses`, and in every APK.
