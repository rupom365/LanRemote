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
if [[ $(uname) == Darwin ]]; then
  c++ -std=c++17 test/verify.cpp -framework Security -framework CoreFoundation -o build/check-signatures
else
  c++ -std=c++17 test/verify.cpp -lcrypto -o build/check-signatures
fi
build/check-signatures
