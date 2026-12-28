# Building MoPDroid Server

On Linux x86-64, without network access once everything below is in place. The result
is an unsigned APK that has been checked; signing is a separate step.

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
Check them before use:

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
bash tools/android_package.sh FLAVOR VERIFIED_SEED_DIRECTORY
```

builds the helper programs, brings the servers and tools up to date with the commit,
collects everything with a manifest and writes
`/work/build/MoPDroid-Server-0.1.0-beta-FLAVOR-COMMIT-offline-unsigned.apk`. The flavors, with
their application IDs, are at the top of `tools/android_companion_apk.py`.

The APK names its commit, and the commit has to be in the repository you publish.

Prepare the verified seed directory using the [database policy](../world/PROVENANCE.md).
The normal audit reports unconfirmed rights as an advisory for the approved
upstream channel. Keep the database for offline setup. Review changed terms
and independent distribution requirements separately.

## 5. Sign and verify

Sign with your own key. Android accepts an update only with the same key, so keep it
safe and never put it into this repository.

```sh
source /tools/android34/env
apksigner sign --v4-signing-enabled false --ks KEYSTORE --out SIGNED.apk UNSIGNED.apk
python3 tools/android_companion_apk.py --payload /work/build/android-app-payload.FLAVOR-COMMIT-offline \
  --flavor FLAVOR --verify-only --output SIGNED.apk \
  --expected-source-revision FULL_COMMIT --expected-cert-sha256 CERTIFICATE
```

This checks the signature, the commit, each packed file against the build, the picture
and the names in the manifest, and that nothing else is inside.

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

## Provider-only update from acd43ad

For the first wolfSSL candidate the Android version code increases from 1 to
2. The product version and application ID stay fixed. To reproduce the
unchanged binaries with their original revision strings, retain the original
ARM64 game and tools build trees from acd43adafa62e61b38a9be4559491fcae6397d23
and its helper build directory `android-companion.preview25-acd43ad`.
Build MariaDB from the new patched tree. Run the packaging command above with
flavor `preview25`, the verified world directory and environment variable
`MDS_ACD43AD_REFERENCE` pointing to the original signed APK. This optional mode
requires a checkout with that ancestor and the exact baseline. It verifies the
source paths and fails if any payload bytes change beyond the three database
executables, Android version manifest, runtime manifest and provider notices.
Run `python3 tools/android_wolfssl_delta.py OLD.apk SIGNED.apk` after signing.
The normal build from corresponding source needs no old APK, key or prior
checkout. Its game binaries identify the new revision when recompiled.
