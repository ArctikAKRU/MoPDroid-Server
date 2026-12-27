# Android ARM64 Native Server Build

> **Beta evidence update, December 27, 2026.** The [release record](../release/README.md)
> supersedes earlier test-status statements below. On a RedMagic 11 Pro, the owner
> verified import, in-game login and export on the signed `acd43ad` build.
> Earlier physical runs covered native extraction and database setup, with an
> overnight session near 2.3 GB and 34 °C with active cooling and 50 configured
> bots. The approximate extraction planning time was 3½ hours. Earlier
> test results below describe the individual components at the time of testing.

This document records the reproducible cross-build inputs, dependency
provenance, license obligations, portability patches, and verification for
the Android NDK ARM64 `authserver` and `worldserver`.

## Status and scope

- Cross-compilation and ELF/link verification are available. Host-broker
  receipt trial 1 (snapshot `6156bdb8...c524`, matching pinned hashes) records
  native Android `authserver`/`worldserver` version and help execution only;
  that receipt alone did not cover full startup. See the physical results above.
- Linux x86-64 worldserver startup with build-18414 data, auth handshake,
  character creation, gameplay steps, graceful shutdown, and restart are
  validated separately. That test uses a
  temporary zero placeholder for the missing map-860 startup tile
  (`maps/0860_*.map` maps are absent); Android runtime validation still
  requires separately authorized combined server-and-MariaDB execution.
- Known data gaps: the provided build-18414 fixture is a stale partial map
  extraction missing 3327 active terrain tiles across 108 active maps (107
  maps have no map files at all, including all 100 active tiles of map 860;
  map 723 has 1 of 25 tiles), although the raw archive has valid WDT/ADT
  terrain for all 9691 active tiles and 860 vmaps/mmaps exist. Host
  private-sandbox extraction from the read-only archive verified all 9691
  tiles across 187 active maps (100 tiles for 0860, `0860_29_25.map` present,
  44-byte headers version 10 with valid AREA/MHGT/MLIQ sections) and a
  coverage sidecar pass using a generated inventory with
  `--target-build 18414 --allow-build-override` (headers report uniform build
  18273); the host fixture cache itself has not been refreshed and the
  override still requires explicit readiness policy. The fixture
  also has 68 map IDs without a WDT and 33 WMO-only maps excluded as having no
  terrain tiles. `tests/mmap_coverage_check.py` exits 1 because the densest
  map-0 5x5 window has missing mmap tiles, and `tools/mmap_audit.py` confirms
  present tiles are structurally valid while coverage/required tiles fail.
  Complete genuine map/mmaps data is required before map-860 or broad
  pathfinding verification.
- Known runtime gaps: standalone MariaDB 11.8.10 is built for Android ARM64
  and passed broker bootstrap/start-stop/persistence/restart receipts, but
  combined auth/world startup against it, app-sandbox helper execution, and
  APK packaging are not implemented or verified here. The
  app uses MariaDB 11.8 and not SQLite, because the server speaks MySQL only.
- `authserver` and `worldserver` are built for Android API 30, `arm64-v8a`,
  Release, with playerbots enabled and the bundled jemalloc disabled.

## Toolchain and build configuration

- Android NDK: r28c (`28.2.13676358`), Clang 19.0.1, at `/ndk`
- CMake generator: Ninja
- Android ABI: `arm64-v8a`
- Android platform: `android-30`
- STL: `c++_static`; targets link with `-static-libstdc++`
- CMake build type: `Release`
- Options: `SERVERS=ON`, `PLAYERBOTS=ON`, `NOJEM=1`, `TOOLS=OFF`,
  `USE_COREPCH=ON`, `USE_SCRIPTPCH=ON`,
  `CMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH`
- Build directory: `/work/build/android-arm64`

Key cache values used for dependency discovery:

- `BOOST_ROOT=/work/build/boost-src/boost_1_89_0`
- `Boost_DIR=/work/build/boost-stage-arm64/lib/cmake/Boost-1.89.0`
- `Boost_USE_STATIC_LIBS=ON`
- `OPENSSL_ROOT_DIR=/work/build/ossl-arm64`
- `OPENSSL_USE_STATIC_LIBS=TRUE`
- `MYSQL_INCLUDE_DIR=/work/build/mariadb-connector-arm64/stage/include/mariadb`
- `MYSQL_LIBRARY=/work/build/mariadb-connector-arm64/stage/lib/mariadb/libmariadb.a`
- `READLINE_INCLUDE_DIR=/work/build/readline-arm64/stage/include`
- `READLINE_LIBRARY=/work/build/readline-arm64/stage/lib/libreadline.a`
- `ZLIB_INCLUDE_DIR=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include`
- `ZLIB_LIBRARY=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libz.a`

Dependency source pins (from `/packages/verified/SHA256SUMS` and
`/packages/verified/sources.json`):

| Archive | SHA-256 | Staged location |
| --- | --- | --- |
| `boost_1_89_0.tar.bz2` | `85a33fa22621b4f314f8e85e1a5e2a9363d22e4f4992925d4bb3bc631b5a0c7a` | `/work/build/boost-stage-arm64` |
| `openssl-3.5.10.tar.gz` | `809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03` | `/work/build/ossl-arm64` |
| `mariadb-connector-c-3.4.9-src.tar.gz` | `a84bba97e59b6a322637a189964d4fd72bd8d92f2d22a9f8d6a5f0657c821e97` | `/work/build/mariadb-connector-arm64/stage` |
| `readline-8.3.tar.gz` | `fe5383204467828cd495ee8d1d3c037a7eba1389c22bc6a041f627976f9061cc` | `/work/build/readline-arm64/stage` |
| NDK sysroot zlib | NDK r28c sysroot | `/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot` |

The verified archives are read-only under `/packages/verified/sources` and
must be checked with `cd /packages/verified && sha256sum -c SHA256SUMS`
before reuse. Dependency recipe notes are preserved in
`/work/build/ossl-arm64/RECIPE-AUDIT.txt`,
`/work/build/boost-stage-arm64/recipe-b2.txt`, and the readline provenance
file below.

Configure command for the server tree (recreate only the disposable
`/work/build/android-arm64` build directory):

```sh
cmake -S /work/server -B /work/build/android-arm64 -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=/ndk/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 \
  -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
  -DSERVERS=ON -DPLAYERBOTS=ON -DNOJEM=1 -DTOOLS=OFF \
  -DUSE_COREPCH=ON -DUSE_SCRIPTPCH=ON \
  -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH \
  -DBOOST_ROOT=/work/build/boost-src/boost_1_89_0 \
  -DBoost_DIR=/work/build/boost-stage-arm64/lib/cmake/Boost-1.89.0 \
  -DBoost_USE_STATIC_LIBS=ON \
  -DOPENSSL_ROOT_DIR=/work/build/ossl-arm64 \
  -DOPENSSL_SSL_LIBRARY=/work/build/ossl-arm64/lib/libssl.a \
  -DOPENSSL_CRYPTO_LIBRARY=/work/build/ossl-arm64/lib/libcrypto.a \
  -DOPENSSL_INCLUDE_DIR=/work/build/ossl-arm64/include \
  -DOPENSSL_USE_STATIC_LIBS=TRUE \
  -DMYSQL_EXTRA_LIBRARIES=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libz.a \
  -DMYSQL_INCLUDE_DIR=/work/build/mariadb-connector-arm64/stage/include/mariadb \
  -DMYSQL_LIBRARY=/work/build/mariadb-connector-arm64/stage/lib/mariadb/libmariadb.a \
  -DMYSQL_EXECUTABLE=/usr/bin/mysql \
  -DREADLINE_INCLUDE_DIR=/work/build/readline-arm64/stage/include \
  -DREADLINE_LIBRARY=/work/build/readline-arm64/stage/lib/libreadline.a \
  -DZLIB_INCLUDE_DIR=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include \
  -DZLIB_LIBRARY=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libz.a
```

`MYSQL_EXECUTABLE` is only a default that is compiled in; the app names its own
SQL client in the server files. Without the option CMake puts the client of the
build computer there, with its path.

Build and packaging command:

```sh
ninja -C /work/build/android-arm64 authserver worldserver
/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip --strip-debug \
  /work/build/android-arm64/src/server/authserver/authserver \
  /work/build/android-arm64/src/server/worldserver/worldserver
mkdir -p /work/build/android-arm64/dep-licenses
cp contrib/android/arm64/licenses/* /work/build/android-arm64/dep-licenses/
```

`llvm-strip --strip-debug` removes DWARF sections only (unwind tables are
kept) and reduces the delivered executables from roughly 50 MB/1.2 GB to
about 9 MB/101 MB for authserver/worldserver.

Artifacts:

- `/work/build/android-arm64/src/server/authserver/authserver`
- `/work/build/android-arm64/src/server/worldserver/worldserver`

## Dependency rebuild from verified sources

These commands rebuild the static dependencies from the read-only verified
archives into the staged paths used above. They were replayed in disposable
build directories: all 13 staged Boost archives matched byte-for-byte,
OpenSSL `libssl.a` matched byte-for-byte, Readline `libhistory.a` matched
byte-for-byte and `libreadline.a` matched when the shim member is named
`termcap_stub.o`, and the MariaDB Connector/C configure result matched the
recorded static plugin list and sysroot libraries. Rebuilds in a different
directory can produce different bytes because OpenSSL embeds the configured
openssldir, MariaDB Connector/C embeds debug source/build paths, and archive
member names include the shim object filename; validate rebuilt archives
with `tests/android_arm64_build_check.py`.

Set a clean NDK environment first. OpenSSL's Android target requires the NDK
compiler on `PATH` and `ANDROID_NDK_ROOT`; omitting them fails with
`no NDK -gcc on $PATH`.

```sh
set -euo pipefail
NDK_BIN=/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
export ANDROID_NDK_ROOT=/ndk
export PATH="$NDK_BIN:$PATH"
VERIFIED_SRC=/packages/verified/sources
```

### Boost 1.89.0

The Boost.Build user config is committed at
`contrib/android/arm64/boost-user-config.jam` (the earlier recipe referred to
`/work/build/boost-android-arm64-v2.jam`, which had identical contents).

```sh
test -f /work/build/boost-src/boost_1_89_0/bootstrap.sh || {
  mkdir -p /work/build/boost-src
  tar -xjf "$VERIFIED_SRC/boost_1_89_0.tar.bz2" -C /work/build/boost-src
}
cd /work/build/boost-src/boost_1_89_0
test -x ./b2 || ./bootstrap.sh --with-toolset=clang
./b2 -j1 -q \
  --user-config=/work/server/contrib/android/arm64/boost-user-config.jam \
  --build-dir=/work/build/boost-b2-arm64 \
  --stagedir=/work/build/boost-stage-arm64 \
  toolset=clang-androidarm64 target-os=android architecture=arm \
  address-model=64 abi=aapcs binary-format=elf link=static \
  runtime-link=shared threading=multi variant=release cxxstd=17 \
  boost.locale.icu=off -sNO_BZIP2=1 -sNO_ZSTD=1 -sNO_LZMA=1 \
  --with-filesystem --with-program_options --with-iostreams \
  --with-regex --with-locale --with-system stage
```

The user config must keep `<compileflags>-fPIC`; omitting it changes the
compiled objects.

### OpenSSL 3.5.10

```sh
test -f /work/build/ossl-3.5.10/Makefile || {
  mkdir -p /work/build/ossl-3.5.10
  tar -xzf "$VERIFIED_SRC/openssl-3.5.10.tar.gz" \
    -C /work/build/ossl-3.5.10 --strip-components=1
  cd /work/build/ossl-3.5.10
  ./Configure android-arm64 \
    --prefix=/work/build/ossl-arm64 \
    --openssldir=/work/build/ossl-arm64/ssl no-shared
}
make -C /work/build/ossl-3.5.10 -j2 build_libs
make -C /work/build/ossl-3.5.10 install_dev
```

### MariaDB Connector/C 3.4.9

```sh
test -f /work/build/mariadb-connector-src/CMakeLists.txt || {
  mkdir -p /work/build/mariadb-connector-src
  tar -xzf "$VERIFIED_SRC/mariadb-connector-c-3.4.9-src.tar.gz" \
    -C /work/build/mariadb-connector-src --strip-components=1
}
rm -rf /work/build/mariadb-connector-arm64
cmake -S /work/build/mariadb-connector-src \
  -B /work/build/mariadb-connector-arm64 -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=/ndk/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX=/work/build/mariadb-connector-arm64/stage \
  -DOPENSSL_ROOT_DIR=/work/build/ossl-arm64 \
  -DOPENSSL_SSL_LIBRARY=/work/build/ossl-arm64/lib/libssl.a \
  -DOPENSSL_CRYPTO_LIBRARY=/work/build/ossl-arm64/lib/libcrypto.a \
  -DOPENSSL_INCLUDE_DIR=/work/build/ossl-arm64/include \
  -DZLIB_INCLUDE_DIR=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include \
  -DZLIB_LIBRARY=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libz.a \
  -DWITH_SSL=OPENSSL -DWITH_CURL=OFF -DWITH_UNIT_TESTS=OFF \
  -DWITH_DYNCOL=ON -DWITH_EXTERNAL_ZLIB=ON \
  -DCMAKE_COMPILE_WARNING_AS_ERROR=OFF \
  -DCLIENT_PLUGIN_AUTH_GSSAPI_CLIENT=OFF \
  -DCLIENT_PLUGIN_CACHING_SHA2_PASSWORD=STATIC \
  -DCLIENT_PLUGIN_CLIENT_ED25519=STATIC \
  -DCLIENT_PLUGIN_DIALOG=STATIC \
  -DCLIENT_PLUGIN_MYSQL_CLEAR_PASSWORD=STATIC \
  -DCLIENT_PLUGIN_MYSQL_OLD_PASSWORD=OFF \
  -DCLIENT_PLUGIN_PARSEC=STATIC \
  -DCLIENT_PLUGIN_REMOTE_IO=OFF \
  -DCLIENT_PLUGIN_SHA256_PASSWORD=STATIC \
  -DCLIENT_PLUGIN_ZSTD=OFF
cmake --build /work/build/mariadb-connector-arm64 -j2
cmake --install /work/build/mariadb-connector-arm64 --component Development
cp /work/build/mariadb-connector-src/COPYING.LIB \
  /work/build/mariadb-connector-arm64/stage/
```

The `Development` component installs the static
`stage/lib/mariadb/libmariadbclient.a`, its `libmariadb.a` symlink, headers,
`bin/mariadb_config`, and pkg-config metadata without installing a shared
library or manpages. CMake reports `CLIENT_PLUGIN_AUTH_GSSAPI_CLIENT`,
`CLIENT_PLUGIN_REMOTE_IO`, and `CLIENT_PLUGIN_ZSTD` as unused options for
this connector version; they remain in the pinned command to preserve the
recorded cache.

### GNU Readline 8.3

Build and stage the shim first, then configure Readline with the same NDK
compiler, flags, and shim link object:

```sh
test -f /work/build/readline-src/configure || {
  mkdir -p /work/build/readline-src
  tar -xzf "$VERIFIED_SRC/readline-8.3.tar.gz" \
    -C /work/build/readline-src --strip-components=1
}
BASE=/work/build/readline-arm64
STAGE="$BASE/stage"
rm -rf "$BASE/build" "$STAGE"
mkdir -p "$BASE/build" "$STAGE/lib" "$STAGE/include/readline"
"$NDK_BIN/aarch64-linux-android30-clang" -O2 -fPIC -c \
  /work/server/contrib/android/arm64/termcap_stub.c \
  -o "$BASE/termcap_stub.o"
cd "$BASE/build"
CC="$NDK_BIN/aarch64-linux-android30-clang" CFLAGS="-O2 -fPIC" \
  LIBS="$BASE/termcap_stub.o" \
  /work/build/readline-src/configure \
  --host=aarch64-linux-android --prefix="$STAGE" \
  --disable-shared --enable-static
make -j2
cp libreadline.a libhistory.a "$STAGE/lib/"
"$NDK_BIN/llvm-ar" rcs "$STAGE/lib/libreadline.a" "$BASE/termcap_stub.o"
for h in chardefs.h history.h keymaps.h posixselect.h readline.h \
  rlconf.h rlstdc.h rltty.h rltypedefs.h tilde.h; do
  cp "/work/build/readline-src/$h" "$STAGE/include/readline/"
done
cp config.h "$STAGE/include/readline/"
cp /work/build/readline-src/COPYING "$STAGE/"
cp /work/server/contrib/android/arm64/termcap_stub.c "$STAGE/"
cp /work/server/contrib/android/arm64/TERMCAP_SHIM_PROVENANCE.txt "$STAGE/"
```

`termcap_stub.o` must be added with basename `termcap_stub.o` as its archive
member, and the staged headers must include the generated `config.h` from the
build directory.

## Dependency provenance and licenses

License copies are committed under `contrib/android/arm64/licenses/` and
mirrored to `/work/build/android-arm64/dep-licenses/`. Writable staged
dependency directories also carry their component license. Debian/NDK
read-only mounts prevented writing license copies directly into
`/work/build/boost-stage-arm64` and `/work/build/ossl-arm64`; their license
texts remain in the read-only source trees and in the committed/mirrored
locations above.

| Component | Version | Static staging | License | License file |
| --- | --- | --- | --- | --- |
| Boost | 1.89.0 | `/work/build/boost-stage-arm64` | Boost Software License 1.0 | `Boost-LICENSE_1_0.txt` |
| OpenSSL | 3.5.10 | `/work/build/ossl-arm64` | Apache License 2.0 | `OpenSSL-LICENSE.txt` |
| MariaDB Connector/C | 3.4.9 | `/work/build/mariadb-connector-arm64/stage` | LGPL-2.1 | `MariaDB-Connector-C-COPYING.LIB` |
| GNU Readline | 8.3 | `/work/build/readline-arm64/stage` | GPL-3.0 | `Readline-COPYING` |
| zlib (NDK sysroot) | 1.3.0.1-motley | NDK sysroot `libz.a` | zlib License | NDK `NOTICE` |

Notes:

- MariaDB Connector/C was built with static auth plugins, bundled static
  OpenSSL, and the NDK sysroot zlib. Its static archive is staged as
  `lib/mariadb/libmariadbclient.a` with the `libmariadb.a` compatibility
  symlink. Static LGPL-2.1 linking requires providing the corresponding
  library source and relinkable object/material terms to recipients.
- OpenSSL was configured with `android-arm64`, `no-shared`; its license is
  Apache-2.0 and its source tree is `/work/build/ossl-3.5.10`.
- Readline 8.3 required the termcap shim documented below. Static linking
  of GPL-3.0 Readline requires corresponding source/license availability
  and a licensing compatibility review against the project's own terms
  (`COPYING.md` is GPL-2.0; `doc/GPL-3.0.txt` is also included).
- The NDK sysroot provides zlib headers/static archive and the Android
  platform supplies runtime `libz.so`; see `/ndk/NOTICE`.
- Final executables dynamically need only system libraries (`libdl.so`,
  `libz.so`, `libm.so`, `libc.so`); Boost, OpenSSL, MariaDB Connector/C,
  and Readline are embedded statically.

## Readline termcap shim

GNU Readline references legacy termcap symbols not present in Android
bionic. The original minimal shim in
`contrib/android/arm64/termcap_stub.c` defines `PC`, `UP`, `BC`, `ospeed`,
`tgetent`, `tgetflag`, `tgetnum`, `tgetstr`, `tputs`, and `tgoto`.
`tgetent()` returns `-1` so Readline uses its built-in fallback terminal
handling. The shim is not a termcap/terminfo database implementation.

Readline was configured with:

```sh
CC=/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang \
CFLAGS="-O2 -fPIC" \
LIBS=/work/build/readline-arm64/termcap_stub.o \
/work/build/readline-src/configure \
  --host=aarch64-linux-android \
  --prefix=/work/build/readline-arm64/stage \
  --disable-shared --enable-static
```

`termcap_stub.c` was compiled with the same compiler and flags, and its
object member `termcap_stub.o` was added to the staged
`libreadline.a`. The provenance and SHA-256 details are recorded in
`contrib/android/arm64/TERMCAP_SHIM_PROVENANCE.txt` and copied to
`/work/build/readline-arm64/stage/TERMCAP_SHIM_PROVENANCE.txt`.

## Source portability and format-security changes

- `src/common/Threading/ProcessPriority.cpp`: replaced glibc-private
  `__cpu_mask` bitmask logging with `sched_getaffinity()` result checking
  and `CPU_ISSET` iteration over `CPU_SETSIZE`, logging the actual CPU
  count and ID list so CPUs above index 31 are not truncated; added
  standard `<cerrno>`/`<cstring>` includes for `errno`/`strerror`.
- `src/server/database/Updater/DBUpdater.cpp`: open update files with
  `boost::filesystem::ifstream`/`ofstream` path overloads for portable
  Bionic libc++ and Windows/MinGW path handling.
- `dep/CMakeLists.txt`: always add the jemalloc subdirectory when
  `SERVERS` is enabled so the `jemalloc` target always exists. The
  subdirectory itself still creates an `INTERFACE` target when `NOJEM=1`
  or on non-Linux platforms, and builds the static library only on Linux
  with `NOJEM` unset/off. This preserves the `NOJEM` opt-out and avoids an
  accidental `-ljemalloc` link while confirming no jemalloc build rule or
  archive is generated for Android.
- Format-string hardening: `BattlegroundAV.cpp` uses bounded `snprintf`
  for all six localized message cases (literal `%s` for unformatted cases
  and the localized format with bounded output for formatted cases), and
  `CharacterHandler.cpp`, `PlayerMethods.cpp`, `BattleGroundTactics.cpp`,
  `cs_misc.cpp`, and `wow_token.cpp` pass non-literal strings as `%s`
  arguments.
- Extraction tools (`TOOLS=ON`): `dep/bzip2/CMakeLists.txt` now compiles the
  bundled bzip2 sources on Android (there is no system `libbz2`), and
  `dep/StormLib/CMakeLists.txt` links that static `bzip2` target plus the
  system `zlib` on Android instead of assuming Unix `-lbz2`. `dep/CMakeLists.txt`
  registers `bzip2` before `StormLib`. Tool file/record reads in
  `src/tools/map_extractor/{adt.cpp,loadlib.cpp,loadlib/loadlib.h,dbcfile.h}`
  and `src/tools/vmap4_extractor/dbcfile.h` use `memcpy` into aligned locals
  (and a checked aligned MVER copy) rather than alignment-increasing pointer
  casts; `src/tools/map_extractor/wdt.cpp` derives the MPHD chunk base from
  `GetData()` rather than the MVER pointer. The existing Linux x64 tool build
  still uses system bzip2 and remains unchanged.

## Native ARM64 extraction tools

The four tool targets are cross-built in a separate disposable tree so the
server tree stays `TOOLS=OFF`:

```sh
cmake -S /work/server -B /work/build/android-arm64-tools -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=/ndk/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 \
  -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
  -DSERVERS=ON -DPLAYERBOTS=OFF -DSCRIPTS=OFF -DELUNA=OFF \
  -DNOJEM=1 -DTOOLS=ON -DUSE_COREPCH=ON -DUSE_SCRIPTPCH=OFF \
  -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH \
  -DBOOST_ROOT=/work/build/boost-src/boost_1_89_0 \
  -DBoost_DIR=/work/build/boost-stage-arm64/lib/cmake/Boost-1.89.0 \
  -DBoost_USE_STATIC_LIBS=ON \
  -DOPENSSL_ROOT_DIR=/work/build/ossl-arm64 \
  -DOPENSSL_SSL_LIBRARY=/work/build/ossl-arm64/lib/libssl.a \
  -DOPENSSL_CRYPTO_LIBRARY=/work/build/ossl-arm64/lib/libcrypto.a \
  -DOPENSSL_INCLUDE_DIR=/work/build/ossl-arm64/include \
  -DOPENSSL_USE_STATIC_LIBS=TRUE \
  -DMYSQL_INCLUDE_DIR=/work/build/mariadb-connector-arm64/stage/include/mariadb \
  -DMYSQL_LIBRARY=/work/build/mariadb-connector-arm64/stage/lib/mariadb/libmariadb.a \
  -DMYSQL_EXECUTABLE=/usr/bin/mysql \
  -DREADLINE_INCLUDE_DIR=/work/build/readline-arm64/stage/include \
  -DREADLINE_LIBRARY=/work/build/readline-arm64/stage/lib/libreadline.a \
  -DZLIB_INCLUDE_DIR=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include \
  -DZLIB_LIBRARY=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libz.a
ninja -C /work/build/android-arm64-tools \
  mapextractor vmap4extractor vmap4assembler mmaps_generator
/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip --strip-debug \
  /work/build/android-arm64-tools/src/tools/map_extractor/mapextractor \
  /work/build/android-arm64-tools/src/tools/vmap4_extractor/vmap4extractor \
  /work/build/android-arm64-tools/src/tools/vmap4_assembler/vmap4assembler \
  /work/build/android-arm64-tools/src/tools/mmaps_generator/mmaps_generator
python3 tests/android_arm64_tools_check.py \
  --report /work/build/android-arm64-tools-check-report.txt
```

All four tools are ELF64 AArch64 little-endian PIE executables with 16 KiB
`PT_LOAD` alignment, no DWARF sections after stripping, and only system
`NEEDED` libraries (`libdl.so`, `libz.so`, `libm.so`, `libc.so`); bzip2 and
StormLib are linked statically. The check prints
`ANDROID_ARM64_TOOLS_CHECK_PASS tools=4`; this is cross-build/ABI evidence,
not Android execution or extraction output evidence. Actual extraction,
PC-to-Android output reuse, playerbot navigation, and device timing/memory
measurements remain unverified until executed and recorded in the terrain
manifest/acceptance workflow.

## Verification

Run:

```sh
python3 tests/android_arm64_build_check.py
```

The check validates CMake metadata, ELF64 AArch64 PIE headers, Android
note/interpreter/API metadata, allowed `NEEDED` system libraries, absence
of RPATH/RUNPATH, 16 KiB `PT_LOAD` alignment, static dependency archives
(all member objects AArch64), link flags (including no jemalloc build rule
or archive and no jemalloc link entry), license/provenance files, the
readline shim copy, and the static ARM64 portability lint below.

Static ARM64 portability lint:

```sh
python3 tools/android_arm64_portability_lint.py
```

The lint scans `src` and `modules` for unguarded x86-only intrinsics/headers
(allowing only x86-only preprocessor branches or the portable
`_mm_malloc`/`_mm_free` ARM shim), scans DB2/DBC/map/collision loader and
`src/tools` extraction code for alignment-increasing casts from raw byte
buffers, `long` size/`ftell` assumptions, missing `EndianConvert` on
multi-byte accessors or `fread` fields, and missing little-endian/layout
`static_assert`s in map and collision loaders. It also reruns the Android ARM64 compile commands for eight
representative loader/map targets with `-Wunaligned-access -Wcast-align
-fsyntax-only` and requires no repository findings. The synthetic rule
contract is `tests/android_arm64_portability_check.py` (also registered in the
Linux baseline); the lint's `ANDROID_ARM64_PORTABILITY_PASS` marker is
source/cross-build evidence only, not Android runtime evidence.

`tests/android_arm64_build_check.py` runs this lint and prints
`portability_lint=ok build_evidence_only=yes` before its final marker.

Allocator opt-out behavior is additionally checked by configuring
disposable Linux Ninja trees with `NOJEM=1` and `NOJEM=0`:

```sh
python3 tests/cmake_allocator_options_check.py
```

This check is included in the Linux baseline verification suite.

With `NOJEM=1` no jemalloc archive target or link entry may exist; with
`NOJEM=0` the static `dep/jemalloc/libjemalloc.a` target must exist and be
linked into both servers. Android always uses the platform allocator and
must produce no jemalloc build rule or archive.

Current recorded result:

```text
portability_lint=ok build_evidence_only=yes
ANDROID_ARM64_BUILD_PASS binaries=2 archives=11 licenses=4
```

Full report: `/work/build/android-arm64-build-check-report.txt`. The check
requires the built binaries, staged dependency archives, mirrored licenses,
and readline shim; it is build/ABI/license evidence, not Android runtime
evidence.

## Setup, rebuild, and recovery

1. Verify `/packages/verified/SHA256SUMS`, `/ndk/source.properties`, and the
   staged dependency directories listed above. Never modify
   `/packages/verified` or `/work/data`; all build output stays under
   `/work/build`.
2. To rebuild the servers, remove or recreate only
   `/work/build/android-arm64`, rerun the configure/build/license-mirror
   commands above, then run `python3 tests/android_arm64_build_check.py
   --report /work/build/android-arm64-build-check-report.txt`. To rebuild
   the extraction tools, reuse the separate `/work/build/android-arm64-tools`
   tree and run `python3 tests/android_arm64_tools_check.py`.
3. If verification reports a dependency problem, re-stage that dependency
   under `/work/build` from its verified archive; do not change the verified
   package or weaken the check. If a license/shim check fails, restore the
   committed copy from `contrib/android/arm64/`.
4. On Android, place the binaries in an executable location allowed by the
   app sandbox (for example the extracted native library directory), keep
   configs/logs/pid files in writable app-private storage, and keep the
   build-18414 data directory read-only. Standalone MariaDB 11.8 and runtime
   execution require separate authorization and are not yet built or tested
   here.
5. Recovery from a failed server run must stop both servers, remove stale
   pid files only in app-private storage, verify the database is clean and
   reachable on loopback, then restart in order: MariaDB, authserver,
   worldserver. Preserve durable character/auth databases and logs.

## Android integration contract

- Binaries: `authserver` and `worldserver` are standalone arm64-v8a PIE
  executables for Android API 30+, dynamically needing only `libdl.so`,
  `libz.so`, `libm.so`, and `libc.so`, with no RPATH/RUNPATH and static
  Boost/OpenSSL/MariaDB Connector/Readline. Do not modify or embed WoWee
  client code here.
- Filesystem contract: worldserver CWD must be writable and contain
  `playerbots.conf`; supply absolute `DataDir` containing `dbc/`, `maps/`,
  `vmaps/`, `mmaps/`, and `cameras/`; point `LogsDir`/`PidFile` at writable
  app-private paths. Configs are generated from the shipped `.conf.dist`
  templates. Validate and safely stage owner-supplied game data with
  `tools/game_data_manifest.py` (manifest schema v1, build 18414, required
  roots, per-file SHA-256/exact DBC/DB2 size checks, symlink/path/extra-file
  rejection, atomic per-file publish, locked resumable JSONL checkpoint, and
  completion marker) before starting servers. Before manifest creation,
  generate a terrain coverage sidecar with `tools/terrain_coverage_check.py`
  from raw source `Map.dbc`/WDT files (`--map-dbc/--wdt-root`) or an
  independently produced raw-WDT inventory; it checks exact active tile
  coverage, `.map` names/headers, uniform header build against 18414 (override
  only explicit and recorded), and emits deterministic
  `dbc/terrain-coverage.json` with expected/present/map counts and tile hash.
  The WDT reader accepts the on-disk reversed chunk magic (`REVM`/`NIAM`, with
  mixed byte order rejected) and uses the extractor's `id_y_x` output naming
  for `MAIN[y][x]`/`ADT x_y` coordinates. `tools/terrain_audit.py` performs
  the deterministic raw-`Map.dbc`/WDT/ADT/extracted-map audit with separate
  missing, unexpected, invalid, unreadable and excluded findings, explicit
  evidence-bearing exclusions (`loa-terrain-exclusions/v1`), uniform build
  checking, and `--required-tile <map>:<x>:<y>` startup checks. Pair it with
  `tools/mmap_audit.py --skip-report <mmaps_generator --skipReport file>`:
  maps/mmaps use `map_y_x` names while vmaps use `map_x_y`, terrain-only vmap
  absence is an allowed omission, and missing mmaps are accepted only for
  terrainless tiles without vmaps or for explicit benign generator skips
  (`no_data`, `no_vertices`, `no_polygons`, `no_detail_mesh`); malformed,
  conflicting, unreported, or error skips fail. `vmap4extractor` accepts
  `-m <map[,map...]>` and `--skipGameobjects`; `mapextractor` build-860 raw
  MPQ headers report build magic 18273 and need an explicit recorded
  `--allow-build-override` for target 18414. `tools/extract_terrain.py` runs a
  resumable full terrain-cache refresh: per-map staging with exact tile-set and
  header validation before atomic publish, durable checkpoints, refusal of
  non-empty output without matching state, the coverage sidecar gate, and an
  optional raw-WDT/ADT `terrain_audit.py` gate. It accepts raw
  `--map-dbc`/`--wdt-root` or an independently produced `--inventory`
  (`loa-terrain-expected/v1`) when raw WDT extraction is unavailable;
  inventory mode validates the inventory file and source hash and still
  requires raw WDT inputs for audit mode. `tools/extract_navigation.py`
  runs the selected-map map/vmap/mmap stages with durable per-stage state,
  logs, isolated vmap scratch, merged skip reports, and a final
  `mmap_audit.py` gate; use `--resume` after interruption.
  `tests/navpath_route_check.py` compiles the repository navpath CLI against
  Detour and validates synthetic asymmetric/sloped path, partial path, nearest,
  height, header, and corruption handling; with `--genuine-data` it also checks
  fixed map-860 Wandering Isle routes with reverse routes, multiple tiles,
  tightened length bounds, per-point ground contact, and mmtile headers.
  Genuine map-860 navigation queries passed on the generated mmaps. Include the
  sidecar in the manifest `files` list (outside `maps/`, so map
  counts stay unchanged). Require
  `tools/game_data_manifest.py verify --require-marker
  --require-terrain-coverage` for the staged target before launch; the native
  companion data helper and Android runtime verify sidecar consistency by
  default (legacy mode requires explicit `--allow-missing-terrain-coverage`).
  The tool requires a POSIX host with safe-open `dir_fd` and `flock` support
  (Python 3.8+) and does not replace runtime loader/gameplay verification.
- Database contract: connect only to loopback standalone MariaDB (app-private
  socket or 127.0.0.1 TCP) with fresh `auth`/`characters` schemas from
  `sql/base/*.sql` plus `modules/mod_playerbots/data/sql/characters/*.sql`;
  import build-18414 `world`/`playerbots` dumps and apply pending source
  updates via the normal updater. No Termux, PRoot, root, or external
  database app. The app creates `characters` from `sql/base` only. The bot name
  lists of the module directory reach it through
  `sql/updates/characters/2026_12_24_00_characters_playerbots_name_lists.sql`,
  which adds a list only if that table is missing. The world server aborts
  without them. If the module lists change, add a new update; never edit this one.
- Lifecycle contract: initialize/start database first, wait for local
  readiness, start authserver then worldserver with loopback-only listeners,
  publish readiness only after `World initialized in`/auth DB pool readiness,
  and stop with SIGTERM while clearing realm online state and preserving
  characters. Wait for process exit and port release before restart.
- Acceptance evidence contract: keep exit codes and marker lines
  (`AUTH_*`, `WORLDSERVER_*`, `LINUX_BASELINE_PASS`,
  `ANDROID_ARM64_BUILD_PASS`); label Android measurements separately from
  Linux results and treat build checks as cross-build evidence only.
