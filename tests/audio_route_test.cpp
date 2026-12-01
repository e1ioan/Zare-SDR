// Actual production output lifecycle with host AAudio, not a Bluetooth/device test.
#include "../app/src/main/cpp/audio_jni.cpp"
#include <cassert>
#include <iostream>
int main() {
    const auto pcmOpens=hostOpens;
    auto pcm=Java_dev_carpathian_sdr_NativeAudio_createWp1Pcm(nullptr,nullptr);
    assert(pcm!=0);
    assert(Java_dev_carpathian_sdr_NativeAudio_updateOutput(nullptr,nullptr,pcm,true,true));
    assert(hostOpens==pcmOpens+1);
    assert(!Java_dev_carpathian_sdr_NativeAudio_updateOutput(nullptr,nullptr,pcm,false,false));
    assert(Java_dev_carpathian_sdr_NativeAudio_updateOutput(nullptr,nullptr,pcm,true,true));
    Java_dev_carpathian_sdr_NativeAudio_flushWp1Pcm(nullptr,nullptr,pcm);
    Java_dev_carpathian_sdr_NativeAudio_destroy(nullptr,nullptr,pcm);

    // Exercise actual JNI startup order: allocation then initial route maintenance.
    // Startup must not open once in create() and immediately close/reopen again.
    const auto initialOpens=hostOpens, initialCloses=hostCloses;
    auto startup=Java_dev_carpathian_sdr_NativeAudio_create(nullptr,nullptr,1024000);
    assert(startup!=0);
    assert(Java_dev_carpathian_sdr_NativeAudio_updateOutput(nullptr,nullptr,startup,true,true));
    assert(hostOpens==initialOpens+1 && hostCloses==initialCloses);
    for(int i=0;i<20;++i)
        assert(Java_dev_carpathian_sdr_NativeAudio_updateOutput(nullptr,nullptr,startup,true,false));
    assert(hostOpens==initialOpens+1 && hostCloses==initialCloses);
    Java_dev_carpathian_sdr_NativeAudio_destroy(nullptr,nullptr,startup);
    // Starting under temporary focus loss must not open an audible output first.
    const auto pausedOpens=hostOpens;
    auto paused=Java_dev_carpathian_sdr_NativeAudio_create(nullptr,nullptr,1024000);
    assert(!Java_dev_carpathian_sdr_NativeAudio_updateOutput(nullptr,nullptr,paused,false,true));
    assert(hostOpens==pausedOpens);
    assert(Java_dev_carpathian_sdr_NativeAudio_updateOutput(nullptr,nullptr,paused,true,false));
    assert(hostOpens==pausedOpens+1);
    Java_dev_carpathian_sdr_NativeAudio_destroy(nullptr,nullptr,paused);
    // Provider switch flushes old queued audio but preserves newly written voice.
    sdr::AudioBuffer ring;
    ring.gain.store(1.f);
    std::vector<float> oldSpeech(5000, .75f), newSpeech(5000, -.5f), rendered(2000);
    ring.push(oldSpeech.data(),oldSpeech.size());
    ring.markDiscontinuity();
    ring.requestFlush();
    ring.push(newSpeech.data(),newSpeech.size());
    ring.render(rendered.data(),rendered.size(),64000);
    bool heardNew=false;
    for(auto sample:rendered) {assert(sample<=0);heardNew|=sample<-.1f;}
    assert(heardNew && ring.queued()<5000 && ring.handledDiscontinuities()==1);
    ring.requestFlush();ring.render(rendered.data(),rendered.size(),64000);
    for(auto sample:rendered) assert(sample==0);
    assert(ring.queued()==0);
    ring.render(rendered.data(),rendered.size(),64000);
    for(auto sample:rendered) assert(sample==0);
    // The analog IQ playback queue may drop independently of the DMR IQ worker.
    // Its DSP reset must not mark/fade/re-prime already decoded voice.
    auto voiceHandle=Java_dev_carpathian_sdr_NativeAudio_create(nullptr,nullptr,1024000);
    auto* voice=engine(voiceHandle);
    Java_dev_carpathian_sdr_NativeAudio_voiceMode(nullptr,nullptr,voiceHandle,true,1);
    const auto marks=voice->buffer.discontinuityEvents();
    for(int i=0;i<20;++i) {
        Java_dev_carpathian_sdr_NativeAudio_discontinuity(nullptr,nullptr,voiceHandle);
        Java_dev_carpathian_sdr_NativeAudio_configure(nullptr,nullptr,voiceHandle,i%2,12500,-100,false);
    }
    assert(voice->buffer.discontinuityEvents()==marks);
    Java_dev_carpathian_sdr_NativeAudio_voiceMode(nullptr,nullptr,voiceHandle,false,2);
    Java_dev_carpathian_sdr_NativeAudio_discontinuity(nullptr,nullptr,voiceHandle);
    assert(voice->buffer.discontinuityEvents()>marks); // analog behavior retained
    Java_dev_carpathian_sdr_NativeAudio_destroy(nullptr,nullptr,voiceHandle);
    hostOpens=0;hostCloses=0;

    AudioEngine a(1024000), reference(1024000);
    a.open(); reference.open();
    std::vector<uint8_t> iq(8192,130);
    std::vector<float> expected;
    a.demod->process(iq.data(),iq.size(),a.pcm);
    reference.demod->process(iq.data(),iq.size(),expected);
    a.buffer.push(a.pcm.data(),a.pcm.size());
    assert(a.buffer.queued()>0);
    AudioEngine::disconnected(a.stream,&a,-899);
    assert(hostCloses==0); // callback never closes the stream
    hostRate=44100;
    assert(a.ensureOutput());
    assert(hostCloses==1 && a.outputRate==44100 && a.buffer.queued()==0);
    a.demod->process(iq.data(),iq.size(),a.pcm);
    reference.demod->process(iq.data(),iq.size(),expected);
    assert(a.pcm==expected); // routing does not restart DSP/source clocks
    AudioEngine::disconnected(a.stream,&a,-899);
    hostOpenFailures=1;
    assert(!a.ensureOutput() && !a.stream);
    auto opens=hostOpens;
    assert(!a.ensureOutput() && hostOpens==opens); // bounded retry, no busy loop
    a.retryAt={};
    assert(a.ensureOutput());
    for(int i=0;i<10;++i) {AudioEngine::disconnected(a.stream,&a,-899);assert(a.ensureOutput());}
    AudioEngine::disconnected(a.stream,&a,-899);
    a.recovering=true; a.recoveryStarted=AudioEngine::Clock::now()-std::chrono::seconds(6);
    a.retryAt={}; hostOpenFailures=1;
    assert(!a.ensureOutput() && !a.stream); // long output loss never kills RF/DSP
    opens=hostOpens;
    assert(!a.ensureOutput() && hostOpens==opens);
    assert(a.retryAt-AudioEngine::Clock::now()>std::chrono::milliseconds(500));
    a.retryAt={};assert(a.ensureOutput()); // even after a long missing route
    a.buffer.push(a.pcm.data(),a.pcm.size());assert(a.buffer.queued()>0);
    assert(!a.updateOutput(false,false));assert(!a.stream && a.buffer.queued()==0);
    opens=hostOpens;
    for(int i=0;i<100;++i) assert(!a.ensureOutput());
    assert(hostOpens==opens); // focus pause does not immediately reopen output
    assert(a.updateOutput(true,false));
    a.buffer.push(a.pcm.data(),a.pcm.size());
    assert(a.updateOutput(true,true) && a.buffer.queued()==0); // stalled queue recovery
    a.demod->process(iq.data(),iq.size(),a.pcm);
    reference.demod->process(iq.data(),iq.size(),expected);
    assert(a.pcm==expected); // no RF reset across pause/reconnect/stall recovery
    std::cout<<"PASS output route/focus/stall recovery, long outage retry and DSP continuity\n";
}
