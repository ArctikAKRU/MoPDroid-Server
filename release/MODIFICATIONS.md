# Source changes for the provider update

On 27 December 2026 the project contributors modified the MariaDB build,
provider selection and verification, licensing and packaging scripts.
Patch 0004 records the exact dated edits to the provider settings and
Connector/C. No game binary or original game source was changed for this
update. The Android manifest increments its update code. The following
index is the original upstream change record through acd43ad.

# Modified upstream source files in the signed beta

MoPDroid Server contributors changed the following original files in the
Android port. Dates are author dates in the recorded development history,
from LoA `4a7aeac2d3fe945affb8288adc1da8647e5fc417` through the tested
`acd43adafa62e61b38a9be4559491fcae6397d23`. Preserve the notices in each file.
This index accompanies the original source and records changes by path. It
does not alter the signed build or its frozen source archive.

For [GPL version 2 section 2(a)](../COPYING.md), the prepared notice
supplement includes a `changed-files/` directory. Each file carries a dated
change notice on its own first line, after the UTF-8 byte order mark where
present. The remaining bytes match the original source. Keep the notices
with the modified files when redistributing. Use the unaltered snapshot
for exact input comparisons.

See [upstream inventory](../UPSTREAM-BASE.txt) for added and omitted files,
[source history](provenance/history.tsv) for the revision graph and
[component notices](../contrib/android/release/NOTICE.md) for license scope.

| File changed by MoPDroid Server contributors | Modification dates |
| --- | --- |
| `CMakeLists.txt` | 2026-12-19 |
| `cmake/platform/unix/settings.cmake` | 2026-12-15 |
| `contrib/headless-client/navpath/src/navpath.cpp` | 2026-12-22 |
| `dep/CMakeLists.txt` | 2026-12-20, 2026-12-21 |
| `dep/StormLib/CMakeLists.txt` | 2026-12-21 |
| `dep/StormLib/src/SCompression.cpp` | 2026-12-26 |
| `dep/StormLib/src/SFileFindFile.cpp` | 2026-12-26 |
| `dep/StormLib/src/SFileOpenFileEx.cpp` | 2026-12-22 |
| `dep/StormLib/src/SFileReadFile.cpp` | 2026-12-26 |
| `dep/boost/CMakeLists.txt` | 2026-12-15, 2026-12-19 |
| `dep/bzip2/CMakeLists.txt` | 2026-12-21 |
| `modules/CMakeLists.txt` | 2026-12-26 |
| `modules/mod_playerbots/src/strategy/bg/BattleGroundTactics.cpp` | 2026-12-20 |
| `sql/base/auth.sql` | 2026-12-23, 2026-12-24 |
| `sql/base/characters.sql` | 2026-12-24 |
| `src/common/Asio/Resolver.h` | 2026-12-20 |
| `src/common/Collision/BoundingIntervalHierarchy.h` | 2026-12-22 |
| `src/common/Collision/Management/MMapManager.cpp` | 2026-12-20 |
| `src/common/Collision/Management/VMapManager2.h` | 2026-12-22 |
| `src/common/Collision/Maps/MapTree.cpp` | 2026-12-20 |
| `src/common/Collision/Maps/TileAssembler.cpp` | 2026-12-26 |
| `src/common/Collision/Maps/TileAssembler.h` | 2026-12-26 |
| `src/common/Collision/Models/WorldModel.cpp` | 2026-12-20, 2026-12-26 |
| `src/common/Cryptography/ARC4.cpp` | 2026-12-21 |
| `src/common/Cryptography/ARC4.h` | 2026-12-21 |
| `src/common/DataStores/DBCFileLoader.cpp` | 2026-12-20 |
| `src/common/DataStores/DBCFileLoader.h` | 2026-12-20 |
| `src/common/Threading/ProcessPriority.cpp` | 2026-12-20 |
| `src/server/authserver/Main.cpp` | 2026-12-20 |
| `src/server/authserver/Server/AuthSocketMgr.h` | 2026-12-21 |
| `src/server/authserver/authserver.conf.dist` | 2026-12-20 |
| `src/server/database/Database/DatabaseLoader.cpp` | 2026-12-19, 2026-12-20 |
| `src/server/database/Database/DatabaseLoader.h` | 2026-12-20 |
| `src/server/database/Database/DatabaseWorkerPool.cpp` | 2026-12-21 |
| `src/server/database/Database/MySQLConnection.cpp` | 2026-12-22 |
| `src/server/database/Updater/DBUpdater.cpp` | 2026-12-19, 2026-12-20, 2026-12-22 |
| `src/server/database/Updater/DBUpdater.h` | 2026-12-20 |
| `src/server/game/Battlegrounds/Zones/BattlegroundAV.cpp` | 2026-12-20 |
| `src/server/game/DataStores/DB2Stores.cpp` | 2026-12-20, 2026-12-21 |
| `src/server/game/DataStores/DB2Stores.h` | 2026-12-21 |
| `src/server/game/DataStores/DBCStores.cpp` | 2026-12-21 |
| `src/server/game/DataStores/DBCStores.h` | 2026-12-21 |
| `src/server/game/Globals/ObjectMgr.cpp` | 2026-12-21, 2026-12-24 |
| `src/server/game/Globals/ObjectMgr.h` | 2026-12-21 |
| `src/server/game/Handlers/CharacterHandler.cpp` | 2026-12-20 |
| `src/server/game/LuaEngine/PlayerMethods.cpp` | 2026-12-20 |
| `src/server/game/Maps/Map.h` | 2026-12-20 |
| `src/server/game/Server/WorldSocketMgr.cpp` | 2026-12-21 |
| `src/server/game/World/World.cpp` | 2026-12-21 |
| `src/server/game/World/World.h` | 2026-12-21 |
| `src/server/scripts/Commands/cs_misc.cpp` | 2026-12-20 |
| `src/server/scripts/Custom/wow_token.cpp` | 2026-12-20 |
| `src/server/shared/DataStores/DB2StorageLoader.cpp` | 2026-12-20 |
| `src/server/shared/DataStores/DB2StorageLoader.h` | 2026-12-20 |
| `src/server/shared/DataStores/DB2Store.h` | 2026-12-20 |
| `src/server/shared/DataStores/DBCDatabaseLoader.cpp` | 2026-12-20 |
| `src/server/shared/Networking/AsyncAcceptor.h` | 2026-12-21 |
| `src/server/shared/Networking/SocketMgr.h` | 2026-12-21 |
| `src/server/worldserver/Main.cpp` | 2026-12-20, 2026-12-21 |
| `src/server/worldserver/worldserver.conf.dist` | 2026-12-20 |
| `src/tools/map_extractor/System.cpp` | 2026-12-21, 2026-12-22, 2026-12-23, 2026-12-26 |
| `src/tools/map_extractor/adt.cpp` | 2026-12-21, 2026-12-22 |
| `src/tools/map_extractor/adt.h` | 2026-12-22 |
| `src/tools/map_extractor/dbcfile.h` | 2026-12-21 |
| `src/tools/map_extractor/loadlib.cpp` | 2026-12-21, 2026-12-22, 2026-12-26 |
| `src/tools/map_extractor/loadlib/loadlib.h` | 2026-12-21, 2026-12-22 |
| `src/tools/map_extractor/wdt.cpp` | 2026-12-21, 2026-12-22 |
| `src/tools/map_extractor/wdt.h` | 2026-12-22 |
| `src/tools/mmaps_generator/IntermediateValues.cpp` | 2026-12-22 |
| `src/tools/mmaps_generator/MapBuilder.cpp` | 2026-12-21, 2026-12-22, 2026-12-24 |
| `src/tools/mmaps_generator/MapBuilder.h` | 2026-12-21, 2026-12-22, 2026-12-24 |
| `src/tools/mmaps_generator/PathGenerator.cpp` | 2026-12-21, 2026-12-22 |
| `src/tools/vmap4_extractor/adtfile.cpp` | 2026-12-26 |
| `src/tools/vmap4_extractor/dbcfile.h` | 2026-12-21 |
| `src/tools/vmap4_extractor/gameobject_extract.cpp` | 2026-12-25, 2026-12-26 |
| `src/tools/vmap4_extractor/model.cpp` | 2026-12-26 |
| `src/tools/vmap4_extractor/mpqfile.cpp` | 2026-12-26 |
| `src/tools/vmap4_extractor/mpqfile.h` | 2026-12-26 |
| `src/tools/vmap4_extractor/vmapexport.cpp` | 2026-12-21, 2026-12-25, 2026-12-26 |
| `src/tools/vmap4_extractor/vmapexport.h` | 2026-12-25, 2026-12-26 |
| `src/tools/vmap4_extractor/wdtfile.cpp` | 2026-12-26 |

## Changes applied to MariaDB 11.8.10

The database archive contains the original upstream files. These separately
supplied patches implement the Android adaptations. The first ten come from
Termux. The last three are local. Dates record inclusion or revision of the
patch in this project. They do not reassign authorship or date the upstream work.
All patches were applied in the order shown to the relevant original files
with zero fuzz. The 16 results matched the configured ARM64 sources.

| Patch, in application order | Project date | Changed paths |
| --- | --- | --- |
| [cmake-mariadb_connector_c.cmake.patch.beforehostbuild](../contrib/android/mariadb/patches/shared/cmake-mariadb_connector_c.cmake.patch.beforehostbuild) | 2026-12-26 | `cmake/mariadb_connector_c.cmake` |
| [CMakeLists.txt.patch](../contrib/android/mariadb/patches/shared/CMakeLists.txt.patch) | 2026-12-26 | `CMakeLists.txt` |
| [client-CMakeLists.txt.patch](../contrib/android/mariadb/patches/shared/client-CMakeLists.txt.patch) | 2026-12-26 | `client/CMakeLists.txt` |
| [cmake-install_layout.cmake.patch](../contrib/android/mariadb/patches/shared/cmake-install_layout.cmake.patch) | 2026-12-26 | `cmake/install_layout.cmake` |
| [libmariadb-mariadb_config-mariadb_config.c.patch](../contrib/android/mariadb/patches/shared/libmariadb-mariadb_config-mariadb_config.c.patch) | 2026-12-26 | `libmariadb/mariadb_config/mariadb_config.c.in` |
| [my_rdtsc.h.patch](../contrib/android/mariadb/patches/shared/my_rdtsc.h.patch) | 2026-12-26 | `include/my_rdtsc.h` |
| [plugin-disks-information_schema_disks.cc.patch](../contrib/android/mariadb/patches/shared/plugin-disks-information_schema_disks.cc.patch) | 2026-12-26 | `plugin/disks/information_schema_disks.cc` |
| [scripts-mysql_install_db.sh.patch](../contrib/android/mariadb/patches/shared/scripts-mysql_install_db.sh.patch) | 2026-12-26 | `scripts/mysql_install_db.sh` |
| [support-files.patch](../contrib/android/mariadb/patches/shared/support-files.patch) | 2026-12-26 | `support-files/mysql-multi.server.sh`, `support-files/mysql.server.sh`, `support-files/policy/apparmor/usr.sbin.mysqld`, `support-files/rpm/my.cnf` |
| [tpool-tpool_generic.cc.patch](../contrib/android/mariadb/patches/shared/tpool-tpool_generic.cc.patch) | 2026-12-26 | `tpool/tpool_generic.cc` |
| [0001-get_password-include-ctype.patch](../contrib/android/mariadb/patches/0001-get_password-include-ctype.patch) | 2026-12-20 | `mysys/get_password.c` |
| [0002-client-mysql-no-curses-headers.patch](../contrib/android/mariadb/patches/0002-client-mysql-no-curses-headers.patch) | 2026-12-20 | `client/mysql.cc` |
| [0003-readline-histlib-string-h.patch](../contrib/android/mariadb/patches/0003-readline-histlib-string-h.patch) | 2026-12-20 | `extra/readline/histlib.h` |
