// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../common/speech_unit.h"
#include <array>
#include <cstddef>
#include <vector>

namespace zare {
// Local routing envelope. Only kind and unit belong to the codec contract.
struct DmrSpeechEvent {
    speech::EventKind kind=speech::EventKind::ResetAll;
    speech::Unit unit{};
    uint64_t revision=0, inputSample=0, pcmIndex=0, activityId=0;
    int slot=0;
    bool protectedVoice=false, keyApplied=false;
    // Exact per-unit call identity for the local playback gate. Never serialized to Binder.
    uint64_t codecCall=0;
    uint32_t source=0, target=0;
    int color=-1, inputKind=0, algorithm=-1, keyId=-1;
    bool group=false, slotKnown=true, noAlgorithmHeader=false;
};

// Nonblocking, bounded single-worker journal. Overflow retires every old
// session before starting another; provider latency cannot stall decoding.
class DmrSpeechQueue {
public:
    static constexpr size_t Capacity=64;
    ~DmrSpeechQueue();
    void enable(bool value);
    void reset();
    void end(int slot);
    void observe(int slot,uint64_t activityId);
    void offer(int slot,DmrSpeechEvent event);
    std::vector<DmrSpeechEvent> drain();
    uint64_t revision() const {return generation;}
    uint64_t dropped() const {return drops;}
private:
    struct Session {
        uint64_t token=0, ordinal=0, activity=0;
        bool protectedVoice=false, keyApplied=false;
    };
    std::array<Session,2> sessions{};
    std::array<DmrSpeechEvent,Capacity> events{};
    size_t length=0;
    uint64_t generation=0, drops=0;
    bool enabled=false, subscribed=false;
    void clear();
    void overflow();
    void append(DmrSpeechEvent event);
};
}
