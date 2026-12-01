#!/usr/bin/env bash
set -euo pipefail
set -x
mode=${1:?usage: run_host.sh MODE BUILD_DIR PRISTINE_NATIVE_DIR}
build=${2:?missing build directory}
reference=$(cd "${3:?missing pristine native directory}" && pwd)
root=$(cd "$(dirname "$0")/../.." && pwd)
src="$root/app/src/main/cpp"
test="$root/tools/wp1_dsp"
cxx=${CXX:-g++}
mkdir -p "$build"
flags=(-std=c++17 -O3 -g -pthread -Wall -Wextra -Werror -pedantic -fno-omit-frame-pointer)
sources=("$src/pool/iq_pool.cpp" "$src/consumers/am_consumer.cpp" "$src/consumers/vfo_consumer.cpp" "$src/consumers/spectrum_consumer.cpp" "$test/test.cpp")
case "$mode" in
    plain|paced|paced-rsp|retune|depth) ;;
    asan) flags+=(-O2 -fno-pie -no-pie -fsanitize=address,undefined -fno-sanitize-recover=all) ;;
    tsan) flags+=(-O2 -fno-pie -no-pie -fsanitize=thread) ;;
    allocations)
        flags+=(-DWP1_ALLOCATIONS -fno-builtin-malloc -fno-builtin-free)
        sources+=("$test/allocations.cpp")
        ;;
    *) exit 2 ;;
esac
"$cxx" --version
sha256sum "$reference/am.h" "$reference/wfm.h"
"$cxx" "${flags[@]}" -I"$reference" "${sources[@]}" -o "$build/$mode"
if [[ "${WP1_BUILD_ONLY:-0}" == 1 ]]; then exit; fi
case "$mode" in
    allocations) "$build/$mode" --allocations ;;
    paced|paced-rsp|retune|depth) "$build/$mode" "--$mode" ;;
    *) "$build/$mode" ;;
esac
