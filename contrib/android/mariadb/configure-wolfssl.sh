#!/bin/bash
# Configure the patched MariaDB 11.8.10 tree. Run from the build namespace.
set -euo pipefail
export BISON_PKGDATADIR=/work/build/mariadb-host-tools/usr/share/bison
export M4=/work/build/mariadb-host-tools/usr/bin/m4
common=(-G Ninja -DWITH_SSL=bundled -DCONC_WITH_SSL=WOLFSSL
        -DCONC_DEFAULT_SSL_VERIFY_SERVER_CERT=ON -DCMAKE_DISABLE_FIND_PACKAGE_OpenSSL=TRUE)
case "${1:-}" in
android)
  export PKG_CONFIG_LIBDIR=/work/build/pcre2-arm64/install/lib/pkgconfig
cmake -S /work/build/mariadb-11.8.10-src \
  -B /work/build/mariadb-android-arm64 "${common[@]}" \
  -DCMAKE_TOOLCHAIN_FILE=/ndk/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 \
  -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_C_FLAGS=-Dushort=u_short \
  '-DCMAKE_CXX_FLAGS=-Dushort=u_short -Wno-register' \
  -DCMAKE_EXE_LINKER_FLAGS=-L/work/build/pcre2-arm64/install/lib \
  -DCMAKE_SHARED_LINKER_FLAGS=-L/work/build/pcre2-arm64/install/lib \
  -DCMAKE_MODULE_LINKER_FLAGS=-L/work/build/pcre2-arm64/install/lib \
  -DIMPORT_EXECUTABLES=/work/build/mariadb-host-build/import_executables.cmake \
  -DBISON_EXECUTABLE=/work/build/mariadb-host-tools/usr/bin/bison \
  -DM4_EXECUTABLE=/work/build/mariadb-host-tools/usr/bin/m4 \
  -DBUILD_CONFIG=mysql_release -DINSTALL_LAYOUT=DEB -DCMAKE_INSTALL_PREFIX=/work/build/mariadb-android-arm64/stage \
  -DFEATURE_SET=community -DENABLED_LOCAL_INFILE=ON -DWITH_EXTRA_CHARSETS=complex -DWITH_NUMA=0 \
  -DWITH_JEMALLOC=OFF -DWITH_INNODB_SNAPPY=OFF -DWITH_STRIPPED_CLIENT=ON \
  -DPLUGIN_AUTH_MYSQL_SHA2=STATIC -DPLUGIN_AUTH_PARSEC=STATIC -DPLUGIN_AUTH_PAM=NO \
  -DPLUGIN_DAEMON_EXAMPLE=NO -DPLUGIN_EXAMPLE=NO -DPLUGIN_SERVER_AUDIT=NO \
  -DWITH_ZLIB=system \
  -DZLIB_INCLUDE_DIR=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include \
  -DZLIB_LIBRARY=/ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libz.a \
  -DWITH_PCRE=system \
  -DPCRE2_INCLUDE_DIR=/work/build/pcre2-arm64/install/include \
  -DWITH_LIBFMT=system \
  -DLIBFMT_INCLUDE_DIR=/work/build/fmt-12.2.0-src/fmt-12.2.0/include \
  -DCURSES_INCLUDE_PATH=/work/build/android-stubs/include \
  -DCURSES_LIBRARY=/work/build/android-stubs/lib/libcurses.a \
  -DHAVE_UCONTEXT_H=False -DIGNORE_AIO_CHECK=YES \
  -DSTACK_DIRECTION=-1 \
  -DHAVE_SYSTEM_LIBFMT_EXITCODE=0 \
  -DLSTAT_FOLLOWS_SLASHED_SYMLINK_EXITCODE=0 \
  -DSTAT_EMPTY_STRING_BUG_EXITCODE=0 -DMASK_LONGDOUBLE_EXITCODE=1 \
  -DPLUGIN_TOKUDB=NO -DPLUGIN_ROCKSDB=NO -DPLUGIN_CONNECT=NO \
  -DPLUGIN_COLUMNSTORE=NO -DPLUGIN_GSSAPI=OFF \
  -DPLUGIN_AUTH_GSSAPI=NO -DPLUGIN_AUTH_GSSAPI_CLIENT=OFF \
  -DWITH_WSREP=False -DWITH_MARIABACKUP=OFF -DWITH_UNIT_TESTS=OFF \
  -DWITH_EMBEDDED_SERVER=OFF -DWITH_READLINE=OFF \
  -DWITH_INNODB_BZIP2=OFF -DWITH_INNODB_LZ4=OFF \
  -DWITH_INNODB_LZMA=OFF -DWITH_INNODB_LZO=OFF \
  -DWITH_ZSTD=OFF -DWITH_DTRACE=OFF

  ;;
linux)
  export PKG_CONFIG_LIBDIR=/work/build/pcre2-host/install/lib64/pkgconfig
  cmake -S /work/build/mariadb-11.8.10-src -B /work/build/mariadb-linux-x64 "${common[@]}" \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_CONFIG=mysql_release -DINSTALL_LAYOUT=DEB \
    -DCMAKE_INSTALL_PREFIX=/work/build/mariadb-linux-x64/stage \
    -DCMAKE_EXE_LINKER_FLAGS=-L/work/build/pcre2-host/install/lib64 \
    -DBISON_EXECUTABLE=/work/build/mariadb-host-tools/usr/bin/bison \
    -DWITH_PCRE=system -DPCRE2_INCLUDE_DIR=/work/build/pcre2-host/install/include \
    -DWITH_LIBFMT=system -DLIBFMT_INCLUDE_DIR=/work/build/fmt-12.2.0-src/fmt-12.2.0/include \
    -DPLUGIN_TOKUDB=NO -DPLUGIN_ROCKSDB=NO -DPLUGIN_CONNECT=NO -DPLUGIN_COLUMNSTORE=NO \
    -DPLUGIN_AUTH_GSSAPI=NO -DPLUGIN_AUTH_GSSAPI_CLIENT=OFF -DPLUGIN_AUTH_PAM=NO \
    -DWITH_LIBAIO=OFF -DIGNORE_AIO_CHECK=YES -DWITH_ZLIB=bundled -DWITH_NUMA=0 \
    -DWITH_UNIT_TESTS=OFF -DWITH_READLINE=OFF -DWITH_JEMALLOC=OFF -DWITH_WSREP=OFF \
    -DWITH_MARIABACKUP=OFF -DWITH_EMBEDDED_SERVER=OFF
  ;;
*) echo 'Usage: configure-wolfssl.sh android|linux' >&2; exit 2 ;;
esac
