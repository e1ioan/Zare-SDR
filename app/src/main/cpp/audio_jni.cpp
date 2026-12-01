#include <jni.h>
#include <aaudio/AAudio.h>
#include <atomic>
#include <memory>
#include <optional>
#include <string>
#include <chrono>
#include "fm_receiver.h"
#include "audio_buffer.h"

namespace {
struct AudioEngine {
    std::optional<sdr::ReceiverDsp> demod;
    sdr::AudioBuffer buffer;
    AAudioStream* stream=nullptr;
    std::atomic<int> error{AAUDIO_OK};
    std::atomic<bool> stopping{false};
    std::vector<uint8_t> iq;
    std::vector<float> pcm;
    std::vector<float> mpx;
    const bool wp1Pcm;
    bool voice=false; jlong voiceEpoch=-1;
    float voicePrevious=0; bool haveVoicePrevious=false;
    int outputRate=48000;
    using Clock=std::chrono::steady_clock;
    Clock::time_point retryAt{}, recoveryStarted{};
    bool recovering=false;
    bool outputEnabled=true;
    std::string outputError;
    void closeOutput() {
        stopping.store(true);
        if(stream) { AAudioStream_requestStop(stream); AAudioStream_close(stream); stream=nullptr; }
    }
    // DSP owner only. Never close/reopen from the realtime/error callbacks.
    // Retry briefly during Android route negotiation without blocking acquisition.
    bool ensureOutput() {
        if(!outputEnabled) return false;
        const auto now=Clock::now();
        if(stream && error.load()==AAUDIO_OK) return true;
        if(!recovering) { recovering=true; recoveryStarted=now; }
        if(stream) { closeOutput(); buffer.resetOutput(); haveVoicePrevious=false; }
        if(now<retryAt) return false;
        error.store(AAUDIO_OK); stopping.store(false);
        try { open(); recovering=false; return true; }
        catch(const std::exception& e) {
            outputError=e.what(); closeOutput(); buffer.resetOutput(); haveVoicePrevious=false;
            // Continue reception even if a Bluetooth/USB route is absent for a
            // long time. Each attempt is bounded; slow retry after negotiation.
            retryAt=now+(now-recoveryStarted>std::chrono::seconds(5)
                ?std::chrono::milliseconds(1000):std::chrono::milliseconds(100));
            return false;
        }
    }
    bool updateOutput(bool enabled,bool reopen) {
        outputEnabled=enabled;
        if(!enabled || reopen) {closeOutput();buffer.resetOutput(); haveVoicePrevious=false;retryAt={};}
        return enabled && ensureOutput();
    }
    explicit AudioEngine(int rate, bool pooled=false) : wp1Pcm(pooled) {
        if (!pooled) {
            demod.emplace(rate);
            iq.resize(32768);
            pcm.reserve(2048);
        }
    }
    static aaudio_data_callback_result_t callback(AAudioStream*,void* user,void* audio,int32_t frames) {
        auto& self=*static_cast<AudioEngine*>(user);
        if(self.stopping.load(std::memory_order_relaxed)) {
            std::fill_n(static_cast<float*>(audio),frames,0);return AAUDIO_CALLBACK_RESULT_STOP;
        }
        self.buffer.render(static_cast<float*>(audio),frames,self.outputRate);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }
    static void disconnected(AAudioStream*,void* user,aaudio_result_t result) {
        // Android forbids close/stop from this callback. The owner worker
        // observes the error and closes the stream outside callbacks.
        static_cast<AudioEngine*>(user)->error.store(result);
    }
    void open() {
        AAudioStreamBuilder* raw=nullptr;
        auto result=AAudio_createStreamBuilder(&raw);
        if(result!=AAUDIO_OK)throw std::runtime_error(AAudio_convertResultToText(result));
        const auto deleter=[](AAudioStreamBuilder* b){AAudioStreamBuilder_delete(b);};
        std::unique_ptr<AAudioStreamBuilder,decltype(deleter)> builder(raw,deleter);
        AAudioStreamBuilder_setDirection(raw,AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setFormat(raw,AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setChannelCount(raw,1);
        AAudioStreamBuilder_setSharingMode(raw,AAUDIO_SHARING_MODE_SHARED);
        AAudioStreamBuilder_setPerformanceMode(raw,AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        // No sample rate constraint: use the output device's negotiated rate.
        AAudioStreamBuilder_setDataCallback(raw,callback,this);
        AAudioStreamBuilder_setErrorCallback(raw,disconnected,this);
        result=AAudioStreamBuilder_openStream(raw,&stream);
        if(result!=AAUDIO_OK)throw std::runtime_error(AAudio_convertResultToText(result));
        outputRate=AAudioStream_getSampleRate(stream);
        if(outputRate<32000 || AAudioStream_getChannelCount(stream)!=1 || AAudioStream_getFormat(stream)!=AAUDIO_FORMAT_PCM_FLOAT)
            throw std::runtime_error("Unsupported audio format; requires mono float output >=32 kHz");
        AAudioStream_setBufferSizeInFrames(stream,AAudioStream_getFramesPerBurst(stream)*2);
        result=AAudioStream_requestStart(stream);
        if(result!=AAUDIO_OK)throw std::runtime_error(AAudio_convertResultToText(result));
    }
    ~AudioEngine() {
        closeOutput();
    }
};
void throwJava(JNIEnv* env,const std::exception& e) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());
}
AudioEngine* engine(jlong handle) {
    if(!handle)throw std::runtime_error("Audio engine is closed");
    return reinterpret_cast<AudioEngine*>(handle);
}
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_NativeAudio_create(JNIEnv* env,jobject,jint rate) {
    try {auto result=std::make_unique<AudioEngine>(rate);return reinterpret_cast<jlong>(result.release());}
    catch(const std::exception& e) {throwJava(env,e);return 0;}
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_NativeAudio_updateOutput(JNIEnv* env,jobject,jlong handle,jboolean enabled,jboolean reopen) {
    try {return engine(handle)->updateOutput(enabled,reopen);}
    catch(const std::exception& e) {throwJava(env,e);return false;}
}
// Native DSP owner calls exactly once per borrowed IQ block. The optional MPX array
// receives the ACTUAL phase-dependent 256 kHz output count (not count/4 guesses).
static jint processImpl(JNIEnv* env,jlong handle,jbyteArray input,jint count,jfloat gain,
    jint offsetHz,jfloatArray tap,jfloatArray mpxTap,jint* producedMpx) {
    auto* self=engine(handle);
    if(!self->demod) throw std::invalid_argument("PCM engine cannot consume CU8");
    const bool outputReady=self->ensureOutput();
    if(count<0 || count>32768 || count%2 || env->GetArrayLength(input)<count)
        throw std::invalid_argument("Invalid CU8 audio block");
    env->GetByteArrayRegion(input,0,count,reinterpret_cast<jbyte*>(self->iq.data()));
    if(env->ExceptionCheck())return 0;
    self->buffer.gain.store(std::clamp(gain,0.f,1.f),std::memory_order_relaxed);
    if(self->demod->tune(offsetHz) && !self->voice)self->buffer.markDiscontinuity();
    self->demod->process(self->iq.data(),count,self->pcm,mpxTap?&self->mpx:nullptr);
    if(tap) {
        if(env->GetArrayLength(tap)<static_cast<jsize>(self->pcm.size()))
            throw std::invalid_argument("PCM tap buffer too small");
        if(!self->pcm.empty())env->SetFloatArrayRegion(tap,0,self->pcm.size(),self->pcm.data());
        if(env->ExceptionCheck())return 0;
    }
    if(mpxTap) {
        if(env->GetArrayLength(mpxTap)<static_cast<jsize>(self->mpx.size()))
            throw std::invalid_argument("MPX tap buffer too small");
        if(!self->mpx.empty())env->SetFloatArrayRegion(mpxTap,0,self->mpx.size(),self->mpx.data());
        if(env->ExceptionCheck())return 0;
        *producedMpx=static_cast<jint>(self->mpx.size());
    }
    self->demod->applyPlaybackSquelch(self->pcm);
    if(outputReady && !self->voice)self->buffer.push(self->pcm.data(),self->pcm.size());
    return static_cast<jint>(self->pcm.size());
}
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_NativeAudio_process(
    JNIEnv* env,jobject,jlong handle,jbyteArray input,jint count,jfloat gain,jint offsetHz,jfloatArray tap) {
    try {jint mpx=0;return processImpl(env,handle,input,count,gain,offsetHz,tap,nullptr,&mpx);}
    catch(const std::exception& e){throwJava(env,e);return 0;}
}
// Packed return: high 32 bits = genuine MPX frames, low 32 bits = PCM frames.
// Existing process ABI remains unchanged; Kotlin integration opts in explicitly.
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_NativeAudio_processMpx(
    JNIEnv* env,jobject,jlong handle,jbyteArray input,jint count,jfloat gain,jint offsetHz,
    jfloatArray tap,jfloatArray mpxTap) {
    try {
        jint mpx=0;
        const jint pcm=processImpl(env,handle,input,count,gain,offsetHz,tap,mpxTap,&mpx);
        return (static_cast<jlong>(mpx)<<32) | static_cast<uint32_t>(pcm);
    } catch(const std::exception& e) {throwJava(env,e);return 0;}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeAudio_configure(JNIEnv* env,jobject,jlong handle,jint mode,jint bandwidth,jfloat squelch,jboolean agc) {
    try {auto* self=engine(handle);if(!self->demod)throw std::invalid_argument("Expected IQ engine");if(self->demod->configure(mode,bandwidth,squelch,agc) && !self->voice) self->buffer.markDiscontinuity();}
    catch(const std::exception& e) {throwJava(env,e);}
}
// Hardware retune: the IQ that follows belongs to a new center. Queued audio
// fades out, the gap is silent without counting starvation, filters restart.
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeAudio_discontinuity(JNIEnv* env,jobject,jlong handle) {
    try {
        auto* self=engine(handle);
        if(!self->demod)throw std::invalid_argument("Expected IQ engine");
        self->demod->discontinuity();
        // Analog audio-IQ loss is independent of the bounded DMR IQ path.
        // Real DMR source/tuning changes flush through the voice epoch gate.
        if(!self->voice)self->buffer.markDiscontinuity();
    } catch(const std::exception& e){throwJava(env,e);}
}
extern "C" JNIEXPORT jlongArray JNICALL Java_dev_carpathian_sdr_NativeAudio_stats(JNIEnv* env,jobject,jlong handle) {
    try {
        auto* self=engine(handle);
        const jlong values[]={jlong(self->buffer.queued()),jlong(self->buffer.underflowEvents()),jlong(self->buffer.overflowFrames()),self->buffer.ppm(),self->outputRate,(self->stream?AAudioStream_getXRunCount(self->stream):0),
            jlong(self->buffer.discontinuityEvents()),jlong(self->buffer.silentGapEvents()),self->demod ? jlong(self->demod->levelDbfs()*10) : -1400,
            jlong(self->demod && self->demod->squelchOpen())};
        auto out=env->NewLongArray(10);if(out)env->SetLongArrayRegion(out,0,10,values);return out;
    }catch(const std::exception& e){throwJava(env,e);return nullptr;}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeAudio_destroy(JNIEnv*,jobject,jlong handle) {
    delete reinterpret_cast<AudioEngine*>(handle);
}

// Service audio owner only. This changes output provider, never RF/decoder clocks.
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeAudio_voiceMode(JNIEnv* e,jobject,jlong h,jboolean enabled,jlong epoch) {
    try {auto* s=engine(h);if(s->voice!=bool(enabled) || s->voiceEpoch!=epoch) {
        s->voice=enabled;s->voiceEpoch=epoch;s->haveVoicePrevious=false;s->buffer.requestFlush();
    }}catch(const std::exception& ex){throwJava(e,ex);}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeAudio_pushVoice(JNIEnv* e,jobject,jlong h,jshortArray pcm,jfloat gain,jlong epoch) {
    try {auto* s=engine(h);if(!s->voice || s->voiceEpoch!=epoch || !s->outputEnabled || !s->stream || s->error.load()!=AAUDIO_OK)return;
        const int samples=pcm ? e->GetArrayLength(pcm) : 0;
        if(samples!=160 && samples!=320)throw std::invalid_argument("Invalid 8 kHz speech frame");
        short input[320];float out[2560];e->GetShortArrayRegion(pcm,0,samples,input);if(e->ExceptionCheck())return;
        size_t n=0;for(int i=0;i<samples;++i){float value=input[i]/32768.0f;if(!s->haveVoicePrevious){s->voicePrevious=value;s->haveVoicePrevious=true;}
            for(int k=0;k<8;++k)out[n++]=s->voicePrevious+(value-s->voicePrevious)*(k/8.0f);
            s->voicePrevious=value;
        }
        s->buffer.gain.store(std::clamp(gain,0.f,1.f));s->buffer.push(out,n);
    }catch(const std::exception& ex){throwJava(e,ex);}
}

// The existing owner submits squelched, fixed-64 kHz PCM and owns route recovery.
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_NativeAudio_createWp1Pcm(
    JNIEnv* e, jobject) {
    try { return reinterpret_cast<jlong>(new AudioEngine(64000, true)); }
    catch (const std::exception& ex) { throwJava(e, ex); return 0; }
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_NativeAudio_queuedPcm(
    JNIEnv* e, jobject, jlong h) {
    try { return jlong(engine(h)->buffer.queued()); }
    catch (const std::exception& ex) { throwJava(e, ex); return 0; }
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeAudio_pushWp1Pcm(
    JNIEnv* e, jobject, jlong h, jfloatArray pcm, jint count, jfloat gain) {
    try {
        auto* s = engine(h);
        if (!s->wp1Pcm || !pcm || count < 0 || count > 1024 || count > e->GetArrayLength(pcm))
            throw std::invalid_argument("Expected bounded 64 kHz PCM");
        if (s->voice || !s->outputEnabled || !s->stream || s->error.load() != AAUDIO_OK) return;
        float input[1024];
        e->GetFloatArrayRegion(pcm, 0, count, input);
        if (e->ExceptionCheck()) return;
        s->buffer.gain.store(std::clamp(gain, 0.f, 1.f), std::memory_order_relaxed);
        s->buffer.push(input, count);
    } catch (const std::exception& ex) { throwJava(e, ex); }
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeAudio_flushWp1Pcm(
    JNIEnv* e, jobject, jlong h) {
    try {
        auto* s = engine(h);
        if (!s->wp1Pcm) throw std::invalid_argument("Expected WP1 PCM engine");
        if (!s->voice) s->buffer.requestFlush();
    } catch (const std::exception& ex) { throwJava(e, ex); }
}
