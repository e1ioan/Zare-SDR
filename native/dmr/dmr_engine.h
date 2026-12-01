// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <array>
#include <cstdint>
#include <deque>
#include <memory>
#include <vector>
#include "dsd_decoder.h"
#include "dmr_privacy.h"
#include "dmr_calls.h"
#include "dmr_signalling.h"
#include "dmr_data.h"
#include "dmr_speech.h"
#ifndef ZARE_DMR_BUILTIN_CODEC
#define ZARE_DMR_BUILTIN_CODEC 1
#endif
#if ZARE_DMR_BUILTIN_CODEC
#include "codec/dmr_codec.h"
#endif
namespace zare {
struct DmrAudio {
    std::array<unsigned char,9> encoded{};
    std::array<int,9> parameters{};
    std::array<int16_t,160> pcm{}; // owned 20ms at 8 kHz mono
    uint64_t inputSample=0, pcmIndex=0, call=0, revision=0;
    uint32_t source=0, target=0;
    int slot=0, color=-1, corrections=0, inputKind=0;
    bool slotKnown=true;
    uint64_t inputGeneration=0;
    bool concealed=false, group=false, privacyOverride=false;
    int privacy=0;
    bool noAlgorithmHeader=false, decrypted=false;int keyId=-1,algorithm=-1;uint64_t activityId=0;
};
struct DmrStats {
    uint64_t samples=0, frames=0, suppressed=0, concealed=0;
    uint64_t audioDrops=0, resets=0, crcFailures=0, signalingFailures=0;
    uint64_t emitted=0, callStarts=0;
    uint64_t privacyHeaders=0,privacyFailures=0,decrypted=0,cryptoWithheld=0;
    uint64_t admitted=0; // eligible clear units, independent of codec/provider
};
// Single-worker ownership. This adapter accepts ORIGINAL flat discriminator
// PCM at exactly 48kHz. It never acquires input, resamples playback or opens audio.
class DmrEngine {
public:
    static constexpr size_t MaxInput=16384, MaxAudio=48;
    DmrEngine();
    ~DmrEngine();
    void setKey(const uint8_t* key,size_t size,int algorithm,int id);
    void setAesKey(const uint8_t* key,int id); // nullptr removes; 32 bytes otherwise
    void setIgnorePrivacyMute(bool value) { ignorePrivacyMute=value; reset(next); }
    void reset(uint64_t first=0);
    void push(const int16_t* pcm, size_t count, uint64_t first);
    // Idempotent terminal EOF: accepted audio remains drainable, provisional
    // fragments are discarded. Explicit reset is required before another input.
    void finish();
    bool finished() const { return ended; }
    std::vector<DmrAudio> drain();
    void enableSpeechUnits(bool value) {speechQueue.enable(value);}
    std::vector<DmrSpeechEvent> drainSpeech() {return speechQueue.drain();}
    uint64_t speechRevision() const {return speechQueue.revision();}
    uint64_t speechDrops() const {return speechQueue.dropped();}
    void enableCallEvents() {calls.enabled=true;}
    std::vector<DmrCallEvent> drainEvents() {return calls.drain();}
    std::vector<DmrDataEvent> drainData() {return data.drain();}
    void showUnverified(bool value) {data.showUnverified(value);}
    std::vector<DmrDataEvent> drainUnverified() {return data.drainUnverified();}
    const DmrDataStats& dataStats() const {return data.stats();}
    std::array<int,4> keyStatus(int s) const; // algorithm, manufacturer, key ID, state
    DSDcc::DSDDMR::SlotInfo slotInfo(int slot) const;
    const DmrSignalling& signalling() const { return signals; }
    const DmrStats& stats() const { return counters; }
    const DSDcc::DSDDMR& protocol() const { return decoder->getDMRDecoder(); }
    uint64_t inputRevision() const { return inputGeneration; }
    uint64_t revision() const { return epoch; }
private:
    struct Compressed { std::array<unsigned char,9> bytes{};uint64_t sample=0, pcm=0; int ordinal=-1; };
    struct Slot {
        unsigned int superframe=0;
        uint64_t call=0, pcm=0, callStart=0, voiceValidatedAt=0, lastReady=0;
        unsigned voiceGeneration=0;
        bool contextContinuous=false;
        uint32_t source=0,target=0;
        int color=-1;
        bool identity=false, group=false;
        std::deque<Compressed> pending;
    };
    struct Crypto {
        DmrPrivacyHeader header;
        DmrVoiceStream stream;
        uint64_t headerAt=0,superframeAt=0;
        unsigned superframe=0;
        uint32_t source=0;bool bound=false;
        bool started=false,usable=false,lost=false;
    };
    // A recognized PI slot type, including one with a bad CRC, rules out
    // treating the following voice as headerless. Keep this evidence separate
    // from cipher state, which data boundaries can discard mid-call.
    struct PiEvidence {
        bool seen=false, voice=false;
        uint64_t last=0;
    };
    std::array<PiEvidence,2> piEvidence{};
    bool headerless(int s, const DSDcc::DSDDMR::SlotInfo& info) const;
    std::array<Crypto,2> crypto{};
    std::array<uint8_t,32> aesKey{};
    int aesKeyId=-1,aesAlgorithm=-1;
    DmrSignalling signals;
    unsigned cachGeneration=0, dataGeneration=0;
    void consumeData(uint64_t sample);
    void cryptoSuperframe(int s,uint64_t sample,const DSDcc::DSDDMR::SlotInfo& info);
    bool canDecrypt(int s,const DSDcc::DSDDMR::SlotInfo& info) const;
    std::unique_ptr<DSDcc::DSDDecoder> decoder;
    std::array<Slot,2> slots{};
#if ZARE_DMR_BUILTIN_CODEC
    std::array<DmrCodec,2> codecs{};
#endif
    DmrSpeechQueue speechQueue;
    std::deque<DmrAudio> output;
    DmrStats counters{};
    DmrCalls calls;
    DmrDataDecoder data;
    uint64_t next=0, epoch=0, nextCall=0, inputGeneration=0;
    int inputSignature=0;
    bool ended=false, ignorePrivacyMute=false;
    void consume(int slot,uint64_t sample);
    void admit(int slot,const Compressed& frame,const DSDcc::DSDDMR::SlotInfo& info);
    void invalidate(int slot);
};
}
