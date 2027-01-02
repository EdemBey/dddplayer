#!/bin/bash
# Builds app/libs/lib-discmenu-release.aar (libbluray, FreeType and disc_menu.c) and the archives with the Java
# runtime for BD-J menus. Linux only. See docs/en/native-libs.md.
#
#   NDK=<android-ndk-r28c> JDK=<JDK 17 with ant in PATH> discmenu/build.sh <work dir> [<abi>=<folder with jre> ...]
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
WORK=$(mkdir -p "$1" && cd "$1" && pwd); shift
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
BLURAY=1.5.2
FREETYPE=2.13.3
export JAVA_HOME=$JDK PATH=$JDK/bin:$PATH
declare -A TRIPLE=([x86_64]=x86_64-linux-android23 [armeabi-v7a]=armv7a-linux-androideabi23 [arm64-v8a]=aarch64-linux-android23)
declare -A FAMILY=([x86_64]=x86_64 [armeabi-v7a]=arm [arm64-v8a]=aarch64)

cd "$WORK"
[ -d libbluray ] || {
    git clone -q --depth 1 --branch $BLURAY --recurse-submodules https://code.videolan.org/videolan/libbluray.git
    # A quarter of a gigabyte taken at once is too much for a TV box; the limit stays
    sed -i 's/-Xms256M/-Xms32M/' libbluray/src/libbluray/bdj/bdj.c
}
[ -d freetype-$FREETYPE ] || curl -fsL https://download.savannah.gnu.org/releases/freetype/freetype-$FREETYPE.tar.xz | tar xJ

meson_install() { # source, build dir, options...
    local source=$1 build=$2; shift 2
    rm -rf "$build"
    meson setup --buildtype=release --libdir lib --default-library static "$@" "$build" "$source" > "$build.log" 2>&1 &&
        ninja -C "$build" install >> "$build.log" 2>&1 || { tail -30 "$build.log"; return 1; }
}

# The Java part is the same for every ABI
[ -f jars/libbluray-j2se-$BLURAY.jar ] || {
    meson_install libbluray build-jars --prefix "$WORK/out-jars" -Denable_tools=false -Dfontconfig=disabled -Dfreetype=disabled \
        -Dlibxml2=disabled -Dbdj_jar=enabled -Djdk_home="$JDK"
    mkdir -p jars && cp out-jars/share/java/*.jar jars/
}

for abi in "${!TRIPLE[@]}"; do
    out=$WORK/out-$abi
    cat > "$abi.txt" <<X
[binaries]
c='$BIN/${TRIPLE[$abi]}-clang'
ar='$BIN/llvm-ar'
strip='$BIN/llvm-strip'
pkg-config='/usr/bin/pkg-config'
[host_machine]
system='android'
cpu_family='${FAMILY[$abi]}'
cpu='${FAMILY[$abi]}'
endian='little'
[built-in options]
c_args=['-O2','-fPIC']
X
    [ -f "$out/lib/libfreetype.a" ] || meson_install freetype-$FREETYPE build-ft-$abi --prefix "$out" --cross-file "$abi.txt" \
        -Dpng=disabled -Dbzip2=disabled -Dharfbuzz=disabled -Dbrotli=disabled -Dzlib=internal
    [ -f "$out/lib/libbluray.a" ] || PKG_CONFIG_LIBDIR=$out/lib/pkgconfig meson_install libbluray build-bd-$abi --prefix "$out" \
        --cross-file "$abi.txt" -Denable_tools=false -Dfontconfig=disabled -Dfreetype=enabled -Dlibxml2=disabled -Dbdj_jar=disabled -Djdk_home="$JDK"
    mkdir -p "aar/jni/$abi"
    "$BIN/${TRIPLE[$abi]}-clang" -shared -fPIC -O2 -Wall -Wno-unused-parameter -s -o "aar/jni/$abi/libdiscmenu.so" "$HERE/disc_menu.c" \
        -I"$out/include" "$out/lib/libbluray.a" "$out/lib/libfreetype.a" \
        -Wl,--exclude-libs,ALL -Wl,--no-undefined -Wl,-z,max-page-size=16384 -ljnigraphics -llog -ldl -lm
done

echo '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="top.rootu.dddplayer.discmenu"><uses-sdk android:minSdkVersion="23"/></manifest>' > aar/AndroidManifest.xml
(cd aar && : > R.txt && rm -rf empty && mkdir empty && "$JDK/bin/jar" --create --file classes.jar --no-manifest -C empty . && rm -r empty)
rm -f "$HERE/../app/libs/lib-discmenu-release.aar"
(cd aar && "$JDK/bin/jar" --create --file "$HERE/../app/libs/lib-discmenu-release.aar" --no-manifest AndroidManifest.xml R.txt classes.jar jni)

# <abi>=<folder with jre>: OpenJDK 17+ for Android
for runtime in "$@"; do
    abi=${runtime%%=*}
    rm -rf "java-$abi" && mkdir "java-$abi" && cp -rL "${runtime#*=}/jre" "java-$abi/jre"
    jre=java-$abi/jre
    rm -rf "$jre"/{bin,include,jmods,man,demo} "$jre"/lib/{jfr*,jspawnhelper,jexec,src.zip,ct.sym,*jdwp*,*dt_socket*,*instrument*,*management*,*pkcs11*,*j2gss*,*jaas*,*sctp*}
    # AWT loads this library when it is not headless, and there is no X11: only the symbols it looks for
    [ -f "$jre/lib/libawt_xawt.so" ] || "$BIN/${TRIPLE[$abi]}-clang" -shared -fPIC -O2 -o "$jre/lib/libawt_xawt.so" "$HERE/awt_stub.c" \
        -Wl,--no-as-needed "$jre/lib/libawt_headless.so" -Wl,-soname,libawt_xawt.so
    find "$jre" -name '*.so' -exec "$BIN/llvm-strip" --strip-unneeded {} +
    cp jars/*.jar "java-$abi/"
    rm -f "$WORK/disc-java-$abi.zip"
    (cd "java-$abi" && "$JDK/bin/jar" --create --file "$WORK/disc-java-$abi.zip" --no-manifest *)
    sha256sum "$WORK/disc-java-$abi.zip"
done
