#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cpp="$root/app/src/main/cpp"
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
flags=(-std=c++17 -O2 -g -pthread -Wall -Wextra -Werror -ffp-contract=off)
if [[ ${1:-plain} == asan ]]; then
    flags+=(-fno-pie -no-pie -fsanitize=address,undefined -fno-sanitize-recover=all)
fi
${CXX:-g++} "${flags[@]}" -I"$cpp" -I"$cpp/pool" -I"$root/tools/iq_pool" \
 "$cpp/pool/iq_pool.cpp" "$cpp/consumers/ais_pool_consumer.cpp" \
 "$root/tools/ais/recovery_formats_test.cpp" -o "$build/recovery"
"$build/recovery" "$root/core/src/test/resources/decoders/ais/recovery/weak-offset.cu8" \
 "$root/core/src/test/resources/decoders/ais/recovery/expected.tsv"
