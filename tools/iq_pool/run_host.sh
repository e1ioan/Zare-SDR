#!/usr/bin/env bash
set -euo pipefail
set -x

mode=${1:?usage: run_host.sh MODE BUILD_DIR [COUNT [SEED]]}
build=${2:?missing build directory}
count=${3:-10000000}
seed=${4:-0x243f6a8885a308d3}
mkdir -p "$build"
build=$(cd "$build" && pwd)
root=$(cd "$(dirname "$0")/../.." && pwd)
host="$root/tools/iq_pool"
pool="$root/app/src/main/cpp/pool"
cxx=${CXX:-g++}
flags=(-std=c++17 -O2 -g -pthread -Wall -Wextra -Werror -pedantic -fno-omit-frame-pointer)
"$cxx" --version
case "$mode" in
    asan) flags+=(-fno-pie -no-pie -fsanitize=address,undefined -fno-sanitize-recover=all) ;;
    tsan|registration-tsan) flags+=(-fno-pie -no-pie -fsanitize=thread) ;;
    plain|timing) ;;
    allocations)
        "$cxx" "${flags[@]}" -fno-builtin-malloc -fno-builtin-free -I"$pool" \
            "$pool/iq_pool.cpp" "$host/allocations.cpp" -o "$build/allocations"
        "$build/allocations"
        exit
        ;;
    *) exit 2 ;;
esac
if [[ "$mode" == registration-tsan ]]; then
    "$cxx" "${flags[@]}" -DSDR_IQ_POOL_TESTING -I"$pool" "$pool/iq_pool.cpp" "$host/registration.cpp" -o "$build/registration"
    ldd "$build/registration"
    "$build/registration"
    exit
fi
"$cxx" "${flags[@]}" -DSDR_IQ_POOL_TESTING -I"$pool" "$pool/iq_pool.cpp" \
    "$host/main.cpp" "$host/deterministic.cpp" "$host/stress.cpp" -o "$build/$mode"
ldd "$build/$mode"
if [[ "$mode" == timing ]]; then
    "$build/$mode" --wake-timing
else
    "$build/$mode" "$count" "$seed"
fi
