#!/bin/bash
# Usage: tools/android_package.sh FLAVOR [WORLD_CONTENT]
#
# From a clean commit: helper programs, server and extraction programs for ARM64, runtime stage, payload and an unsigned,
# checked APK. The libraries, MariaDB and the two configured build folders have to be there, see
# contrib/android/release/BUILDING.md.
#
# WORLD_CONTENT is the verified LoA seed directory for offline installations.
# The normal audit reports unresolved rights separately from technical failures.
set -Eeuo pipefail
cd "$(dirname "$0")/.."
FLAVOR=${1:?flavor}
WORLD=${2:-}
B=${LOA_BUILD_ROOT:-/work/build}
NDK=${ANDROID_NDK_HOME:-/ndk}
SHORT=$(git rev-parse --short=7 HEAD)
FULL=$(git rev-parse HEAD)
VERSION=$(sed -n 's/^RELEASE = "\(.*\)"$/\1/p' tools/android_companion_apk.py)
[ -n "$VERSION" ]
KIND=
[ -z "$WORLD" ] || KIND=-offline
HELPERS=$B/android-companion.$FLAVOR-$SHORT
REFERENCE=${MDS_ACD43AD_REFERENCE:-}
if [[ -n "$REFERENCE" ]]; then
  [[ "$FLAVOR" == preview25 && -n "$WORLD" ]]
  HELPERS=$B/android-companion.preview25-acd43ad
fi
STAGE=$B/android-runtime-stage.$FLAVOR-$SHORT
PAYLOAD=$B/android-app-payload.$FLAVOR-$SHORT$KIND
APK=$B/MoPDroid-Server-$VERSION-$FLAVOR-$SHORT$KIND-unsigned.apk
LOG=${APK%.apk}.build.log
BUILDS=(--companion-build "$HELPERS" --server-build "$B/android-arm64" --tools-build "$B/android-arm64-tools"
  --mariadb-build "${LOA_MARIADB_BUILD:-/work/build/mariadb-android-arm64}")
[ ! -e "$APK" ] && [ ! -e "$PAYLOAD" ] && [ ! -e "$LOG" ] || { echo "EXISTS $APK, its payload or its log"; exit 1; }

exec 3>&1 >"$LOG" 2>&1
trap 'rc=$?; m="FAILED line $LINENO rc=$rc: $BASH_COMMAND"; echo "$m"; echo "$m" >&3; tail -n 6 "$LOG" >&3; exit $rc' ERR

python3 tests/android_mariadb_build_check.py --build-dir "${LOA_MARIADB_BUILD:-/work/build/mariadb-android-arm64}"
if [[ -n "$REFERENCE" ]]; then
  # Retain only verified acd43ad game code. Check the complete payload below.
  git diff --exit-code acd43adafa62e61b38a9be4559491fcae6397d23 HEAD -- \
    CMakeLists.txt cmake src dep modules sql contrib/android/companion contrib/android/app/src/main/java
  for b in authserver worldserver; do
    grep -a -q -m1 acd43ada "$B/android-arm64/src/server/$b/$b"
    echo "REVISION_PASS $b acd43ada"
  done
else
cmake -S contrib/android/companion -B "$HELPERS" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release
ninja -C "$HELPERS" -j4
# Twice: ninja sees the new revision header only on the next run.
for i in 1 2; do
  ninja -C "$B/android-arm64" -j4 authserver worldserver
  ninja -C "$B/android-arm64-tools" -j4 mapextractor vmap4extractor vmap4assembler mmaps_generator
done
T=$B/android-arm64-tools/src/tools
S=$B/android-arm64/src/server
# The class that starts the playerbots; a build folder without -DPLAYERBOTS=ON has none.
grep -a -q -m1 PlayerbotsWorldScript "$S/worldserver/worldserver"
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-debug \
  "$T/map_extractor/mapextractor" "$T/vmap4_extractor/vmap4extractor" "$T/vmap4_assembler/vmap4assembler" \
  "$T/mmaps_generator/mmaps_generator" "$S/authserver/authserver" "$S/worldserver/worldserver"
for b in authserver worldserver; do
  grep -a -q -m1 "${FULL:0:8}" "$S/$b/$b"
  echo "REVISION_PASS $b ${FULL:0:8}"
done
fi

if [ ! -e "$STAGE" ]; then
  python3 tools/android_runtime_stage.py --output "$STAGE" "${BUILDS[@]}"
fi
python3 tools/android_runtime_stage.py --output "$STAGE" "${BUILDS[@]}" --check --verify-sources
set +u; source "${ANDROID34_ENV:-/tools/android34/env}"; set -u
if [ -n "$WORLD" ]; then
  python3 tools/android_world_seed.py --check --output "$WORLD"
  python3 tools/android_app_payload.py --stage "$STAGE" --output "$PAYLOAD" --world-seed "$WORLD"
else
  python3 tools/android_app_payload.py --stage "$STAGE" --output "$PAYLOAD"
fi
python3 tools/android_companion_apk.py --payload "$PAYLOAD" --flavor "$FLAVOR" --unsigned \
  --expected-source-revision "$FULL" --output "$APK"
python3 tools/android_distribution_audit.py --apk "$APK" --expected-source-revision "$FULL"
if [[ -n "$REFERENCE" ]]; then
  python3 tools/android_wolfssl_delta.py "$REFERENCE" "$APK"
fi
grep -h "_PASS\|_FAIL\|_WARN" "$LOG" | cut -c1-420 >&3
stat -c '%s bytes' "$APK" >&3
sha256sum "$APK" >&3
