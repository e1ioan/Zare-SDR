// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cstddef>
#include <cstdint>
namespace zare {
// All storage is bounded and worker-owned; never contains a device or UI handle.
void wipe(void* bytes, size_t size);
bool dmrDataPayload(const uint8_t (&air)[196], std::array<uint8_t,12>& payload);
uint16_t dmrDataCrc(const uint8_t* bytes, size_t size);
uint32_t dmrNextMi(uint32_t mi);
std::array<uint8_t,16> dmrAesIv(uint32_t mi);
size_t dmrAesKeyBytes(int algorithm); // AES-only legacy helper
size_t dmrKeyBytes(int algorithm); // 5 ARC4, 16/32 AES, 0 unsupported
// Local key profile outside the 8-bit PI algorithm namespace.
constexpr int MotorolaBasicPrivacy = 0x100;
inline size_t dmrProfileBytes(int profile) {
    return profile == MotorolaBasicPrivacy ? 2 : dmrKeyBytes(profile);
}
void applyMotorolaBasicPrivacy(char (&bits)[49], const uint8_t* key);
uint32_t dmrNextVoiceMi(uint32_t mi,int algorithm);
// Bounded primitive, used with key||MI and drop256 by the DMR profile.
bool arc4Keystream(const uint8_t* key,size_t keySize,size_t drop,uint8_t* out,size_t count);
void aes128Block(const uint8_t* key, uint8_t* block);
void aes256Block(const uint8_t* key, uint8_t* block);
struct DmrPrivacyHeader {
    uint32_t mi=0, target=0;
    int keyId=-1, color=-1, inputKind=-1, algorithm=-1, manufacturer=-1;
    bool valid=false;
};
// CRC-valid PI metadata also marks unsupported profiles protected. Only the
// AES selector accepts FID 0x10/algorithms 0x24 and 0x25; no plaintext authentication claim.
bool dmrPrivacyHeader(const std::array<uint8_t,12>& payload,DmrPrivacyHeader& out);
bool dmrAesHeader(const std::array<uint8_t,12>& payload,DmrPrivacyHeader& out);
class DmrVoiceStream {
public:
    ~DmrVoiceStream() { clear(); }
    void clear();
    void start(uint32_t mi,const uint8_t* key,int algorithm=0x25);
    bool apply(char* ambe49,int ordinal) const;
private:
    std::array<uint8_t,126> stream{}; // 18 * 7 octets, last 7 bits/frame unused
    bool ready=false;
    int algorithm=-1;
};
using DmrAesStream = DmrVoiceStream; // source-compatible AES entry points
}
