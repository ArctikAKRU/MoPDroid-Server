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
   host tools, MariaDB Server (`/work/build/mariadb-android-arm64`)

```sh
python3 tests/android_arm64_build_check.py
python3 tests/android_arm64_tools_check.py
python3 tests/android_mariadb_build_check.py
```

## 4. The APK

```sh
bash tools/android_package.sh FLAVOR
```

builds the helper programs, brings the servers and tools up to date with the commit,
collects everything with a manifest and writes
`/work/build/MoPDroid-Server-0.1.0-beta-FLAVOR-COMMIT-unsigned.apk`. The flavors, with
their application IDs, are at the top of `tools/android_companion_apk.py`.

The APK names its commit, and the commit has to be in the repository you publish.

Server database content: `contrib/android/world/PROVENANCE.md` explains how an APK can
carry it. Such an APK is refused for distribution as long as the right to redistribute
it is not confirmed there. Without it the owner of the device imports a database
package in the app.

## 5. Sign and verify

Sign with your own key. Android accepts an update only with the same key, so keep it
safe and never put it into this repository.

```sh
source /tools/android34/env
apksigner sign --v4-signing-enabled false --ks KEYSTORE --out SIGNED.apk UNSIGNED.apk
python3 tools/android_companion_apk.py --payload /work/build/android-app-payload.FLAVOR-COMMIT \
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
