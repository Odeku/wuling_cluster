#!/usr/bin/env bash
# Compare cached strips with a fresh libjpeg-turbo encode after every frame.
set -euo pipefail
cd "$(dirname "$0")/.."
base="$PWD/build/jpeg-comparison"
src="$base/libjpeg-turbo-3.1.3"
if [[ ! -f "$src/CMakeLists.txt" ]]; then
    echo "Run tools/prepare-jpeg.sh first." >&2
    exit 1
fi
obj="$base/host"
cmake -S "$src" -B "$obj" -DENABLE_SHARED=OFF -DWITH_TOOLS=OFF \
    -DWITH_TESTS=OFF -DCMAKE_BUILD_TYPE=Release
cmake --build "$obj" --target turbojpeg-static --parallel 4
cpp=core-renderer/src/main/cpp
"${CXX:-c++}" -std=c++17 -O2 -Wall -Wextra -Werror -I"$cpp" -I"$base" \
    "$cpp/restart_encoder.cpp" core-renderer/src/test/cpp/restart_encoder_test.cpp \
    "$obj/libturbojpeg.a" -o "$obj/test-restart"
"$obj/test-restart"
