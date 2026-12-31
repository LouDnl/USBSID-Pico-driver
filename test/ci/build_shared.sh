#!/usr/bin/env bash
#
# Build the USBSID-Pico driver as a release shared library for the current
# platform and stage it as an archive.
#
# Usage: test/ci/build_shared.sh <version> <out_dir>
#
# <version> is the tag without its prefix (1.0.0 for v1.0.0). Needs a C++17
# compiler, pkg-config and libusb-1.0. No hardware is needed.
#
# Platforms (archive name USBSID-Pico-driver-lib-<platform>-<version>):
#   linux-<arch>     libusbsiddrv.so.<major> (SONAME), libusbsiddrv.so link,
#                    libusb-1.0 stays a system dependency. .tar.gz
#   macos-<arch>     libusbsiddrv.dylib with libusb-1.0.dylib copied next to
#                    it, both loading from @loader_path, ad hoc signed.
#                    .tar.gz
#   windows-x86_64   MSYS2 UCRT64: bin/usbsiddrv.dll, lib/libusbsiddrv.dll.a
#                    import library, bin/libusb-1.0.dll bundled, libgcc and
#                    libstdc++ linked statically. .zip
#
# Archive layout: lib/ (or bin/ on Windows), include/ (public headers and
# usbsid_protocol.h), lib/pkgconfig/usbsiddrv.pc (Linux, macOS), LICENSE,
# LICENSE-EXCEPTION, README.md, VERSION. macOS and Windows add LICENSE-libusb,
# Windows also LICENSE-libwinpthread if its DLL is bundled.
#
# Every public symbol is exported: sources use default symbol visibility and
# no export macros, MinGW exports all symbols of a DLL built that way.
#
# Environment:
#   CXX         C++ compiler (default: c++)
#   BUILD_ARCH  macOS only: target architecture (default: host), see
#               macos_arm64.sh
#
# Output in <out_dir>: the archive and SHA256SUMS. A work directory
# (work.XXXXXX, objects and staged tree) is created there and kept for
# inspection. Existing files with the same names are replaced.

set -eu

VERSION="${1:-}"
OUT_DIR="${2:-}"
if [ -z "$VERSION" ] || [ -z "$OUT_DIR" ]; then
  echo "usage: $0 <version> <out_dir>" >&2
  exit 2
fi

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
CXX="${CXX:-c++}"
MAJOR="${VERSION%%.*}"
HEADERS="USBSID.h USBSIDInterface.h USBSID_Manager.h USBSIDManagerInterface.h usbsid_protocol.h"

# sha256sum on Linux and MSYS2, shasum on macOS
sha256() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$@"; else shasum -a 256 "$@"; fi
}

ARCH="$(uname -m)"
ARCH_FLAGS=""
case "$(uname -s)" in
  Linux*)
    OS=linux
    ;;
  Darwin*)
    OS=macos
    ARCH="${BUILD_ARCH:-$ARCH}"
    ARCH_FLAGS="-arch $ARCH"
    ;;
  MINGW*|MSYS*|CYGWIN*)
    OS=windows
    ARCH=x86_64
    ;;
  *)
    echo "ERROR: unsupported platform $(uname -s)" >&2
    exit 1
    ;;
esac
PLATFORM="$OS-$ARCH"
NAME="USBSID-Pico-driver-lib-$PLATFORM-$VERSION"

WORK="$(mktemp -d -p "$OUT_DIR" work.XXXXXX)"
OBJ="$WORK/obj"
PKG="$WORK/$NAME"
mkdir -p "$OBJ" "$PKG/include"

LIBUSB_CFLAGS="$(pkg-config --cflags libusb-1.0)"
LIBUSB_LIBS="$(pkg-config --libs libusb-1.0)"

echo "== platform: $PLATFORM"
echo "== CXX:      $CXX ($("$CXX" --version | head -n 1))"
echo "== version:  $VERSION (major $MAJOR)"
echo "== work:     $WORK"

# Compile every driver source, release flags
OBJS=""
for SRC in "$ROOT"/src/*.cpp; do
  O="$OBJ/$(basename "${SRC%.cpp}").o"
  echo "-- compile $(basename "$SRC")"
  # shellcheck disable=SC2086
  "$CXX" $ARCH_FLAGS -std=c++17 -O2 -Wall -fPIC -pthread $LIBUSB_CFLAGS -I"$ROOT/src" -c "$SRC" -o "$O"
  OBJS="$OBJS $O"
done

PC_REQ=""
case "$OS" in
  linux)
    mkdir -p "$PKG/lib/pkgconfig"
    REAL="libusbsiddrv.so.$VERSION"
    SONAME="libusbsiddrv.so.$MAJOR"
    # shellcheck disable=SC2086
    "$CXX" -shared -pthread -Wl,--no-undefined -Wl,-soname,"$SONAME" $OBJS $LIBUSB_LIBS \
      -o "$PKG/lib/$REAL"
    # Dependency symlinks: real file keeps the full version
    ln -sf "$REAL" "$PKG/lib/$SONAME"
    ln -sf "$SONAME" "$PKG/lib/libusbsiddrv.so"
    PC_REQ="Requires.private: libusb-1.0"
    ;;

  macos)
    mkdir -p "$PKG/lib/pkgconfig"
    LIB="$PKG/lib/libusbsiddrv.dylib"
    # shellcheck disable=SC2086
    "$CXX" $ARCH_FLAGS -dynamiclib -pthread -Wl,-install_name,@rpath/libusbsiddrv.dylib \
      -compatibility_version "$MAJOR.0.0" -current_version "$MAJOR.0.0" \
      $OBJS $LIBUSB_LIBS -o "$LIB"
    # Bundle libusb and load it from the directory of libusbsiddrv.dylib
    DEP="$(otool -L "$LIB" | awk '/libusb-1\.0.*\.dylib/ { print $1; exit }')"
    if [ -z "$DEP" ]; then
      echo "ERROR: libusb dependency not found in $LIB" >&2
      exit 1
    fi
    # Install name of a cross built libusb is no path on this machine
    cp -L "$(pkg-config --variable=libdir libusb-1.0)/$(basename "$DEP")" "$PKG/lib/libusb-1.0.dylib"
    chmod u+w "$PKG/lib/libusb-1.0.dylib"
    # libusb is LGPL, ship its license text with the bundled dylib
    cp "$(pkg-config --variable=prefix libusb-1.0)/COPYING" "$PKG/LICENSE-libusb"
    install_name_tool -id @loader_path/libusb-1.0.dylib "$PKG/lib/libusb-1.0.dylib"
    install_name_tool -change "$DEP" @loader_path/libusb-1.0.dylib "$LIB"
    # install_name_tool invalidates signatures, arm64 refuses unsigned code
    codesign --force -s - "$PKG/lib/libusb-1.0.dylib"
    codesign --force -s - "$LIB"
    lipo "$LIB" -verify_arch "$ARCH"
    lipo "$PKG/lib/libusb-1.0.dylib" -verify_arch "$ARCH"
    echo "-- otool -L"
    otool -L "$LIB"
    ;;

  windows)
    mkdir -p "$PKG/bin" "$PKG/lib"
    # shellcheck disable=SC2086
    "$CXX" -shared -pthread -static-libgcc -static-libstdc++ \
      -Wl,--out-implib,"$PKG/lib/libusbsiddrv.dll.a" \
      $OBJS $LIBUSB_LIBS -o "$PKG/bin/usbsiddrv.dll"
    # Bundle every non-system DLL the build links: libusb, plus
    # libwinpthread if the toolchain does not link it statically
    PREFIX="$(pkg-config --variable=prefix libusb-1.0)"
    for D in $(objdump -p "$PKG/bin/usbsiddrv.dll" | awk '/DLL Name:/ { print $3 }'); do
      if [ -f "$PREFIX/bin/$D" ]; then
        cp "$PREFIX/bin/$D" "$PKG/bin/$D"
        echo "-- bundled $D"
      fi
    done
    if [ ! -f "$PKG/bin/libusb-1.0.dll" ]; then
      echo "ERROR: libusb-1.0.dll not bundled" >&2
      exit 1
    fi
    echo "-- DLL dependencies"
    objdump -p "$PKG/bin/usbsiddrv.dll" | grep "DLL Name:"
    # libusb is LGPL, ship its license text with the bundled DLL
    if [ -f "$PREFIX/share/licenses/libusb/COPYING" ]; then
      cp "$PREFIX/share/licenses/libusb/COPYING" "$PKG/LICENSE-libusb"
    fi
    # libwinpthread is MIT and BSD-3-Clause, both require their text with the DLL
    if [ -f "$PKG/bin/libwinpthread-1.dll" ]; then
      cp "$PREFIX/share/licenses/libwinpthread/COPYING" "$PKG/LICENSE-libwinpthread"
    fi
    ;;
esac

# pkg-config file, relative to its own location (Linux, macOS)
if [ "$OS" != windows ]; then
  {
    echo 'prefix=${pcfiledir}/../..'
    echo 'libdir=${prefix}/lib'
    echo 'includedir=${prefix}/include'
    echo
    echo 'Name: usbsiddrv'
    echo 'Description: USBSID-Pico C/C++ driver'
    echo "Version: $VERSION"
    echo 'Libs: -L${libdir} -lusbsiddrv'
    echo 'Cflags: -I${includedir}'
    [ -n "$PC_REQ" ] && echo "$PC_REQ"
  } > "$PKG/lib/pkgconfig/usbsiddrv.pc"
fi

for H in $HEADERS; do
  cp "$ROOT/src/$H" "$PKG/include/$H"
done
for F in LICENSE LICENSE-EXCEPTION README.md; do
  if [ -f "$ROOT/$F" ]; then cp "$ROOT/$F" "$PKG/$F"; fi
done
echo "$VERSION" > "$PKG/VERSION"

# Archive: tar.gz keeps symlinks, zip on Windows
if [ "$OS" = windows ]; then
  ARCHIVE="$NAME.zip"
  rm -f "$OUT_DIR/$ARCHIVE"
  if command -v zip >/dev/null 2>&1; then
    (cd "$WORK" && zip -qr "$OUT_DIR/$ARCHIVE" "$NAME")
  else
    (cd "$WORK" && bsdtar -a -cf "$OUT_DIR/$ARCHIVE" "$NAME")
  fi
else
  ARCHIVE="$NAME.tar.gz"
  (cd "$WORK" && tar -czf "$OUT_DIR/$ARCHIVE" "$NAME")
fi

(cd "$OUT_DIR" && sha256 "$ARCHIVE" > SHA256SUMS)
echo "Staged in $OUT_DIR:"
(cd "$OUT_DIR" && command ls -l "$ARCHIVE" SHA256SUMS)
