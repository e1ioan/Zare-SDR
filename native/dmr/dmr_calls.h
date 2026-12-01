// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "dmr_privacy.h"
#include "dmr.h"
#include <deque>
#include <vector>
namespace zare {
// Values are part of Voice API 7. Observation clocks, never PTT/audio clocks.
enum class DmrCallKind { Start, Update, End };
enum class DmrCallReason { ValidatedVoice, Terminator, Timeout, Replaced, InputChanged, EndOfInput, Reset };
struct DmrCallEvent {
    DmrCallKind kind{}; DmrCallReason reason{};
    uint64_t id=0,sample=0;
    int slot=0,privacy=-1,inputKind=0,keyId=-1,algorithm=-1;
    uint32_t source=0,target=0; int color=-1;
    bool group=false,slotKnown=true,decrypted=false,noAlgorithmHeader=false;
};
class DmrCalls {
public:
    static constexpr size_t Capacity=64;
    bool enabled=false; // opt-in: legacy consumers need not drain events
    void observe(int s,uint64_t sample,const DSDcc::DSDDMR::SlotInfo& info,bool decrypted,int keyId,int algorithm=0x25,bool noAlgorithmHeader=false);
    void tick(uint64_t sample);
    void end(int s,uint64_t sample,DmrCallReason reason);
    void endAll(uint64_t sample,DmrCallReason reason);
    void terminator(int s,uint64_t sample,int color,int inputKind,const std::array<uint8_t,12>& payload);
    std::vector<DmrCallEvent> drain();
    uint64_t id(int s) const {return active[s]?calls[s].id:0;}
private:
    std::array<DmrCallEvent,2> calls{};
    std::array<bool,2> active{};
    std::array<uint64_t,2> last{};
    std::deque<DmrCallEvent> events;
    uint64_t serial=0;
    void emit(DmrCallEvent e);
};
// Strict RS(12,9) check after BPTC. Never interpret slot type alone as call end.
bool dmrFullLc(const std::array<uint8_t,12>& payload,int type,bool allowHeaderlessPrivate=false);
bool dmrTerminator(const std::array<uint8_t,12>& payload);
}
