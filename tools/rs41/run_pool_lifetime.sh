#!/usr/bin/env bash
set -euo pipefail
set -x
root=$(cd "$(dirname "$0")/../.." && pwd)
cpp="$root/app/src/main/cpp"
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
cxx=${CXX:-g++}
flags=(-std=c++17 -O2 -g -pthread -Wall -Wextra -Werror -ffp-contract=off -fno-omit-frame-pointer)
test="$root/tools/rs41/rs41_pool_lifetime_test.cpp"
case "${1:-plain}" in
    plain) ;;
    asan) flags+=(-fno-pie -no-pie -fsanitize=address,undefined -fno-sanitize-recover=all) ;;
    tsan) flags+=(-fno-pie -no-pie -fsanitize=thread) ;;
    allocations)
        flags+=(-DSDR_RS41_ALLOCATIONS -fno-builtin-malloc -fno-builtin-free)
        test="$root/tools/iq_pool/allocations.cpp"
        ;;
    *) exit 2 ;;
esac
"$cxx" --version
"$cxx" "${flags[@]}" -I"$cpp" -I"$cpp/pool" -I"$root/tools/iq_pool" \
    "$cpp/pool/iq_pool.cpp" "$cpp/consumers/rs41_pool_consumer.cpp" "$test" -o "$build/rs41"
"$build/rs41"
