# Notice

MoPDroid Server is not affiliated with or endorsed by Blizzard Entertainment. World
of Warcraft and Mists of Pandaria are trademarks of Blizzard Entertainment, Inc. The
project contains no game client, no game archives and no data extracted from them.

## Origin

| Project | Part |
| --- | --- |
| [LoA-Pandaria-Playerbots](https://github.com/1LineAtaTime/LoA-Pandaria-Playerbots) | the server this one is built on, with its playerbots; base commit `4a7aeac2d3fe945affb8288adc1da8647e5fc417` of 14 December 2026 |
| [Legends of Azeroth Pandaria 5.4.8](https://github.com/Legends-of-Azeroth/Legends-of-Azeroth-Pandaria-5.4.8) | the core below it |
| [pandaria_5.4.8](https://github.com/alexkulya/pandaria_5.4.8), Project SkyFire, TrinityCore, MaNGOS, ScriptDev2, UDB, WoW Daemon | what that core goes back to |
| mod-playerbots and AzerothCore | origin of the playerbots and of single files |
| [Termux packages](https://github.com/termux/termux-packages) | ten patches for MariaDB on Android |

The copyright of all these authors remains. Their names are in [THANKS](../../../THANKS.md)
and in the headers of the files. The complete history of the base is in the
LoA-Pandaria-Playerbots repository; it is not repeated here.

## Changes

This is a modified version. From December 2026 on this project changed files of the
server for Android and ARM64, for stricter reading of the game archives, for safe
start, stop and database updates, and added the Android app. `UPSTREAM-BASE.txt`
lists every file that was added or changed and every file of the base that was left
out, with the reason.

## Licenses

| Part | License |
| --- | --- |
| Server, extraction tools, playerbots | GPL-2.0-or-later by most file headers; map extractor GPL-3.0-or-later; `ScriptMgrMacros.h` AGPL-3.0-or-later. The compiled programs are GPL-3.0-or-later as a whole, with section 13 of the AGPL for the world server |
| Android app, helper programs, scripts under `contrib/android` | GPL-2.0, as the repository |
| MariaDB Server 11.8.10 and its client programs | GPL-2.0 |
| MariaDB Connector/C 3.4.9 and the 3.4.12 copy in MariaDB utilities | LGPL-2.1 |
| GNU Readline 8.3 | GPL-3.0-or-later |
| OpenSSL 3.5.10 | Apache-2.0 |
| Boost, PCRE2, zlib, bzip2, Lua, G3D, gSOAP, Recast, SFMT, fmt, UTF8-CPP, StormLib | see `contrib/android/licenses/THIRD-PARTY-NOTICES.txt` |

See the [complete third-party index](../../../LICENSES/README.md) for the 18
files in the signed APK, the separate supplemental texts, the two versions
each of Connector/C and fmt, and the StormLib provenance note. Retain both
sets of notices. The index includes the PHP acknowledgments for Connector/C.

If you change the world server and let others play on it over a network, section 13
of the AGPL asks you to offer them your source.

## Source of the binaries

The [source record](../../../release/README.md) maps the embedded revision
to the matching source snapshot and records omitted non-build inputs. Keep
that source archive, the seven original archives pinned by
[the manifest](../sources.json), the licenses, the patches and the
[build and relink instructions](BUILDING.md) together. The [database policy](../world/PROVENANCE.md)
records the owner's advisory decision. Separate license reviews remain open.
