#!/usr/bin/env bash
set -euo pipefail
set -x
mode=${1:?usage: run_host.sh MODE BUILD_DIR PRISTINE_NATIVE_DIR}
build=${2:?missing build directory}
reference=$(cd "${3:?missing pristine native directory}" && pwd)
root=$(cd "$(dirname "$0")/../.." && pwd)
src="$root/app/src/main/cpp"
mkdir -p "$build"
flags=(-std=c++17 -O3 -g -pthread -Wall -Wextra -Werror -pedantic -fno-omit-frame-pointer)
sources=("$src/pool/iq_pool.cpp" "$src/consumers/vfo_consumer.cpp"
    "$src/consumers/spectrum_consumer.cpp" "$root/tools/wp3_dsp/test.cpp")
case "$mode" in
    plain) ;;
    asan) flags+=(-O2 -fno-pie -no-pie -fsanitize=address,undefined -fno-sanitize-recover=all) ;;
    tsan) flags+=(-O2 -fno-pie -no-pie -fsanitize=thread) ;;
    allocations)
        flags+=(-DWP3_ALLOCATIONS -fno-builtin-malloc -fno-builtin-free)
        sources+=("$root/tools/wp1_dsp/allocations.cpp")
        ;;
    *) exit 2 ;;
esac
"${CXX:-g++}" --version
sha256sum "$reference"/{am,am_coarse,nfm,wfm,fm_receiver}.h
"${CXX:-g++}" "${flags[@]}" -I"$reference" "${sources[@]}" -o "$build/$mode"
"$build/$mode"
