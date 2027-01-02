#!/bin/bash
# Builds app/libs/lib-discmenu-release.aar (libbluray, FreeType and disc_menu.c) and the archives with the Java
# runtime for BD-J menus. Linux only. See docs/en/native-libs.md.
#
#   NDK=<android-ndk-r28c> JDK=<JDK 17 with ant in PATH> discmenu/build.sh <work dir> [<abi>=<folder with jre>,<JDK of the same version> ...]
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
    git -C libbluray apply "$HERE/libbluray.patch"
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
    "$BIN/${TRIPLE[$abi]}-clang" -pie -fPIE -O2 -Wall -s -o "aar/jni/$abi/libdiscjava.so" "$HERE/java_snapshot.c" \
        -Wl,-z,max-page-size=16384 -llog -ldl
done

echo '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="top.rootu.dddplayer.discmenu"><uses-sdk android:minSdkVersion="23"/></manifest>' > aar/AndroidManifest.xml
(cd aar && : > R.txt && rm -rf empty && mkdir empty && "$JDK/bin/jar" --create --file classes.jar --no-manifest -C empty . && rm -r empty)
rm -f "$HERE/../app/libs/lib-discmenu-release.aar"
(cd aar && "$JDK/bin/jar" --create --file "$HERE/../app/libs/lib-discmenu-release.aar" --no-manifest AndroidManifest.xml R.txt classes.jar jni)

# Puts the classes of libbluray into the image of Java: with --patch-module it refuses a snapshot of its classes
java_image() { # file "modules", JDK of the same version, arch as in the image
    local file=$1 tools=$2/bin arch=$3 dir=$WORK/image
    rm -rf "$dir" && mkdir -p "$dir/jmods"
    "$tools/jimage" extract --dir "$dir/classes" "$file"
    (cd "$dir/classes/java.base" && "$tools/jar" xf "$WORK/jars/libbluray-j2se-$BLURAY.jar" && rm -rf META-INF)
    (cd "$dir/classes/java.desktop" && "$tools/jar" xf "$WORK/jars/libbluray-awt-j2se-$BLURAY.jar" && rm -rf META-INF)
    # jlink makes them again, and the recorded hashes are not right any more: an attribute with an unknown name is ignored
    rm -f "$dir"/classes/java.base/jdk/internal/module/SystemModules\$*.class
    sed -i 's/ModuleHashes/ModuleHashez/' "$dir/classes/java.base/module-info.class"
    for module in java.base java.datatransfer java.xml java.prefs java.desktop java.logging java.rmi; do
        "$tools/jmod" create --class-path "$dir/classes/$module" --target-platform "linux-$arch" "$dir/jmods/$module.jmod"
    done
    "$tools/jlink" --disable-plugin generate-jli-classes --module-path "$dir/jmods" --add-modules java.desktop,java.prefs,java.rmi --output "$dir/out"
    cp "$dir/out/lib/modules" "$file"
    rm -rf "$dir"
}
declare -A ARCH=([x86_64]=amd64 [armeabi-v7a]=arm [arm64-v8a]=aarch64)

# <abi>=<folder with jre>,<JDK>: OpenJDK 17+ for Android
for runtime in "$@"; do
    abi=${runtime%%=*} tools=${runtime#*,} runtime=${runtime%,*}
    rm -rf "java-$abi" && mkdir "java-$abi" && cp -rL "${runtime#*=}/jre" "java-$abi/jre"
    jre=java-$abi/jre
    rm -rf "$jre"/{bin,include,jmods,man,demo} "$jre"/lib/{jfr*,jspawnhelper,jexec,src.zip,ct.sym,*jdwp*,*dt_socket*,*instrument*,*management*,*pkcs11*,*j2gss*,*jaas*,*sctp*}
    # AWT loads this library when it is not headless, and there is no X11: only the symbols it looks for
    [ -f "$jre/lib/libawt_xawt.so" ] || "$BIN/${TRIPLE[$abi]}-clang" -shared -fPIC -O2 -o "$jre/lib/libawt_xawt.so" "$HERE/awt_stub.c" \
        -Wl,--no-as-needed "$jre/lib/libawt_headless.so" -Wl,-soname,libawt_xawt.so
    find "$jre" -name '*.so' -exec "$BIN/llvm-strip" --strip-unneeded {} +
    java_image "$jre/lib/modules" "$tools" "${ARCH[$abi]}"
    # What a menu loads, the app makes the snapshot from it. Written by -XX:DumpLoadedClassList
    cp "$HERE/classlist" "$jre/lib/classlist"
    # libbluray looks whether they are there
    cp jars/*.jar "java-$abi/"
    rm -f "$WORK/disc-java-$abi.zip"
    (cd "java-$abi" && "$JDK/bin/jar" --create --file "$WORK/disc-java-$abi.zip" --no-manifest *)
    sha256sum "$WORK/disc-java-$abi.zip"
done
