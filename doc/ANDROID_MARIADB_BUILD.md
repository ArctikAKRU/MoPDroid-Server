# Android ARM64 MariaDB Build Evidence

This document records the cross-build of standalone MariaDB Server 11.8.10
for Android ARM64 (`arm64-v8a`, API 30). Cross-build checks alone are not Android runtime proof. Evidence
for a prior OpenSSL build cannot establish Android compatibility of this build.

## Verified inputs

| Component | Verified path | SHA-256 / source |
| --- | --- | --- |
| MariaDB Server 11.8.10 | `/packages/verified/sources/mariadb-11.8.10.tar.gz` | `77d62a86477d5b836da960f5228eb4e13458692ab775f2ad95d55fd4a4d3b117` |
| OpenSSL 3.5.10 | `/packages/verified/sources/openssl-3.5.10.tar.gz` | `809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03` |
| PCRE2 10.49 | `/packages/verified/mariadb/extras/pcre2-10.49.zip` | `40fa9173e167648fb872beaaeab667c8778eb37fabeefffa99a7753edb1a9479` |
| fmt 12.2.0 | `/packages/verified/mariadb/extras/fmt-12.2.0.zip` | `a2f4a8d51178f954e4c339007f77edd76ba0cb2e36f87a48e5a5403d9be5878f` |
| Shared patches | `contrib/android/mariadb/patches/shared` | ten patches of the Termux recipe for 11.8; all apply on 11.8.10 |
| Host generators | `/work/build/mariadb-host-tools/usr/bin/{bison,m4}` | Bison 3.8.2, M4 1.4.21 (build-time host tools only) |
| Toolchain | `/ndk` | NDK r28c (`28.2.13676358`), Clang 19.0.1 |

All archives were verified against `/packages/verified/SHA256SUMS` and the
checked hashes above before building. No Termux, Debian, PRoot, Wine, Box64,
root, KSWEB, or external database application is used.

## Source preparation and patches

1. Unpack the verified 11.8.10 source into `/work/build/mariadb-11.8.10-src`.
2. Apply `cmake-mariadb_connector_c.cmake.patch.beforehostbuild` from
   `contrib/android/mariadb/patches/shared` first, then the other nine in
   bytewise order with `patch --batch --forward --fuzz=0 -p1`. All ten apply
   cleanly. The recipe's `configure.cmake.patch` is not needed and not
   included: 11.8.10 has that header fix.
3. Apply the repository patches in order with the same patch flags:
   - `contrib/android/mariadb/patches/0001-get_password-include-ctype.patch`:
     `mysys/get_password.c` calls `iscntrl()` and `isspace()` without including
     `<ctype.h>`; NDK r28c Clang 19 rejects the implicit declarations on Bionic.
     The added include fixes the compile error without changing behavior.
   - `contrib/android/mariadb/patches/0002-client-mysql-no-curses-headers.patch`:
     gates the `HAVE_VIDATTR` block in `client/mysql.cc` on the curses headers
     actually being present, so the non-interactive SQL client builds without
     curses declarations (it has no terminal styling fallback).
   - `contrib/android/mariadb/patches/0003-readline-histlib-string-h.patch`:
     skips the legacy `extern char *strchr()` prototype in bundled readline's
     `histlib.h` when `<string.h>` is already included; Bionic's attributed
     declaration rejects the redundant prototype under Clang 19.

   - `contrib/android/mariadb/patches/0004-bundled-wolfssl-connector.patch`:
     route the bundled Connector/C through the same in-tree wolfSSL provider
     as the engine. Keep certificate and hostname checking enabled.

As commands:

```sh
mkdir -p /work/build/mariadb-11.8.10-src
tar -xzf /packages/verified/sources/mariadb-11.8.10.tar.gz \
  -C /work/build/mariadb-11.8.10-src --strip-components=1
cd /work/build/mariadb-11.8.10-src
P=/work/server/contrib/android/mariadb/patches
for f in "$P"/shared/*.beforehostbuild \
    $(ls "$P"/shared/*.patch | LC_ALL=C sort) "$P"/000*.patch; do
  patch --batch --forward --fuzz=0 -p1 < "$f" || break
done
```

The result was compared with the source tree of the recorded build: identical,
apart from three files its configuration writes into the unused ColumnStore.

Full source, patch, external dependency, and license provenance is recorded in
`contrib/android/mariadb/PROVENANCE.md`.

## Local dependencies and build stubs

- wolfSSL from the MariaDB archive. The separate OpenSSL archive is for
  game programs and its notice is checked separately.
- PCRE2 ARM64 static install: `/work/build/pcre2-arm64/install` (10.49).
- fmt source headers: `/work/build/fmt-12.2.0-src/fmt-12.2.0`.
- zlib: NDK r28c sysroot `libz.a`.
- Host generators: `/work/build/mariadb-host-build/import_executables.cmake`.
- Minimal build-only curses/termcap link shim:
  `/work/build/android-stubs/lib/libcurses.a` with empty include directory
  `/work/build/android-stubs/include`. Its source is committed at
  `contrib/android/mariadb/curses_termcap_stub.c` and compiled with NDK r28c
  Clang (`--target=aarch64-linux-android30 -O2 -fPIC`) before archiving the
  `curses_termcap_stub.o` member. It supplies `tgetent`, `tgetstr`, `tgetflag`,
  `tgetnum`, `tgoto`, `tputs`, `setupterm`, `vidattr`, and `PC`/`UP`/`BC`/
  `ospeed`; terminal initialization returns failure. The `mariadb` client uses
  this only to link its non-interactive SQL runner (used by the database
  updater); no interactive terminal functionality is provided or claimed.

PCRE2, the shim and the host tools were built like this. Replayed in another
folder, the shim and `import_executables.cmake` were the same and PCRE2 was the
same without debug information:

```sh
NDK_BIN=/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
mkdir -p /work/build/pcre2-10.49-src /work/build/fmt-12.2.0-src \
  /work/build/android-stubs/lib /work/build/android-stubs/include
unzip -q /packages/verified/mariadb/extras/pcre2-10.49.zip -d /work/build/pcre2-10.49-src
unzip -q /packages/verified/mariadb/extras/fmt-12.2.0.zip -d /work/build/fmt-12.2.0-src

cmake -S /work/build/pcre2-10.49-src/pcre2-10.49 -B /work/build/pcre2-arm64 -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=/ndk/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 \
  -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX=/work/build/pcre2-arm64/install \
  -DBUILD_SHARED_LIBS=OFF -DBUILD_STATIC_LIBS=ON \
  -DPCRE2_BUILD_PCRE2GREP=OFF -DPCRE2_BUILD_TESTS=OFF
ninja -C /work/build/pcre2-arm64 install

cd /work/build/android-stubs
"$NDK_BIN/clang" --target=aarch64-linux-android30 -O2 -fPIC \
  -c /work/server/contrib/android/mariadb/curses_termcap_stub.c -o curses_termcap_stub.o
"$NDK_BIN/llvm-ar" rcs lib/libcurses.a curses_termcap_stub.o

export BISON_PKGDATADIR=/work/build/mariadb-host-tools/usr/share/bison
export M4=/work/build/mariadb-host-tools/usr/bin/m4
cmake -S /work/build/mariadb-11.8.10-src -B /work/build/mariadb-host-build -G Ninja \
  -DCMAKE_BUILD_TYPE=Release -DWITH_SSL=bundled -DCONC_WITH_SSL=WOLFSSL \
  -DBISON_EXECUTABLE=/work/build/mariadb-host-tools/usr/bin/bison
ninja -C /work/build/mariadb-host-build import_executables
```

`/work/build/mariadb-host-tools/usr` holds Bison 3.8.2 and M4 1.4.21 of the
build computer; an installed Bison 3.8 does as well, with its own paths.

## Configure and build

Start with an empty build tree per target. Do not reuse a system TLS cache.
After the host generators and Android stubs above, from the project root run

```sh
bash contrib/android/mariadb/configure-wolfssl.sh android
ninja -C /work/build/mariadb-android-arm64 -j4 mariadbd mariadb mariadb-admin my_print_defaults
python3 tests/android_mariadb_build_check.py
```

The script is the definitive cache input. The server and both clients
use the wolfSSL target. The build check rejects OpenSSL libraries even if
statically linked. Connector/C compiles its existing `secure/openssl.c`
adapter against wolfSSL compatibility headers. Keep real BIO callbacks,
SNI, chain and peer name validation. Enable wolfSSL system CA discovery
(`WOLFSSL_SYS_CA_CERTS`, including Android's system certificate directory).
When a CA is supplied, verify the peer name on TCP loopback too. Exercise
a DNS-only test certificate with both clients and reject the wrong IP and
an unrelated CA. A private Unix socket has no remote hostname. Both authentication plugins are static.
The Android application continues to use only its private database socket.

## Built artifacts

| Artifact | Path | Observed ELF evidence |
| --- | --- | --- |
| `mariadbd` | `/work/build/mariadb-android-arm64/sql/mariadbd` | 137 MiB unstripped, ELF64 AArch64 PIE, Android 30 / NDK r28c, `LOAD` align `0x4000`, `NEEDED` = `libdl.so, libm.so, libc.so` |
| `mariadb` | `/work/build/mariadb-android-arm64/client/mariadb` | 19 MiB unstripped, same ELF/Android metadata, non-interactive SQL client for the database updater |
| `mariadb-admin` | `/work/build/mariadb-android-arm64/client/mariadb-admin` | 11 MiB unstripped, same ELF/Android metadata, only Android system `NEEDED` libraries |
| `my_print_defaults` | `/work/build/mariadb-android-arm64/extra/my_print_defaults` | 2.6 MiB unstripped, same ELF/Android metadata, only Android system `NEEDED` libraries |

Static linkage in the three TLS targets includes wolfSSL 5.9.4. Other inputs include
PCRE2 10.49 `-lpcre2-8` (from the verified ARM64 install), NDK sysroot
`libz.a`, and static libc++. No `libssl.so`, `libcrypto.so`, `libz.so`, or host
library is in `DT_NEEDED`; no `RPATH`/`RUNPATH` is present. License mirrors for
MariaDB Server (GPLv2), Connector/C (LGPL-2.1), wolfSSL (MariaDB GPLv2 election), PCRE2
(BSD-3-Clause with PCRE2 exception), and zlib are under
`contrib/android/mariadb/licenses`.

## Verification

Run the cross-build verifier:

```sh
python3 tests/android_mariadb_build_check.py
```

It checks verified archive hashes, the provider patch (including a reverse
dry-run against the patched source tree), NDK/CMake/compiler metadata, Ninja
link rules, ELF/API/alignment/dependency metadata for all four binaries,
all three Bionic patches, the curses/termcap shim source, license mirrors, and
these documentation caveats. Expected marker:
`ANDROID_MARIADB_BUILD_PASS binaries=4 licenses=7 cross_build_only=yes`.

## Runtime payload staging

`tools/android_runtime_stage.py` produces a stripped runtime payload from the
four MariaDB ARM64 binaries, the Android ARM64 `authserver` and `worldserver`
binaries, and the native `companion_db`/`companion_runtime`/`companion_backup`/`companion_data`
helpers (built from
`contrib/android/companion/`; see `doc/ANDROID_COMPANION.md`). Output defaults
to `/work/build/android-runtime-stage` and contains:

- `lib/arm64-v8a/` containing `libmariadbd.so`, `libmariadb_cli.so`,
  `libmariadb_admin.so`, `libmy_print_defaults.so`, `libauthserver.so`,
  `libworldserver.so`, `libcompanion_db.so`, `libcompanion_runtime.so`, and
  `libcompanion_backup.so`, `libcompanion_data.so`: stripped ELF64 AArch64 PIE
  executables for execution from `applicationInfo.nativeLibraryDir` (writable
  app storage is not executable on modern Android).
- `share/mariadb/english/errmsg.sys`, generated `bootstrap.sql` from the six
  MariaDB system-table bootstrap SQL scripts with hostname-variable lines
  filtered out, and `mariadb_upgrade_info` (`11.8.10-MariaDB`).
- `sql/base`, `sql/updates`, and `modules/mod_playerbots/data/sql` trees used
  by the auth/world database updater.
- `templates/`: loopback-only `authserver.conf.in`/`worldserver.conf.in`,
  `mariadb.cnf.in` (socket-only `skip-networking`, private socket path,
  loopback default), `playerbots.conf.in` (safe disabled-by-default bot
  settings rendered from placeholders), and `post-init.sql.in` (pre-creates
  the four schemas, least-privilege app account, and removes remote root accounts).
- `licenses/`: MariaDB GPLv2, Connector/C LGPL-2.1, wolfSSL terms and MariaDB
  exception, OpenSSL Apache-2.0 for the separate game programs,
  PCRE2 BSD-3-Clause, zlib, Boost, Readline GPL-3.0, GPL-3.0 text, and a
  component notice summary.
- `manifest.json`: deterministic per-file SHA-256/size manifest plus artifact
  source hashes, ABI, native-library paths, and packaging contract.

The generated `scripts/mariadb-install-db` shell script is **not** shipped or
run: it is a host-configured script containing build-host paths. The companion
initializes first-run data by piping the staged `bootstrap.sql` into
`mariadbd --bootstrap`, then starts the socket-only server and applies rendered
`post-init.sql.in` through the staged `mariadb` client over the private Unix
socket.

Run the staging and Linux-asset checks:

```sh
python3 tools/android_runtime_stage.py
python3 tools/android_runtime_stage_check.py
```

Expected marker from the check:

```text
ANDROID_RUNTIME_STAGE_CHECK_PASS stage_files=1133 native_libs=8 cross_build_only=yes
```

The check stages fresh output, validates stripped native-library ELF metadata
(including the `companion_db`, `companion_runtime`, `companion_backup`, and `companion_data`
helper markers),
template substitution,
loopback/socket-only defaults, least-privilege SQL, manifest
tamper/extra-file/symlink rejection, and then exercises the staged bootstrap
SQL and post-init SQL against the Linux 11.8.10 engine (bootstrap,
socket-only startup, credential hardening, schema creation, persistence across
restart, graceful shutdown). The staged ARM64 binaries are not executed on the
host; this remains cross-build and shared-asset evidence only. The helper's
host-native functional path is covered separately by
`tests/companion_db_init_check.py`; the native runtime supervisor lifecycle is
covered by `tests/companion_runtime_check.py`, backup/restore by
`tests/companion_backup_check.py`, `tests/companion_data_check.py`, and all four ARM64 helpers are verified by
`tests/companion_db_build_check.py` (which emits `COMPANION_RUNTIME_BUILD_PASS`
and `COMPANION_BACKUP_BUILD_PASS`).

## Linux engine validation

Prepare the host PCRE2 static library under `/work/build/pcre2-host/install/lib64`
and the same patched tree, then run

```sh
bash contrib/android/mariadb/configure-wolfssl.sh linux
ninja -C /work/build/mariadb-linux-x64 -j4 mariadbd mariadb mariadb-admin my_print_defaults
bash tests/mariadb_wolfssl_check.sh
python3 tests/linux_baseline_check.py
```

Use an isolated network namespace for the TLS test with local loopback only.
The OpenSSL utility there creates disposable test certificates. It is never
linked to MariaDB. Use the matching Linux build for the host tests. Repeat
the socket-only startup, upgrade and recovery checks on ARM64 before release.

## Remaining gaps

- Broker trial 1 provides native Android ARM64 `mariadbd` bootstrap,
  start-stop, restart persistence, and auth/world version/help receipts only.
  Socket-only/no-TCP listener verification, SIGTERM/clean-stop proof with the
  companion helper, crash recovery, migrations, and resource measurement on
  Android ARM64 remain outstanding; Linux engine checks are not Android
  evidence.
- The offline Android 34 toolchain is available and the host APK packaging path
  (`tools/android_companion_apk.py`) builds, aligns, signs with an ephemeral
  host-verification key, and verifies `/work/build/loa-companion.apk`
  (SHA-256 `a721f7ea...`) as well as the listener-hardened rebuild
  `/work/build/loa-companion.listener-hardened.apk` (SHA-256 `7cc3aad7...`,
  separate stage `a8bdaa83...` requiring fresh review). No production
  signing/Keystore or device installation/run has been performed.
- Runtime staging and stripping are complete for the seven native executables
  (about 130 MiB stripped native libraries plus SQL/asset payload), and the
  native DB init helper passes host functional checks. The Android
  supervisor/foreground service, Keystore-backed pairing, and UI are compiled
  into the host-verified APK, but device execution/lifecycle and production
  signing/installation remain unverified.
- Bionic runtime compatibility remains unverified beyond compile/link checks:
  signals, AIO fallback, filesystem paths, `/proc`/system calls, thread naming,
  dynamic loading, and timezone/locale handling need on-device testing.
- The `mariadb` CLI is built as a non-interactive SQL runner with the
  curses/termcap stub; interactive terminal behavior is not supported.
- Playerbot workload memory/CPU/startup measurements and 8 GB device budget
  evidence are outstanding.
- License/source distribution obligations for a companion APK containing
  GPLv2/LGPL/GPLv3 binaries still require explicit release review and source
  offer materials.
