#!/usr/bin/env bash
#
# Build and test compile the USBSID-Pico driver sources.
#
# Usage: test/ci/build.sh <src|vice>
#
#   src   driver-repo/src: C++ library, C interfaces, C++ and C API tests
#   vice  driver-repo/libusbsiddrv-vice: src sources copied in by
#         sync_vice.sh, same as src plus a test of the calls VICE makes
#
# Besides CXXSTDS every target gets one build without C++ exceptions, the way
# VICE configure compiles C++ (-fno-exceptions), as C++11 (VICE's minimum
# standard).
#
# Environment:
#   CC, CXX   compilers (default: cc, c++)
#   CXXSTDS   C++ standards to build, space separated (default: c++17)
#   CSTDS     C standards to build the C tests with (default: c99 c11)
#   OUT_DIR   output directory (default: ci-out/<target>)
#   BUILD_ARCH  macOS only: target architecture (default: host), see
#               macos_arm64.sh. Tests of a foreign architecture link but do
#               not run
#
# Every build is made three times: default, with -DUSBSID_SID_STREAM (SID stream
# host API) and with -DUSBSID_HARDSID (HardSID), both off by default. Output
# directories of these variants end in -stream and -hardsid. HardSID tests run on
# a simulated 4U and UPlay that replace libusb.
#
# Per C++ standard: every .cpp compiles to an object, these objects form a
# static and a shared library, test programs link against the static
# library and run. The tests need no hardware.

set -eu

TARGET="${1:-}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TESTS="$ROOT/test/ci"

CC="${CC:-cc}"
CXX="${CXX:-c++}"
CXXSTDS="${CXXSTDS:-c++17}"
CSTDS="${CSTDS:-c99 c11}"
OUT_DIR="${OUT_DIR:-$ROOT/ci-out/$TARGET}"

case "$TARGET" in
  src)
    SRC_DIR="$ROOT/src"
    WARN="-Wall -Wextra -Werror"
    C_TESTS="c_api_test.c"
    CXX_TESTS="cpp_api_test.cpp logical_map_test.cpp"
    NOEXC_STD="c++11"
    ;;
  vice)
    bash "$TESTS/sync_vice.sh"
    SRC_DIR="$ROOT/libusbsiddrv-vice"
    WARN="-Wall -Wextra -Werror"
    C_TESTS="c_api_test.c vice_c_api_test.c"
    CXX_TESTS="cpp_api_test.cpp logical_map_test.cpp"
    # VICE configure falls back to -std=c++11 on older compilers
    NOEXC_STD="c++11"
    ;;
  *)
    echo "usage: $0 <src|vice>" >&2
    exit 2
    ;;
esac

ARCH="$(uname -m)"
ARCH_FLAGS=""
RUN_TESTS=1
if [ "$(uname -s)" = Darwin ] && [ "${BUILD_ARCH:-$ARCH}" != "$ARCH" ]; then
  ARCH="$BUILD_ARCH"
  ARCH_FLAGS="-arch $ARCH"
  RUN_TESTS=0
fi

# Run a test program unless it is built for a foreign architecture
run_test() {
  if [ "$RUN_TESTS" = 1 ]; then "$@"; else echo "-- skip run, built for $ARCH"; fi
}

case "$(uname -s)" in
  Linux*)                SHARED_FLAGS="-shared -Wl,--no-undefined"; SHARED_EXT="so";    EXE="" ;;
  Darwin*)               SHARED_FLAGS="-dynamiclib";                SHARED_EXT="dylib"; EXE="" ;;
  MINGW*|MSYS*|CYGWIN*)  SHARED_FLAGS="-shared";                    SHARED_EXT="dll";   EXE=".exe" ;;
  *)                     SHARED_FLAGS="-shared";                    SHARED_EXT="so";    EXE="" ;;
esac

LIBUSB_CFLAGS="$(pkg-config --cflags libusb-1.0)"
LIBUSB_LIBS="$(pkg-config --libs libusb-1.0)"

echo "== target:   $TARGET ($SRC_DIR)"
echo "== platform: $(uname -s) $ARCH"
echo "== CC:       $CC ($("$CC" --version | head -n 1))"
echo "== CXX:      $CXX ($("$CXX" --version | head -n 1))"
echo "== libusb:   $LIBUSB_CFLAGS $LIBUSB_LIBS"

mkdir -p "$OUT_DIR"

# Build list: <std> or <std>:noexc
BUILDS="$CXXSTDS $NOEXC_STD:noexc"

for VARIANT in default stream hardsid; do
for SPEC in $BUILDS; do
  CXXSTD="${SPEC%%:*}"
  case "$SPEC" in
    *:noexc) MODE_FLAGS="-fno-exceptions"; BUILD="$OUT_DIR/$CXXSTD-noexc" ;;
    *)       MODE_FLAGS="";                BUILD="$OUT_DIR/$CXXSTD" ;;
  esac
  DEFS=""
  if [ "$VARIANT" = "stream" ]; then
    DEFS="-DUSBSID_SID_STREAM"
    BUILD="$BUILD-stream"
  elif [ "$VARIANT" = "hardsid" ]; then
    DEFS="-DUSBSID_HARDSID"
    BUILD="$BUILD-hardsid"
  fi
  mkdir -p "$BUILD/obj"
  echo
  echo "==== $TARGET ($VARIANT): -std=$CXXSTD $MODE_FLAGS $DEFS"

  # Compile every driver source
  OBJS=""
  for SRC in "$SRC_DIR"/*.cpp; do
    OBJ="$BUILD/obj/$(basename "${SRC%.cpp}").o"
    echo "-- compile $(basename "$SRC")"
    # shellcheck disable=SC2086
    "$CXX" $ARCH_FLAGS -std="$CXXSTD" $WARN $MODE_FLAGS $DEFS -fPIC -pthread $LIBUSB_CFLAGS -I"$SRC_DIR" \
      -c "$SRC" -o "$OBJ"
    OBJS="$OBJS $OBJ"
  done

  # Static library
  STATIC="$BUILD/libusbsiddrv.a"
  rm -f "$STATIC"
  # shellcheck disable=SC2086
  ar rcs "$STATIC" $OBJS
  echo "-- static  $(basename "$STATIC")"

  # Shared library, fails on unresolved symbols
  SHARED="$BUILD/libusbsiddrv.$SHARED_EXT"
  # shellcheck disable=SC2086
  "$CXX" $ARCH_FLAGS $SHARED_FLAGS -pthread $OBJS $LIBUSB_LIBS -o "$SHARED"
  echo "-- shared  $(basename "$SHARED")"

  # C API tests: strict C compile, C++ linker for the C++ runtime
  for T in $C_TESTS; do
    for CSTD in $CSTDS; do
      NAME="${T%.c}-$CSTD"
      echo "-- test    $NAME"
      # shellcheck disable=SC2086
      "$CC" $ARCH_FLAGS -std="$CSTD" -pedantic -Wall -Wextra -Werror $DEFS -I"$SRC_DIR" \
        -c "$TESTS/$T" -o "$BUILD/$NAME.o"
      # shellcheck disable=SC2086
      "$CXX" $ARCH_FLAGS -pthread "$BUILD/$NAME.o" "$STATIC" $LIBUSB_LIBS -o "$BUILD/$NAME$EXE"
      run_test "$BUILD/$NAME$EXE"
    done
  done

  # C++ API tests
  for T in $CXX_TESTS; do
    NAME="${T%.cpp}"
    echo "-- test    $NAME"
    # shellcheck disable=SC2086
    "$CXX" $ARCH_FLAGS -std="$CXXSTD" $WARN $MODE_FLAGS $DEFS -pthread $LIBUSB_CFLAGS -I"$SRC_DIR" \
      "$TESTS/$T" "$STATIC" $LIBUSB_LIBS -o "$BUILD/$NAME$EXE"
    run_test "$BUILD/$NAME$EXE"
  done

  # HardSID tests, no libusb
  if [ "$VARIANT" = "hardsid" ]; then
    echo "-- test    hs_test"
    # shellcheck disable=SC2086
    "$CXX" $ARCH_FLAGS -std="$CXXSTD" $WARN $MODE_FLAGS $DEFS -pthread $LIBUSB_CFLAGS -I"$SRC_DIR" \
      "$ROOT/test/hardsid/hs_test.cpp" "$ROOT/test/hardsid/fake_libusb.cpp" "$STATIC" -o "$BUILD/hs_test$EXE"
    run_test "$BUILD/hs_test$EXE" ci
  fi
done
done

echo
echo "==== $TARGET: all builds and tests passed ($BUILDS, default, stream and hardsid)"
