# Android companion licensing and distribution audit

Host-only packaging-hygiene audit of the independently distributed ARM64
companion package. It records packaged components, attribution files,
known-pattern content controls and release obligations. It is not a legal
opinion and does not establish license compatibility or distribution approval;
final release-engineering/legal review, production signing and device evidence
remain required.

## Packaged component inventory

Sixteen stripped ARM64 executables are shipped under `lib/arm64-v8a/` (tool
launchers under the same directory use `lib*.so` names):

- MariaDB Server 11.8.10 plus client tools: `mariadbd`, `mariadb` client,
  `mariadb-admin`, `my_print_defaults` (GPL-2.0).
- Companion native helpers: `companion_db`, `companion_runtime`,
  `companion_backup`, `companion_data`, `companion_control`,
  `companion_backend` (repository GPL-2.0). They link none of the libraries
  below but the C++ runtime.
- Server and extraction tools: `authserver`, `worldserver`, `mapextractor`,
  `vmap4extractor`, `vmap4assembler`, `mmaps_generator`. The file headers say
  GPL-2.0 or later, those of the map extractor GPL-3.0 or later. One header of
  the world server, `ScriptMgrMacros.h` from AzerothCore, says AGPL-3.0 or
  later. The compiled programs are therefore GPL-3.0 or later as a whole, which
  is also what OpenSSL 3 (Apache-2.0) and Readline 8.3 (GPL-3.0) in them need.

Runtime assets contain the schema/update SQL, templates, MariaDB bootstrap
support files and license notices. A build can also carry the server database
content described in `contrib/android/world/PROVENANCE.md`. No original or extracted game data,
personal databases, credentials, backups, logs, private keys
or EmuCoach components are packaged.

## License and attribution matrix

| Component | License | Staged attribution |
| --- | --- | --- |
| Original companion/server/extraction code | GPL-2.0 | `licenses/Project-COPYING` |
| MariaDB Server 11.8.10 and client tools | GPL-2.0 | `licenses/MariaDB-COPYING` |
| MariaDB Connector/C | LGPL-2.1 | `licenses/MariaDB-Connector-C-COPYING.LIB` |
| OpenSSL 3.5.10 | Apache-2.0 | `licenses/OpenSSL-LICENSE.txt` |
| PCRE2 10.49 | BSD-3-Clause with PCRE2 exception | `licenses/PCRE2-LICENCE.md` |
| zlib (NDK sysroot) | zlib license | `licenses/zlib-LICENSE` |
| Boost 1.89.0 | BSL-1.0 | `licenses/Boost-LICENSE_1_0.txt` |
| GNU Readline 8.3 | GPL-3.0 | `licenses/Readline-COPYING`, `licenses/GPL-3.0.txt` |
| AzerothCore header in the world server | AGPL-3.0+ | `licenses/AGPL-3.0.txt` |
| Code of others inside MariaDB | several | `licenses/MariaDB-THIRDPARTY.txt` |
| Recast, Detour | zlib license | `licenses/Recast-License.txt` |
| SFMT | BSD-3-Clause | `licenses/SFMT-LICENSE.txt` |
| bzip2 1.0.6 | BSD-style | `licenses/bzip2-LICENSE` |
| fmt | MIT | `licenses/fmt-LICENSE.rst` |
| Lua 5.2, G3D 9, gSOAP 2.8.117, UTF8-CPP, LLVM runtime | MIT, BSD, GPL-2.0+, BSL-1.0, Apache-2.0 with exception | `licenses/THIRD-PARTY-NOTICES.txt` |
| StormLib 8.04 | no license text in our copy | `licenses/THIRD-PARTY-NOTICES.txt` |
| NDK start files | BSD and others | `licenses/NDK-sysroot-NOTICE.txt` |
| Component summary | notice | `licenses/COMPONENTS.txt` |

Build-time-only host tools (Bison, M4) are not shipped in the stage, payload or
APK. `tests/android_runtime_stage_check.py` compares the notice with the link
command of each server and extraction program, so a library without a notice
fails the check. The libraries inside MariaDB are not compared that way.
`MariaDB-THIRDPARTY.txt` and `NDK-sysroot-NOTICE.txt` are copies from the sources
of MariaDB 11.8.10 (`THIRDPARTY`) and the NDK sysroot (`NOTICE`) without the
spaces at line ends.

## Enforced checks

`tools/android_distribution_audit.py` audits a stage directory, prepared payload
or signed APK:

- required license files exist at `licenses/`, match the repository license
  mirrors byte-for-byte, retain expected license text markers and contain no
  extra unlisted notice files;
- all license mirrors and `COMPONENTS.txt` match independently pinned SHA-256
  policy values in the audit tool, in addition to matching repository sources;
- `licenses/COMPONENTS.txt` exactly matches the generated component notice and
  is independently checked for the packaged component names, corresponding
  source/build-script and relinking obligations;
- native libraries are exactly the expected sixteen filenames, have valid
  ELF64 little-endian AArch64 `ET_DYN` headers with bounded program headers,
  match manifest sizes/hashes and contain no ELF files in runtime assets;
- manifest file lists exactly match runtime/payload assets and sizes/hashes,
  not merely supplied revision strings; provenance is present and valid with
  optional revision pinning and payload-to-manifest revision agreement;
- paths are relative, bounded, case-collision-free, symlink-free and limited to
  the known runtime roots, `manifest.json` and native library directory;
- known prohibited patterns are absent: game-data extensions/directories/
  basenames, database dumps, archives/backups, logs/sockets/pid files,
  private-key material, credential filenames, EmuCoach markers, account
  provisioning inserts and stray ELF assets. This is defense-in-depth pattern
  scanning, not proof against renamed/encoded/embedded content; the exact
  manifest allowlist and hashes are the primary file-set control;
- server database content is accepted only at `assets/world/`, only when
  `tools/android_world_seed.py` finds it identical to the source pinned in
  `contrib/android/world/world-seed.json`, and only as plain world tables: no
  account or character tables, no rows about players, no grants, users or other
  databases, and nothing newer than the server source. While its redistribution is
  not confirmed there, the audit fails with `WORLD_SEED_RIGHTS_UNCONFIRMED`.
  `--private-test` accepts such an APK for a local test and reports
  `world_content=private_test_only`; the APK builder refuses that option for the
  production flavor;
- APK entries are limited to runtime assets, that content, expected native libs, manifest/
  resource/dex, and signature metadata; duplicate names, encrypted entries,
  symlink entries, archive comments and unexpected top-level entries fail.

Stage, payload and APK verifiers invoke this audit. Stage and payload builds
also run verification on the temporary output before atomic publication, and
APK builds audit the signed temporary APK before replacing the output. The
report label `known_prohibited_patterns=none` intentionally does not claim
proven absence. `tools/android_runtime_stage.py --check --verify-sources`
additionally checks that every staged license mirror and `COMPONENTS.txt` still
matches current repository sources.

Run the checks:

```sh
python3 tools/android_distribution_audit.py --stage /work/build/android-runtime-stage
python3 tools/android_distribution_audit.py --payload /work/build/android-app-payload
python3 tools/android_distribution_audit.py --apk /work/build/loa-companion.apk
python3 tests/android_distribution_audit_check.py
```

`tests/android_distribution_audit_check.py` runs 81 synthetic valid and
negative cases with specific expected failure codes: missing/stale/mismatched/
extra licenses, pin-policy and component-notice trust regressions, revision
pinning, native inventory/ELF/manifest hash failures, runtime manifest set/hash
mismatches, prohibited paths/extensions/names/markers/ELF/SQL/archive material,
account seeds, server database content and its rights, symlinks, manifest and payload schemas, APK ABI/duplicate/extra
entries/comments and payload verification integration. Its output is host-only
fixture evidence (`ANDROID_DISTRIBUTION_AUDIT_CHECK_PASS cases=81
host_only=yes fixture_only=yes`).

## Corresponding source

An APK belongs to the commit in its `manifest.json`, the archives in
`contrib/android/sources.json` (`tools/android_sources.py` compares them) and the
patches and recipes in this repository. The ten shared MariaDB patches are in
`contrib/android/mariadb/patches/shared`; archive plus patches were compared with
the source tree the packaged MariaDB was built from. The public source leaves out
parts of the base project that nothing here compiles or reads and whose origin is
not clear; `UPSTREAM-BASE.txt` there lists them.

## Release-blocking findings requiring final review

- The right to redistribute the server database content is unconfirmed. The
  upstream project is GPL-2.0 as a whole, but the content includes quest and item
  texts of the game's publisher. Do not distribute an APK that carries it before
  the owner has settled this. The decision is recorded, with its basis, in
  `contrib/android/world/world-seed.json`. The same question concerns the texts in
  `sql/updates/world`, which are part of the source and of every APK; the audit does
  not refuse those.
- **MariaDB with OpenSSL 3.** MariaDB Server is GPL-2.0 only, OpenSSL 3.5.10 is
  Apache-2.0, and they are linked statically. The Free Software Foundation
  holds these two licenses incompatible, and the sources of MariaDB carry no
  exception for it. Way out without another product: build MariaDB with its own
  wolfSSL (`-DWITH_SSL=bundled`); `extra/wolfssl/wolfssl/LICENSING` allows
  GPL-2.0 in MariaDB. The server uses its private Unix socket only, so nothing
  changes for the owner, but it is a new database program that needs all
  database tests again. Not done; to be decided before binaries are published.
- **StormLib.** Our copy (from the server's upstream) has copyright lines, but no
  license text. Get the license from its author's project before publishing.
- **AzerothCore header.** Section 13 of the AGPL: who changes the program and lets
  others play on it over a network has to offer them the source. Either say so
  in the release or replace the small header.
- **License of the new code.** Most files under `contrib/android` have no header.
  This audit takes them as GPL-2.0 like the repository; the owner should confirm
  that or say "or later".
- **Icon.** Supplied by the owner. Who made it, and under which license it may be
  passed on, is not recorded yet.
- The static Readline link, GPL corresponding source/written offer, exact
  toolchain/recipes/patches and LGPL-2.1 Connector/C relinking materials must
  accompany any release distribution. QA host APKs use disposable ephemeral
  keys and are not distributable.
- The audit is host packaging hygiene only; it does not replace final
  release-engineering/legal review, production signing identity/Keystore
  control, or physical first-launch/extraction/lifecycle/account/gameplay
  evidence tracked in `ANDROID-PENDING.md`.
