# Third-party notices and source index

This index covers the signed Android ARM64 package for build `69d3b0a`. Keep this
directory with the APK, the [source record](../release/README.md), both source
archives and the credits in [NOTICE](../contrib/android/release/NOTICE.md).
The 20 files in [apk](apk/) are byte copies from `assets/runtime/licenses/`.
[COMPONENTS.txt](apk/COMPONENTS.txt) identifies the native programs. The 13 files
in [supplemental](supplemental/) accompany this release separately. They were
not inserted into the tested APK. Check both sets with `sha256sum -c SHA256SUMS`
from this directory.

## What ships

| Component | Texts, authors and corresponding source |
|---|---|
| Android application, six native helpers | [Project GPL v2](apk/Project-COPYING) and [scope and artwork authorization](../contrib/android/release/PROJECT-LICENSE.md). See `contrib/android`, `tools` and the C/C++ sources. The project retains the upstream notices. |
| LoA server, playerbots, extractors | [Upstream credits](../THANKS.md), [GPL v2](apk/Project-COPYING), [GPL v3](apk/GPL-3.0.txt) and [AGPL v3](apk/AGPL-3.0.txt). The map extractor and the AzerothCore header in worldserver have distinct terms. See [scope](../contrib/android/release/NOTICE.md). |
| MariaDB Server 11.8.10, client utilities, storage engines | [GPL v2 only](apk/MariaDB-COPYING), [third-party terms](apk/MariaDB-THIRDPARTY.txt), [copyright](supplemental/MariaDB-copyright.h), [InnoDB Google](supplemental/InnoDB-Google.txt) and [Percona](supplemental/InnoDB-Percona.txt) notices. Includes the [bundled command-line Readline](supplemental/MariaDB-internal-readline-COPYING.txt), distinct from the server's standalone Readline. Source archive includes the internal libraries. |
| MariaDB patches and terminal support | [Termux patch terms](supplemental/Termux-packages-LICENSE.md) apply the package's license. [Patch directory](../contrib/android/mariadb/patches/shared), [local terminal stub](../contrib/android/mariadb/curses_termcap_stub.c) and [recipe](../doc/ANDROID_MARIADB_BUILD.md) are included. |
| MariaDB Connector/C | [LGPL 2.1](apk/MariaDB-Connector-C-COPYING.LIB). [3.4.9](supplemental/Connector-C-3.4.9-README.txt) is the separate library for the game programs. [3.4.12](supplemental/Connector-C-3.4.12-README.txt) is included under `libmariadb` in MariaDB 11.8.10 for database utilities. Both source distributions are supplied. See the PHP acknowledgments below. |
| wolfSSL 5.9.4 | [MariaDB exception](apk/wolfSSL-LICENSING) and [full terms](apk/wolfSSL-COPYING). GPLv2 elected for MariaDB Server and MariaDB Client Libraries only. Source under extra/wolfssl in the MariaDB 11.8.10 archive. Preserve all patches including 0004 in the project source. |
| OpenSSL 3.5.10 (game binaries only) | [Apache 2.0](apk/OpenSSL-LICENSE.txt), [OpenSSL authors and contributors](supplemental/OpenSSL-AUTHORS.md). Copyright The OpenSSL Project Authors and respective contributors. Retain individual copyright notices in the source archive. The older OpenSSL terms in MariaDB's historical documentation do not describe this 3.5.10 library. |
| PCRE2 10.49, fmt 12.2.0 | MariaDB build inputs. [PCRE2 license and exception](apk/PCRE2-LICENCE.md) and [fmt 12.2.0 MIT](supplemental/fmt-12.2.0-LICENSE.txt). Both source ZIPs accompany the release. |
| Boost 1.89.0 and GNU Readline 8.3 | [Boost 1.0](apk/Boost-LICENSE_1_0.txt), [Readline GPL v3](apk/Readline-COPYING). See the external source archives. |
| StormLib 8.10 and bundled routines | [Origin and author notices](apk/THIRD-PARTY-NOTICES.txt), [upstream MIT text](supplemental/StormLib-LICENSE), [source](../dep/StormLib). See the version note below. |
| zlib and bzip2 1.0.6 | [zlib](apk/zlib-LICENSE), [bzip2](apk/bzip2-LICENSE). The Android build uses the NDK zlib and [project bzip2](../dep/bzip2). StormLib's Windows-only zlib and bzip2 objects are not linked in Android. |
| Recast and Detour, SFMT, fmt 7.1.3 | [Recast license](apk/Recast-License.txt), [SFMT terms](apk/SFMT-LICENSE.txt), [fmt MIT](apk/fmt-LICENSE.rst). Source is under `dep/recastnavigation`, `dep/SFMT` and `dep/fmt`. |
| Lua 5.2, G3D 9, gSOAP 2.8.117, UTF8-CPP | [Consolidated notices](apk/THIRD-PARTY-NOTICES.txt) cover Lua.org and PUC-Rio, Morgan McGuire and Berkeley contributors, Robert van Engelen and Genivia, and UTF8-CPP. Sources in `dep/lualib`, `dep/g3dlite`, `dep/gsoap`, `dep/utf8cpp`. gSOAP uses the GPL option. |
| Android NDK r28c, C++ runtime and startup files | [NDK sysroot](apk/NDK-sysroot-NOTICE.txt), [LLVM, libc++, libc++abi, libunwind and compiler runtime terms and exceptions](supplemental/LLVM-NDK-r28c-NOTICE.txt). The latter is the NDK LLVM toolchain NOTICE. Android system libraries reside on the device. |

## Connector/C acknowledgments

The PHP Group and the original contributors retain their copyright in PHP-derived
portions of Connector/C. The source headers include both licensing versions.
The following acknowledgments refer to those portions, not to a PHP runtime.

> This product includes PHP, freely available from <http://www.php.net/>.

> This product includes PHP software, freely available from <http://www.php.net/software/>.

[PHP License 3.0](supplemental/PHP-3_0.txt) and [3.01](supplemental/PHP-3_01.txt)
come from the original [3.0](https://www.php.net/license/3_0.txt) and
[3.01](https://www.php.net/license/3_01.txt) texts. See `ma_password.c`,
`ma_stmt_codec.c`, `ma_charset.c`, `mariadb_stmt.c` and `ma_loaddata.c`.

## StormLib version and provenance

The [vendored header](../dep/StormLib/src/StormLib.h) declares 8.10. Ladislav Zezula's
original copyright and local change notices are retained. The library includes
Igor Pavlov's LZMA, Bob Jenkins' lookup3, Tom St Denis' LibTomCrypt and LibTomMath,
and Ladislav Zezula's compression routines. Their notices are preserved in source.
The MIT text comes from the [author's project](https://github.com/ladislav-zezula/StormLib/blob/a8a92ccc92f786f56c0c306152de2b7bde53cc45/LICENSE)
at blob `2cb432d4ec85706acfb1a606bcc010a70b96ed86`. It postdates this version.
The inherited 8.10 tree had no standalone license. Preserve this qualification. Under the
[standing owner policy](../doc/ANDROID_LICENSING_AUDIT.md#standing-stormlib-810-policy),
this historical scope question is a non-blocking advisory. The [MS-06 comparison](../release/MS-06.md)
identifies the earliest MIT text, matching translation units and differing sources.

## Source, relinking and scope

The [source manifest](../contrib/android/sources.json) pins all seven external
inputs. The release provides those exact archives, rather than relying on
availability of upstream downloads. Follow [the rebuild and relink instructions](../contrib/android/release/BUILDING.md).
Preserve the ability to use a modified library and the original notices in the
corresponding sources. If you modify the networked world server, provide its users
access to the corresponding source as discussed in the AGPL notice.

This is a record of materials and the observed build. It cannot grant rights in
third-party works. The existing [release review](../release/README.md) records
remaining scope and redistribution questions. See [MS-06](../release/MS-06.md)
for the current disposition. No third-party license terms were changed.
