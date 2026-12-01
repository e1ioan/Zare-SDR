#!/bin/sh
set -eu
dest=$1
shift
"${CXX:-c++}" -O2 -std=c++17 -pthread -ffp-contract=off -I. "$@" tools/rate_matrix/pool_modes.cpp app/src/main/cpp/pool/iq_pool.cpp app/src/main/cpp/consumers/vfo_consumer.cpp app/src/main/cpp/consumers/am_consumer.cpp app/src/main/cpp/consumers/spectrum_consumer.cpp -o "$dest"
"$dest"
