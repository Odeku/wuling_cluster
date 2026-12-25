#!/usr/bin/env bash
# ARM restart encoder and comparison backends. Keep build artifacts out of git.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
ndk="${ANDROID_NDK_HOME:-$sdk/ndk/26.1.10909125}"
tools="$sdk/cmake/3.22.1/bin"
out="$PWD/build/jpeg-comparison"
ver=3.1.3
digest=3a13a5ba767dc8264bc40b185e41368a80d5d5f945944d1dbaa4b2fb0099f4e5
mkdir -p "$out/notices"
cd "$out"
if [[ ! -f turbo.tar.gz ]]; then
    curl -fsSL --retry 2 "https://codeload.github.com/libjpeg-turbo/libjpeg-turbo/tar.gz/refs/tags/$ver" -o turbo.tar.gz.part
    mv turbo.tar.gz.part turbo.tar.gz
fi
printf '%s  turbo.tar.gz\n' "$digest" | sha256sum -c -
tar -xzf turbo.tar.gz
for abi in arm64-v8a armeabi-v7a; do
    "$tools/cmake" -G Ninja -S "libjpeg-turbo-$ver" -B "obj/$abi" \
        -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DCMAKE_MAKE_PROGRAM="$tools/ninja" -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-28 \
        -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DENABLE_SHARED=OFF -DWITH_TOOLS=OFF \
        -DWITH_TESTS=OFF -DCMAKE_BUILD_TYPE=Release -DWITH_SIMD=ON
    "$tools/cmake" --build "obj/$abi" --target turbojpeg-static --parallel 4
    mkdir -p "$abi"
    cp "obj/$abi/libturbojpeg.a" "$abi/"
done
cp "libjpeg-turbo-$ver/src/turbojpeg.h" .
cp "libjpeg-turbo-$ver/LICENSE.md" "libjpeg-turbo-$ver/README.ijg" notices/
echo 'This software is based in part on the work of the Independent JPEG Group.' > notices/NOTICE.txt
printf 'Prepared %s. Build with -PclusterJpeg=restart to require incremental encoding.\n' "$out"
