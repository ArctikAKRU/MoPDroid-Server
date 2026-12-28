# Building MoPDroid Server

On Linux x86-64, without network access once everything below is in place. The result
is an unsigned APK that has been checked; signing is a separate step.

Use the [source snapshot and verification record](../../../release/README.md)
for the signed beta. The app embeds the original commit. The standalone export and
subsequent host tooling commits have their own IDs. Use a new clean checkout of
`98ec0bc783d025c4ceaa0dda14ae153f3f1a00fe` to reproduce the released inputs.
The tarball has the same source files and no Git metadata. Scripts using
`git rev-parse` need the Git checkout. Do not fabricate a commit ID.

## 1. Folders

The scripts expect fixed places. A container or bind mounts are the easiest way.

| Place | Content |
| --- | --- |
| `/work/server` | this repository, checked out, without local changes |
| `/work/build` | everything that is built, writable |
| `/packages/verified/sources` | the source archives from `contrib/android/sources.json` |
| `/packages/verified/mariadb/extras` | PCRE2 and fmt from the same list |
| `/ndk` | Android NDK r28c (28.2.13676358) |
| `/tools/android34` | `jdk` (OpenJDK 17), `sdk` with `build-tools/34.0.0` and `platforms/android-34`, and the file `env` |

`/tools/android34/env`:

```sh
export JAVA_HOME=/tools/android34/jdk ANDROID_HOME=/tools/android34/sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME ANDROID_NDK_HOME=/ndk
export ANDROID_JAR=$ANDROID_HOME/platforms/android-34/android.jar
export PATH=$JAVA_HOME/bin:$ANDROID_HOME/build-tools/34.0.0:$PATH
```

Used here: CMake 4.2.3, Ninja 1.13.2, Python 3.14, Bison 3.8.2, M4 1.4.21, patch. No
Gradle.

## 2. Source archives

`contrib/android/sources.json` names each archive with its address, SHA-256 and place.
The dependency TAR preserves the expected directory layout. Check the
release hashes first. In a fresh workspace unpack that TAR into
`/packages/verified` and verify the seven files:

```sh
python3 tools/android_sources.py --root /packages/verified
```

## 3. Libraries, database and programs

In this order, with the commands from the two documents:

1. [ANDROID_ARM64_BUILD.md](../../../doc/ANDROID_ARM64_BUILD.md), "Dependency rebuild
   from verified sources": Boost, OpenSSL, MariaDB Connector/C, Readline
2. The same document: configure `authserver` and `worldserver`
   (`/work/build/android-arm64`) and the extraction tools
   (`/work/build/android-arm64-tools`)
3. [ANDROID_MARIADB_BUILD.md](../../../doc/ANDROID_MARIADB_BUILD.md): patches, PCRE2,
   host tools, then `bash contrib/android/mariadb/configure-wolfssl.sh android` for MariaDB Server (`/work/build/mariadb-android-arm64`)

```sh
python3 tests/android_arm64_build_check.py
python3 tests/android_arm64_tools_check.py
python3 tests/android_mariadb_build_check.py
```

## 4. The APK

```sh
# From the clean source checkout with the build folders above prepared.
# Use the verified release APK as the source of the two pinned seed files.
# APK denotes its absolute path. Use a new output directory.
mkdir /work/build/verified-seed
unzip -j "$APK" assets/world/world-seed.zip assets/world/seed.json -d /work/build/verified-seed
bash tools/android_package.sh preview25 /work/build/verified-seed
```

Use the [current policy](../world/PROVENANCE.md) and current host tools for
release verification. With a verified seed, the current unsigned output is
`MoPDroid-Server-0.1.0-beta-FLAVOR-COMMIT-offline-unsigned.apk`. The official package uses the
bundled wolfSSL provider for MariaDB. The separate game programs use OpenSSL.

## 5. Verify the signed release

No private key is needed. Use the Android build tools and the source checkout.

```sh
apksigner verify --verbose --print-certs "$APK"
zipalign -c 4 "$APK"
python3 tools/android_distribution_audit.py --apk "$APK" \
  --expected-source-revision 69d3b0a3e830b43ef5e097a36747614c1ba277ce
```

Compare the certificate and file hash with the [release record](../../../release/README.md).
The expected result is a technical pass with the advisory
`WORLD_SEED_RIGHTS_UNCONFIRMED` and `world_content=rights_unconfirmed`.
For subsequent official
updates keep the same package and signing identity and increase the version
code. Never commit a key or password.

## 6. Same result twice

With one commit, one set of native programs and the same tools, the unsigned APK comes
out identical byte for byte. The native programs were compared in part: Boost, OpenSSL
and Readline came out identical, PCRE2 identical without its debug information. In
other folders debug paths change and, in OpenSSL, a compiled-in path; the two server
programs also contain their commit, its date and the folder of the source.

## 7. Tests

`tests/linux_baseline_check.py` runs the checks that need no phone. They also need a
Linux build of the extraction tools and of the servers in `/work/build/linux-x64`:

```sh
cmake -S . -B /work/build/linux-x64 -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DSERVERS=ON -DTOOLS=ON -DPLAYERBOTS=ON
ninja -C /work/build/linux-x64
python3 tests/linux_baseline_check.py
```

`tests/android_first_run_check.py --apk APK --flavor FLAVOR` plays the whole first run
on the computer, with a made-up game folder: generation, database, start, account,
login, backup, restart. It does not replace a test on a device.


## 8. Relinking static libraries

The release includes editable application sources, native sources, CMake targets,
build scripts, patches and the seven original inputs. To evaluate a change to
Connector/C, verify the original archives first. In a separate work area unpack
and modify the standalone 3.4.9 library for the game programs, or the bundled
`libmariadb` source under MariaDB 11.8.10 for the database clients.
Keep the headers and static archive together. Use the same NDK, ABI, API level
and static options as the [ARM64 recipe](../../../doc/ANDROID_ARM64_BUILD.md)
or [MariaDB recipe](../../../doc/ANDROID_MARIADB_BUILD.md), respectively.
Reconfigure in fresh build directories and relink all affected programs,
including the MMap tool for the standalone library. Check the link inputs,
run the relevant tests and regenerate the runtime manifest and APK from
the modified build. Changed inputs will not match the original hashes.
Keep the original pins and checks intact for verification of the original.
Use a separate test installation for modified binaries. Do not attempt an
in-place update of an official package with another key. Independent relinking
by an outside recipient remains unverified.

### Recipient source and relinking rights

Recipients may modify the LGPL-covered libraries for their own use and
reverse engineer to debug those modifications. Retain the LGPL text and
copyright notices. For the static-link source route in LGPL 2.1 section 6(a),
supply both the library source and the complete source of the work using it,
including the build scripts and other inputs needed to relink.

- For the game programs, rebuild Connector/C 3.4.9 in a separate prefix.
  Use the headers and archive from that same prefix, remove stale path
  references from a fresh CMake configuration and relink authserver,
  worldserver and mmaps_generator.
- For the database clients, apply all 14 patches in the documented order
  before modifying MariaDB 11.8.10's bundled Connector/C 3.4.12. Reconfigure
  the Android tree and relink mariadb and mariadb-admin. Check the resulting
  link commands for the intended library before packaging.
- Publish or supply the precise changes and corresponding sources when passing
  on covered modified versions. Sign personal builds with a separate key for an
  isolated installation. The official signing key is unnecessary. Verify the
  changed outputs using a fresh record and preserve the official checksums.


## Provenance of the retained native programs

For this release the Android version code increases from 1 to
2. The product version and application ID stay fixed. To reproduce the
unchanged binaries with their original revision strings, retain the original
ARM64 game and tools build trees from acd43adafa62e61b38a9be4559491fcae6397d23
and its helper build directory `android-companion.preview25-acd43ad`.
Build MariaDB from the new patched tree. Run the packaging command above with
flavor `preview25`, the verified world directory and environment variable
`MDS_ACD43AD_REFERENCE` pointing to the historical reference APK. This optional mode
requires a checkout with that ancestor and the exact baseline. It verifies the
source paths and fails if any payload bytes change beyond the three database
executables, Android version manifest, runtime manifest and provider notices.
Run `python3 tools/android_wolfssl_delta.py OLD.apk SIGNED.apk` after signing.
The normal build from corresponding source needs no old APK, key or prior
checkout. Its game binaries identify the new revision when recompiled.
