#include "../app/src/main/cpp/audio_buffer.h"
#include <thread>
#include <vector>
#include <atomic>
#include <cassert>
#include <iostream>
int main() {
    sdr::AudioBuffer buffer;
    std::atomic<bool> done{false};
    constexpr int count=20000;
    std::thread producer([&] {
        std::vector<float> block(512,0.25f);
        for(int i=0;i<count;++i) {
            while(buffer.queued()>8000) std::this_thread::yield();
            buffer.markDiscontinuity();buffer.markDiscontinuity(); // same-position duplicate
            buffer.push(block.data(),block.size());
        }
        done.store(true,std::memory_order_release);
    });
    std::thread consumer([&] {
        std::vector<float> out(256);
        while(!done.load(std::memory_order_acquire) || buffer.queued()>2) {
            if(!done.load(std::memory_order_acquire) && buffer.queued()<4096) { std::this_thread::yield();continue; }
            buffer.render(out.data(),out.size(),64000);
            for(float value:out) assert(std::isfinite(value) && std::abs(value)<=0.95f);
        }
    });
    producer.join();consumer.join();
    assert(buffer.discontinuityEvents()==count);
    assert(buffer.handledDiscontinuities()==count);
    assert(buffer.overflowFrames()==0);
    std::cout<<"PASS: 20000 ordered markers handled concurrently; duplicates coalesced, zero PCM overflow\n";
}
