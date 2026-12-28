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

The [project license and artwork declaration](PROJECT-LICENSE.md) specifies
which original work the project licenses and records the owner's authorization
for the dragon emblem. Keep all upstream copyright and file-level notices.

| Part | License |
| --- | --- |
| Server, extraction tools, playerbots | GPL-2.0-or-later by most file headers; map extractor GPL-3.0-or-later; `ScriptMgrMacros.h` AGPL-3.0-or-later. The packaged notices identify GPL-3.0-or-later for these game programs and AGPL section 13 for the world server |
| Original Android code, helpers and project scripts | GPL-2.0-only, subject to the project declaration |
| MariaDB Server 11.8.10 and client executables | GPL-2.0-only |
| wolfSSL 5.9.4 in MariaDB | We elect GPL-2.0 under the explicit exception for MariaDB Server and MariaDB Client Libraries. See `contrib/android/mariadb/licenses/wolfSSL-LICENSING` and `wolfSSL-COPYING` |
| MariaDB Connector/C | LGPL-2.1 |
| GNU Readline 8.3 for the game programs | GPL-3.0-or-later |
| MariaDB client’s bundled Readline | GPL-2.0-or-later |
| OpenSSL 3.5.10 in the game programs | Apache-2.0 |
| Boost, PCRE2, zlib, bzip2, Lua, G3D, gSOAP, Recast, SFMT, fmt, UTF8-CPP, StormLib | see `contrib/android/licenses/THIRD-PARTY-NOTICES.txt` |

Every APK carries these texts in `assets/runtime/licenses`, and `COMPONENTS.txt` there
says which program contains what.

The world server uses the AzerothCore AGPL component in
`src/server/game/Scripting/ScriptMgrMacros.h`. If you run a modified covered
version, prominently offer everyone who interacts with it over a network the
corresponding source for the deployed version, without charge, through a
standard download method. Include your changes and build materials. Keep that
offer visible to players. See section 13 of the [AGPL](../licenses/AGPL-3.0.txt).

The historical StormLib 8.10 question is a non-blocking advisory under
the [standing distribution policy](../../../doc/ANDROID_LICENSING_AUDIT.md).
Retain all associated notices and attribution. Explicit redistribution
permission for this older copy remains unconfirmed.

## Source of the binaries

Download the [project source](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-0.1.0-beta-source-69d3b0a.tar.gz),
[dependency sources](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-dependencies.tar) and
[notices](https://github.com/ArctikAKRU/MoPDroid-Server/releases/download/v0.1.0-beta/MoPDroid-Server-v0.1.0-beta-notices.zip) for this release.
The [release record](../../../release/README.md) maps the revision in the APK
to the public source snapshot. Include the corresponding source, patches and
[relinking instructions](BUILDING.md) when distributing the binaries.
See the [license inventory](../../../LICENSES/README.md), [linking review](../../../release/MS-06.md),
[project terms and artwork](PROJECT-LICENSE.md) and [dated changes](../../../release/MODIFICATIONS.md).
