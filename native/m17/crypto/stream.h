// SPDX-License-Identifier: LGPL-2.1-or-later
#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif
// profile 1..3: scrambler; 4..6: AES. Output is modified only on success.
int m17_open_payload(int profile, const uint8_t *key, size_t length,
                     const uint8_t meta[14], uint16_t wire_fn,
                     uint8_t payload[16]);
#ifdef __cplusplus
}
#endif
