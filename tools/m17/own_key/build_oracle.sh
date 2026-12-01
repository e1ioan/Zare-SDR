#!/usr/bin/env bash
set -euo pipefail
dsd=$(cd "${1:?DSD-neo checkout}" && pwd)
test "$(git -C "$dsd" rev-parse HEAD)" = add257aac9f9834cea6e80325df5e6e7dfc7dd8c
cc -shared -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections -Wl,--gc-sections -O2 \
  -I"$dsd/include" -I"$dsd/src/protocol/m17" "$dsd/src/protocol/m17/m17_algorithms.c" \
  "$dsd/src/crypto/crypt-aes.c" "$(dirname "$0")/dsd_oracle.c" -o "${2:?output .so}"
