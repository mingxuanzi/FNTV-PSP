#!/usr/bin/env bash
# Linux x86-64 / WSL, Android NDK r28c, bash, make, curl, xz, perl and a host C compiler.
set -euo pipefail
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Linux NDK root}"
project=$(cd "$(dirname "$0")/../.." && pwd)
export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
command -v aarch64-linux-android35-clang >/dev/null
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
archive=ffmpeg-8.1.4.tar.xz
if [[ -n "${FFMPEG_ARCHIVE:-}" ]]; then
    cp "$FFMPEG_ARCHIVE" "$archive"
else
    curl --fail --location --retry 2 -o "$archive" "https://ffmpeg.org/releases/$archive"
fi
echo "8155bdaf6640bfcec206d543a152832d1737a225eb64edf7d9e4f912f0f04bac  $archive" | sha256sum --check
tar xf "$archive"
cd ffmpeg-8.1.4
./configure --arch=aarch64 --target-os=android --enable-cross-compile \
    --cc=aarch64-linux-android35-clang --cxx=aarch64-linux-android35-clang++ \
    --ar=llvm-ar --nm=llvm-nm --ranlib=llvm-ranlib --strip=llvm-strip --enable-pic \
    --disable-autodetect --disable-everything --disable-programs --disable-doc \
    --disable-avdevice --disable-avformat --disable-swresample --disable-swscale \
    --disable-avfilter --disable-network --disable-debug --disable-symver \
    --enable-decoder=vp9 --enable-pthreads --extra-cflags="-O3 -march=armv8-a -ffunction-sections -fdata-sections"
make -j"${JOBS:-8}" libavcodec/libavcodec.a libavutil/libavutil.a
# Hide all libav* symbols to prevent collisions with the audio decoder.
out="$project/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$out"
aarch64-linux-android35-clang -O3 -shared -fPIC -I. "$project/tools/vp9/vp9_jni.c" \
    libavcodec/libavcodec.a libavutil/libavutil.a -lm \
    -Wl,--exclude-libs,ALL,--gc-sections,-z,defs,-z,max-page-size=16384,-soname,libfntv_vp9.so \
    -s -o "$out/libfntv_vp9.so"
sha256sum "$out/libfntv_vp9.so"
