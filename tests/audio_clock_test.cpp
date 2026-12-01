#include "../app/src/main/cpp/audio_buffer.h"
#include <cassert>
#include <vector>
#include <iostream>
int main() {
    constexpr int rate = 64000;
    for(int outputRate : {48000,44100,96000}) {
        sdr::AudioBuffer ring;ring.gain.store(1);
        std::vector<float> input(rate/100), output(outputRate/100);
        long source=0;int crossings=0;float previous=0;
        // Prime 64 ms in the exact input clock, then run both clocks for 3 seconds.
        std::vector<float> prime(int(rate*.064),0);ring.push(prime.data(),prime.size());
        for(int block=0;block<300;++block) {
            for(auto& x:input)x=.2f*std::sin(2*3.141592653589793*1000*source++/rate);
            ring.push(input.data(),input.size());ring.render(output.data(),output.size(),outputRate);
            if(block>100)for(auto x:output){if(previous<0 && x>=0)++crossings;previous=x;}
        }
        assert(crossings>1975 && crossings<2005);assert(ring.underflowEvents()==0);assert(ring.overflowFrames()==0);
        ring.requestFlush();std::vector<float> negative(rate/10,-.2f);ring.push(negative.data(),negative.size());
        ring.render(output.data(),output.size(),outputRate);for(float x:output)assert(x<=0);
        ring.resetOutput();assert(ring.queued()==0);
    }
    std::cout<<"Fixed PCM clock, flush and reset passed\n";
}
