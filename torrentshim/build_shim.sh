#!/usr/bin/env bash
# Сборка libtorrentshim.so (torrentshim/shim.c) под все ABI в app/src/main/jniLibs/<abi>/.
# Нужен только Android NDK. Запуск: ./torrentshim/build_shim.sh <путь к NDK>
set -euo pipefail

NDK="${1:?usage: build_shim.sh <ndk path>}"
HERE="$(cd "$(dirname "$0")" && pwd)"
JNILIBS="$(dirname "$HERE")/app/src/main/jniLibs"
BIN="$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)"
[ -d "$BIN" ] || { echo "NDK toolchain not found in $NDK" >&2; exit 1; }

for pair in arm64-v8a:aarch64-linux-android23 armeabi-v7a:armv7a-linux-androideabi23 \
    x86_64:x86_64-linux-android23 x86:i686-linux-android23; do
  ABI="${pair%%:*}"
  mkdir -p "$JNILIBS/$ABI"
  # -z global: Android 6 ищет символы сначала в библиотеках с DF_1_GLOBAL, потом в DT_NEEDED
  "$BIN/${pair#*:}-clang" -shared -fPIC -O2 -fvisibility=hidden -Wall -Werror \
    -Wl,-z,global -Wl,-soname,libtorrentshim.so -Wl,--build-id=none \
    -o "$JNILIBS/$ABI/libtorrentshim.so" "$HERE/shim.c"
  "$BIN/llvm-strip" --strip-unneeded "$JNILIBS/$ABI/libtorrentshim.so"
done
