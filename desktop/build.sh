#!/usr/bin/env bash
set -euo pipefail
export CMAKE_TOOLCHAIN_FILE="$PWD/pic.cmake"
export ARCH=${1:-$(uname -m)}
flags=()
if [[ $(uname) == Darwin ]]; then
  export MACOSX_DEPLOYMENT_TARGET=13.0
  flags+=("-DCMAKE_OSX_ARCHITECTURES=$ARCH")
fi
bash ../tailrtc/scripts/build_mbedtls_min.sh
cmake -S . -B build -DCMAKE_BUILD_TYPE=MinSizeRel "${flags[@]}"
cmake --build build --parallel 3
