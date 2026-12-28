# Android ARM64 MariaDB Provenance

This directory records the local Android ARM64 MariaDB Server build inputs,
the added Bionic source fixes and build shim, and license mirrors for the
resulting artifacts. It is cross-build evidence only; no Android device execution has
been performed.

## Server source and patches

- Source archive: `sources/mariadb-11.8.10.tar.gz`
  (`77d62a86477d5b836da960f5228eb4e13458692ab775f2ad95d55fd4a4d3b117`).
- Shared patches: `patches/shared`, ten files of the MariaDB 11.8 recipe of
  https://github.com/termux/termux-packages (`packages/mariadb`), under the
  license of the package they belong to, GPL-2.0. Unchanged except that empty
  context lines have lost their blank and one at the end of a file is gone,
  which `patch` accepts.
- Apply `cmake-mariadb_connector_c.cmake.patch.beforehostbuild` first, then the
  remaining nine shared `.patch` files, bytewise, with
  `patch --batch --forward --fuzz=0 -p1`. All ten apply cleanly. The recipe's
  `configure.cmake.patch` is left out: 11.8.10 has that header fix.
- Then apply the repository patches in order with the same patch flags:
  - `patches/0001-get_password-include-ctype.patch`: `mysys/get_password.c`
    calls `iscntrl()` and `isspace()` without including `<ctype.h>`. NDK r28c
    Clang 19 rejects implicit declarations on Bionic; the one-line include
    fixes the compile error without changing behavior.
  - `patches/0002-client-mysql-no-curses-headers.patch`: gates the
    `HAVE_VIDATTR` block in `client/mysql.cc` on the curses headers actually
    being present. The non-interactive SQL client builds without curses types;
    terminal initialization is disabled and readline falls back.
  - `patches/0003-readline-histlib-string-h.patch`: skips the legacy
    `extern char *strchr()` prototype in bundled readline's `histlib.h` when
    `<string.h>` is already included; Bionic's attributed declaration rejects
    the redundant prototype under Clang 19.
- Build-only curses/termcap shim: `curses_termcap_stub.c` in this directory is
  compiled with NDK r28c Clang (`--target=aarch64-linux-android30 -O2 -fPIC`)
  and archived as `/work/build/android-stubs/lib/libcurses.a` for configure
  and the `mariadb` client link. It provides `tgetent`, `tgetstr`, `tgetflag`,
  `tgetnum`, `tgoto`, `tputs`, `setupterm`, `vidattr`, and `PC`/`UP`/`BC`/
  `ospeed`, with terminal initialization returning failure. It is an original
  build/link compatibility shim, not an Android runtime terminal component.

- Also apply `patches/0004-bundled-wolfssl-connector.patch`. The stock recipe
  selects a different TLS library for Connector/C. The patch binds the
  bundled connector to MariaDB's own wolfSSL target, including its BIO,
  SNI and X.509 host checking APIs. Keep `NO_WOLFSSL_STUB` enabled.

## External build inputs

| Component | Verified archive | SHA-256 | Use |
| --- | --- | --- | --- |
| MariaDB Server | `sources/mariadb-11.8.10.tar.gz` | `77d62a86477d5b836da960f5228eb4e13458692ab775f2ad95d55fd4a4d3b117` | Server source |
| OpenSSL | `sources/openssl-3.5.10.tar.gz` | `809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03` | Game targets only, never an input to these four programs |
| PCRE2 | `mariadb/extras/pcre2-10.49.zip` | `40fa9173e167648fb872beaaeab667c8778eb37fabeefffa99a7753edb1a9479` | Static `libpcre2-8.a` linked into `mariadbd` |
| fmt | `mariadb/extras/fmt-12.2.0.zip` | `a2f4a8d51178f954e4c339007f77edd76ba0cb2e36f87a48e5a5403d9be5878f` | Local headers resolved for configure; no fmt library is linked into the four artifacts |
| zlib | NDK r28c sysroot | NDK NOTICE | Static sysroot `libz.a` linked into the artifacts |
| Host generators | verified Bison 3.8.2 and M4 1.4.21 | verified packages | Build-time host tools only, not packaged |

Toolchain: NDK r28c (`28.2.13676358`), Clang 19.0.1, `arm64-v8a`,
`android-30`, static libc++, Ninja Release build.

## Artifacts

Built with `cmake -S /work/build/mariadb-11.8.10-src
-B /work/build/mariadb-android-arm64 -G Ninja` for targets `mariadbd`,
`mariadb`, `mariadb-admin`, and `my_print_defaults`:

- `sql/mariadbd` (server executable)
- `client/mariadb` (non-interactive SQL client used by the DB updater; bundled
  Readline is statically linked with the termcap shim)
- `client/mariadb-admin` (administration/health client)
- `extra/my_print_defaults` (option-file helper)

Each is an ELF64 AArch64 PIE executable with `LOAD` alignment `0x4000` and
`DT_NEEDED` limited to Android system libraries (`libdl.so`, `libm.so`,
`libc.so`). The exact build commands and verification results are recorded in
`doc/ANDROID_MARIADB_BUILD.md`.

## License mirrors

| File | Source | Applies to |
| --- | --- | --- |
| `licenses/MariaDB-COPYING` | `COPYING` in MariaDB 11.8.10 source | MariaDB Server (GPL-2.0) |
| `licenses/MariaDB-Connector-C-COPYING.LIB` | `libmariadb/COPYING.LIB` in MariaDB 11.8.10 source | Bundled Connector/C library in `mariadb` and `mariadb-admin` (LGPL-2.1) |
| `licenses/OpenSSL-LICENSE.txt` | `LICENSE.txt` in OpenSSL 3.5.10 source | Game targets only (Apache-2.0) |
| `licenses/wolfSSL-LICENSING`, `licenses/wolfSSL-COPYING` | `extra/wolfssl/wolfssl/{LICENSING,COPYING}` | Bundled 5.9.4, elect GPLv2 for MariaDB Server and MariaDB Client Libraries |
| `licenses/PCRE2-LICENCE.md` | PCRE2 10.49 documentation | PCRE2 static library (BSD-3-Clause with PCRE2 exception) |
| `licenses/zlib-LICENSE` | zlib notice in verified MariaDB source; NDK `NOTICE` covers sysroot zlib | NDK sysroot zlib static library |

The Android client links MariaDB's bundled `extra/readline/libreadline.a`.
Its source header permits GPL version 2 or later. Keep its COPYING text with
the MariaDB sources. The separate Readline 8.3 archive is for game programs.

Use `configure-wolfssl.sh android` on an empty target directory. Both
`WITH_SSL=bundled` and `CONC_WITH_SSL=WOLFSSL` are required. The CLI tools
use the compatibility headers inside the MariaDB archive. All three TLS
targets link `extra/wolfssl/libwolfssl.a`. The option helper needs no TLS.
MariaDB Server is GPLv2; any distributed companion APK containing these
binaries must satisfy the corresponding source and notice obligations,
including relinking materials for LGPL-2.1 Connector/C and corresponding
source for GPL components. This build evidence does not resolve distribution
obligations for the application as a whole.
