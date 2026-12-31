#!/usr/bin/env bash
#
# Prepare an Intel Mac for arm64 builds: build libusb for arm64 and set the
# environment for later workflow steps. Xcode compiles arm64 by itself,
# Homebrew on Intel only has x86_64 libraries.
#
# Usage: test/ci/macos_arm64.sh <out_dir>
#
# Variables, appended to $GITHUB_ENV, printed when it is not set:
#   CMAKE_OSX_ARCHITECTURES  arm64, read by CMake at first configure
#   PKG_CONFIG_LIBDIR        pkg-config directory of arm64 libusb only
#   BUILD_ARCH               arm64, read by build.sh and build_shared.sh
#
# Binaries load libusb from its Homebrew path on Apple Silicon, same as a
# native build. They do not run on Intel: skip test runs.

set -euo pipefail

VERSION=1.0.30
SHA256=fea36f34f9156400209595e300840767ab1a385ede1dc7ee893015aea9c6dbaf
PREFIX=/opt/homebrew/opt/libusb

OUT_DIR="${1:-}"
if [ -z "$OUT_DIR" ]; then
  echo "usage: $0 <out_dir>" >&2
  exit 2
fi
if [ "$(uname -s)" != Darwin ]; then
  echo "ERROR: macOS only" >&2
  exit 1
fi
mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"

TARBALL="$OUT_DIR/libusb-$VERSION.tar.bz2"
curl -fsSL --retry 5 --retry-delay 10 -o "$TARBALL" \
  "https://github.com/libusb/libusb/releases/download/v$VERSION/libusb-$VERSION.tar.bz2"
echo "$SHA256  $TARBALL" | shasum -a 256 -c -
tar -xjf "$TARBALL" -C "$OUT_DIR"

mkdir -p "$OUT_DIR/build"
cd "$OUT_DIR/build"
"$OUT_DIR/libusb-$VERSION/configure" --quiet --host=aarch64-apple-darwin \
  --prefix="$PREFIX" --disable-static CC="clang -arch arm64" CXX="clang++ -arch arm64"
make -s -j "$(getconf _NPROCESSORS_ONLN)"
make -s install DESTDIR="$OUT_DIR/root"

# Point pkg-config at staged files, the install name keeps PREFIX
STAGE="$OUT_DIR/root$PREFIX"
sed -i '' "s|^prefix=.*|prefix=$STAGE|" "$STAGE/lib/pkgconfig/libusb-1.0.pc"
lipo "$STAGE/lib/libusb-1.0.dylib" -verify_arch arm64
# License text in the prefix root, same place as Homebrew
cp "$OUT_DIR/libusb-$VERSION/COPYING" "$STAGE/COPYING"

cat >> "${GITHUB_ENV:-/dev/stdout}" <<VARS
CMAKE_OSX_ARCHITECTURES=arm64
PKG_CONFIG_LIBDIR=$STAGE/lib/pkgconfig
BUILD_ARCH=arm64
VARS
echo "arm64 libusb $VERSION in $STAGE"
