#pragma once
#include <array>
#include <atomic>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <stdexcept>

namespace sdr {
// One DSP producer, one real-time audio callback. No allocation/locks in render.
// Ring holds fixed-rate 64 kHz PCM.
// Only playback is adaptively resampled; input clocks are never relabelled.
// Discontinuities (channel snap, hardware retune) are marked at a ring position:
// the renderer fades out over 5 ms before it, the producer fades in after it. If
// no audio follows the mark (retune gap), the renderer goes silent and re-primes
// without counting a starvation event.
class AudioBuffer {
    static constexpr uint64_t capacity=16384;
    static constexpr double inputRate=64000;
    static constexpr double target=inputRate*.064; // 64 ms startup cushion
    static constexpr uint64_t none=~uint64_t(0);
    static constexpr int fadeFrames=int(inputRate)/200; // 5 ms in the declared PCM clock
    std::array<float,capacity> data{};
    std::atomic<uint64_t> read{0},written{0};
    std::atomic<uint64_t> underruns{0},overruns{0};
    // At most one distinct boundary per unread PCM frame, plus the tail.
    // Duplicates at the same tail are coalesced. Never replace an older mark.
    static constexpr uint64_t markerCapacity=capacity+2;
    std::array<uint64_t,markerCapacity> boundaries{};
    std::atomic<uint64_t> markerRead{0},markerWritten{0};
    uint64_t lastMarked=none; // producer only
    uint64_t firstBoundary(uint64_t visiblePcm) const {
        const auto r=markerRead.load(std::memory_order_relaxed);
        if(r==markerWritten.load(std::memory_order_acquire)) return none;
        const auto mark=boundaries[r%markerCapacity];
        return mark<=visiblePcm ? mark : none;
    }
    void popBoundary() {
        markerRead.store(markerRead.load(std::memory_order_relaxed)+1,std::memory_order_release);
    }
    std::atomic<uint64_t> discontinuities{0},silentGaps{0};
    std::atomic<uint64_t> flushRequest{0},flushPosition{0};
    uint64_t flushHandled=0; // callback only
    int fadeIn=0; // producer only
    std::atomic<int> correctionPpm{0};
    double fraction=0, filteredFill=target, integral=0, correction=0;
    float ramp=0;
    bool primed=false;
public:
    std::atomic<float> gain{0.35f};
    uint64_t queued()const { auto r=read.load(std::memory_order_acquire);auto w=written.load(std::memory_order_acquire);return w-r; }
    uint64_t underflowEvents()const{return underruns.load();}
    uint64_t overflowFrames()const{return overruns.load();}
    int ppm()const{return correctionPpm.load();}
    uint64_t discontinuityEvents()const{return discontinuities.load();}
    uint64_t silentGapEvents()const{return silentGaps.load();}
    uint64_t handledDiscontinuities()const{return markerRead.load();}
    // Owner only, after the old stream is closed and its callback has stopped.
    // Discard stale playback; source/DSP/recording clocks are deliberately untouched.
    void resetOutput() {
        read.store(0); written.store(0); markerRead.store(0); markerWritten.store(0);
        lastMarked=none; flushRequest.store(0);flushPosition.store(0);flushHandled=0; fadeIn=fadeFrames; fraction=0; filteredFill=target;
        integral=correction=0; correctionPpm.store(0); ramp=0; primed=false;
    }
    // Producer marks the old tail. The callback alone moves its read pointer;
    // new-provider PCM written after this tail survives the flush.
    void requestFlush() {
        flushPosition.store(written.load(std::memory_order_acquire),std::memory_order_relaxed);
        flushRequest.fetch_add(1,std::memory_order_release);fadeIn=fadeFrames;lastMarked=none;
    }
    /** Producer: audio already queued ends here; following audio fades in. */
    void markDiscontinuity() {
        fadeIn=fadeFrames;
        const auto position=written.load(std::memory_order_relaxed);
        if(position==lastMarked) return; // e.g. hardware reset + following NCO snap
        const auto w=markerWritten.load(std::memory_order_relaxed);
        if(w-markerRead.load(std::memory_order_acquire)>=markerCapacity)
            throw std::runtime_error("Audio discontinuity queue full");
        boundaries[w%markerCapacity]=position;
        markerWritten.store(w+1,std::memory_order_release);
        lastMarked=position;
        discontinuities.fetch_add(1,std::memory_order_relaxed);
    }
    void push(const float* values,size_t count) {
        auto w=written.load(std::memory_order_relaxed);
        const auto available=capacity-(w-read.load(std::memory_order_acquire));
        const auto accepted=std::min<uint64_t>(count,available);
        for(uint64_t i=0;i<accepted;++i) {
            float v=values[i];
            if(fadeIn>0) { v*=float(fadeFrames-fadeIn)/fadeFrames;--fadeIn; }
            data[(w+i)%capacity]=v;
        }
        written.store(w+accepted,std::memory_order_release);
        overruns.fetch_add(count-accepted,std::memory_order_relaxed);
    }
    void render(float* out,int frames,int outputRate) {
        const auto flush=flushRequest.load(std::memory_order_acquire);
        auto r=read.load(std::memory_order_relaxed);
        // Read PCM first, then marks: every boundary preceding visible PCM was
        // published before that PCM. A newer mark beyond w waits for next render.
        const auto w=written.load(std::memory_order_acquire);
        if(flush!=flushHandled) {
            r=std::min(w,flushPosition.load(std::memory_order_relaxed));
            fraction=0;filteredFill=target;integral=correction=0;ramp=0;primed=false;
            correctionPpm.store(0);flushHandled=flush;
            read.store(r,std::memory_order_release);
        }
        auto mark=firstBoundary(w);
        if(!primed) {
            // A mark reached while unprimed (silent retune gap) is already handled.
            while(mark!=none && mark<=r+1) { popBoundary();mark=firstBoundary(w); }
            if(w-r<uint64_t(target)) { std::fill(out,out+frames,0);return; }
            primed=true;fraction=0;ramp=0;filteredFill=target;integral=0;correction=0;
        }
        const double dt=double(frames)/outputRate;
        // Smooth away the normal 8/16 ms producer burst pattern. PI servo only
        // corrects slow clock drift, with a bounded +/-3000 ppm range.
        filteredFill+=(double(w-r)-filteredFill)*(1-std::exp(-dt/1.0));
        const double error=(filteredFill-target)/target;
        integral=std::clamp(integral+error*0.0001*dt,-0.002,0.002);
        correction=std::clamp(error*0.002+integral,-0.003,0.003);
        correctionPpm.store(int(correction*1e6),std::memory_order_relaxed);
        const double step=inputRate/outputRate*(1+correction);
        const float level=gain.load(std::memory_order_relaxed);
        const float rampStep=1.0f/(outputRate*0.02f);
        for(int i=0;i<frames;++i) {
            float envelope=1;
            if(mark!=none) {
                const bool gap=w-mark<uint64_t(fadeFrames); // (almost) nothing follows yet
                if(r+1>=mark && gap) {
                    // Retune gap: deliberate silence and re-prime; not starvation.
                    popBoundary();
                    r=std::max(r,std::min(w,mark));mark=none;
                    std::fill(out+i,out+frames,0);primed=false;ramp=0;
                    silentGaps.fetch_add(1,std::memory_order_relaxed);break;
                }
                if(r>=mark) {
                    popBoundary();
                    mark=firstBoundary(w); // preserve the next queued fade
                    if(mark!=none && mark>r) envelope=std::min(1.0f,float(mark-r)/fadeFrames);
                } else envelope=std::min(1.0f,float(mark-r)/fadeFrames);
            }
            if(w-r<2) {
                std::fill(out+i,out+frames,0);primed=false;ramp=0;
                underruns.fetch_add(1,std::memory_order_relaxed);break;
            }
            const float a=data[r%capacity],b=data[(r+1)%capacity];
            ramp=std::min(1.0f,ramp+rampStep);
            out[i]=std::clamp((a+float(fraction)*(b-a))*level*ramp*envelope,-0.95f,0.95f);
            fraction+=step;
            const auto advance=uint64_t(fraction);
            // For supported output rates (>=32 kHz), at most 3 frames are
            // consumed. Never advance beyond published data.
            const auto actual=std::min<uint64_t>(advance,w-r);
            r+=actual;fraction-=actual;
        }
        read.store(r,std::memory_order_release);
    }
};
}
